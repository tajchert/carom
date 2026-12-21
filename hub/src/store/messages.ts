// Queued envelopes. One row per message; recipients are a JSON array and delivery state is
// each device's cumulative ack cursor, so a send costs the same row writes regardless of fan-out.
// Once every recipient has acknowledged a message, its row becomes a tombstone (envelope NULL)
// that only answers duplicate and superseded checks until expires_at. devices.pending counts,
// per device, the live rows above its cursor that name it, so a post never counts the queue;
// every function here that adds, replaces, acknowledges or deletes a live row keeps it in step.

import { getMeta, setMeta } from "./meta";

export type StoredMessage = { seq: number; envelope: string };

export interface NewMessage {
  sender: string;
  msgId: string;
  collapse: string | null;
  recipients: readonly string[];
  envelope: string;
  expiresAt: number;
}

/**
 * The highest seq ever issued. A seq must never be reused, or a device acking the old message
 * would silently acknowledge the new one. The newest row always holds it: a collapse moves its
 * row to a new, higher seq, and purgeExpired records it in meta.last_seq before deleting that row.
 */
export function highestSeq(sql: SqlStorage): number {
  const newest = sql.exec<{ seq: number | null }>("SELECT MAX(seq) AS seq FROM messages").one().seq ?? 0;
  return Math.max(newest, Number(getMeta(sql, "last_seq") ?? 0));
}

export function insertMessage(sql: SqlStorage, m: NewMessage): number {
  const seq = highestSeq(sql) + 1;
  sql.exec("UPDATE devices SET pending = pending + 1 WHERE id IN (SELECT value FROM json_each(?))", JSON.stringify(m.recipients));
  sql.exec(
    "INSERT INTO messages (seq, sender, msg_id, collapse, recipients, envelope, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
    seq,
    m.sender,
    m.msgId,
    m.collapse,
    JSON.stringify(m.recipients),
    m.envelope,
    m.expiresAt,
  );
  return seq;
}

function addPending(sql: SqlStorage, id: string, delta: number): void {
  sql.exec("UPDATE devices SET pending = pending + ? WHERE id = ?", delta, id);
}

/** The devices whose devices.pending counts the message at `seq`. */
export function pendingRecipientsOf(sql: SqlStorage, seq: number): Set<string> {
  const rows = sql
    .exec<{ id: string }>(
      `SELECT d.id FROM messages m, json_each(m.recipients) r JOIN devices d ON d.id = r.value
       WHERE m.seq = ? AND m.envelope IS NOT NULL AND d.cursor < m.seq`,
      seq,
    )
    .toArray();
  return new Set(rows.map((r) => r.id));
}

/** Each device's devices.pending, the upper bound pendingCount refines. */
export function pendingCounters(sql: SqlStorage, ids: readonly string[]): Map<string, number> {
  const rows = sql
    .exec<{ id: string; pending: number }>("SELECT id, pending FROM devices WHERE id IN (SELECT value FROM json_each(?))", JSON.stringify(ids))
    .toArray();
  return new Map(rows.map((r) => [r.id, r.pending]));
}

/**
 * Moves a device's cumulative cursor from `from` up to `to`, and takes the live messages in
 * between that name it off its pending count, in one row write.
 */
export function advanceCursor(sql: SqlStorage, deviceId: string, from: number, to: number): void {
  sql.exec(
    `UPDATE devices SET cursor = ?, pending = pending - (
       SELECT COUNT(*) FROM messages NOT INDEXED
       WHERE seq > ? AND seq <= ? AND envelope IS NOT NULL
         AND EXISTS (SELECT 1 FROM json_each(messages.recipients) WHERE value = ?))
     WHERE id = ?`,
    to,
    from,
    to,
    deviceId,
    deviceId,
  );
}

/** Also finds tombstones, so a retry after delivery is still a duplicate. */
export function findByMsgId(sql: SqlStorage, sender: string, msgId: string): number | null {
  const row = sql.exec<{ seq: number }>("SELECT seq FROM messages WHERE sender = ? AND msg_id = ?", sender, msgId).toArray()[0];
  return row?.seq ?? null;
}

/** Also finds a tombstone, so a late retry of an older msg_id is still superseded. */
export function findByCollapse(sql: SqlStorage, sender: string, collapse: string): { seq: number; msg_id: string } | null {
  return (
    sql
      .exec<{ seq: number; msg_id: string }>("SELECT seq, msg_id FROM messages WHERE sender = ? AND collapse = ?", sender, collapse)
      .toArray()[0] ?? null
  );
}

/**
 * Collapse (SPEC §3.2): the newer message takes over the row of the one it replaces, under a new
 * seq, which costs one update instead of a delete and an insert.
 */
export function replaceMessage(sql: SqlStorage, oldSeq: number, m: NewMessage): number {
  const seq = highestSeq(sql) + 1;
  const before = pendingRecipientsOf(sql, oldSeq);
  const after = new Set(m.recipients);
  for (const id of after) if (!before.has(id)) addPending(sql, id, 1);
  for (const id of before) if (!after.has(id)) addPending(sql, id, -1);
  sql.exec(
    "UPDATE messages SET seq = ?, msg_id = ?, recipients = ?, envelope = ?, expires_at = ? WHERE seq = ?",
    seq,
    m.msgId,
    JSON.stringify(m.recipients),
    m.envelope,
    m.expiresAt,
    oldSeq,
  );
  return seq;
}

/**
 * Unexpired, unacknowledged messages addressed to `deviceId` with seq above `after`, in seq
 * order. Returns the cursor, so a caller can stop early without reading the remaining rows.
 */
export function unackedFor(sql: SqlStorage, deviceId: string, after: number, now: number, limit: number): SqlStorageCursor<StoredMessage> {
  return sql.exec<StoredMessage>(
    `SELECT seq, envelope FROM messages NOT INDEXED
     WHERE seq > ? AND envelope IS NOT NULL AND expires_at > ?
       AND EXISTS (SELECT 1 FROM json_each(messages.recipients) WHERE value = ?)
     ORDER BY seq LIMIT ?`,
    after,
    now,
    deviceId,
    limit,
  );
}

/**
 * How many messages `deviceId` has pending, counting no further than `cap`. `exceptSeq` is left
 * out (a message about to be replaced by collapse). Unlike devices.pending it skips expired rows
 * the alarm has not deleted yet, so a post reads it only when the counter says the queue is full.
 */
export function pendingCount(sql: SqlStorage, deviceId: string, now: number, cap: number, exceptSeq: number): number {
  return sql
    .exec<{ n: number }>(
      `SELECT COUNT(*) AS n FROM (
         SELECT 1 FROM messages NOT INDEXED
         WHERE seq > (SELECT cursor FROM devices WHERE id = ?) AND envelope IS NOT NULL AND expires_at > ? AND seq != ?
           AND EXISTS (SELECT 1 FROM json_each(messages.recipients) WHERE value = ?)
         LIMIT ?)`,
      deviceId,
      now,
      exceptSeq,
      deviceId,
      cap,
    )
    .one().n;
}

/**
 * Turns messages with seq in (fromExclusive, toInclusive] that every still-existing recipient has
 * acknowledged into tombstones. Moving one cursor from `from` to `to` can only complete messages
 * in that range, so an ack never looks at the rest of the queue. Expired rows are left to the
 * alarm, which deletes them anyway.
 */
export function tombstoneDelivered(sql: SqlStorage, now: number, fromExclusive: number, toInclusive = Number.MAX_SAFE_INTEGER): void {
  sql.exec(
    `UPDATE messages NOT INDEXED SET envelope = NULL, recipients = '[]'
     WHERE seq > ? AND seq <= ? AND envelope IS NOT NULL AND expires_at > ? AND NOT EXISTS (
       SELECT 1 FROM json_each(messages.recipients) r JOIN devices d ON d.id = r.value
       WHERE d.cursor < messages.seq)`,
    fromExclusive,
    toInclusive,
    now,
  );
}

/** Deletes expired messages and tombstones (an index range over the expired rows only). */
export function purgeExpired(sql: SqlStorage, now: number): void {
  const newest = sql.exec<{ seq: number; expires_at: number }>("SELECT seq, expires_at FROM messages ORDER BY seq DESC LIMIT 1").toArray()[0];
  if (newest && newest.expires_at <= now && newest.seq > Number(getMeta(sql, "last_seq") ?? 0)) setMeta(sql, "last_seq", String(newest.seq));
  sql.exec(
    `UPDATE devices SET pending = pending - expired.n FROM (
       SELECT d.id, COUNT(*) AS n FROM messages m, json_each(m.recipients) r JOIN devices d ON d.id = r.value
       WHERE m.expires_at <= ? AND m.envelope IS NOT NULL AND m.seq > d.cursor GROUP BY d.id) AS expired
     WHERE devices.id = expired.id`,
    now,
  );
  sql.exec("DELETE FROM messages WHERE expires_at <= ?", now);
}

/**
 * Removes a revoked device from its pending deliveries, then tombstones messages nobody else
 * awaits. Only messages above its cursor were still pending for it.
 */
export function dropRecipient(sql: SqlStorage, deviceId: string, cursor: number, now: number): void {
  sql.exec(
    `UPDATE messages NOT INDEXED
     SET recipients = (SELECT json_group_array(value) FROM json_each(messages.recipients) WHERE value != ?)
     WHERE seq > ? AND envelope IS NOT NULL AND EXISTS (SELECT 1 FROM json_each(messages.recipients) WHERE value = ?)`,
    deviceId,
    cursor,
    deviceId,
  );
  tombstoneDelivered(sql, now, cursor);
}

export function earliestMessageExpiry(sql: SqlStorage): number | null {
  return sql.exec<{ t: number | null }>("SELECT MIN(expires_at) AS t FROM messages").one().t;
}
