// Server -> client WebSocket frames (SPEC §7). Every socket is tagged with its device id, so
// nothing about connections lives in memory and the Hub can hibernate.

export type Frame =
  | { t: "msg"; seq: number; envelope: unknown }
  | { t: "dir" }
  | { t: "pair"; pair_id: string; candidate: unknown }
  | { t: "revoked" };

/** Close code sent to a revoked device (application range 4000-4999). */
export const REVOKED_CLOSE_CODE = 4001;

/** Sockets one device may hold. A new socket closes the oldest beyond this (SPEC §7). */
export const MAX_SOCKETS_PER_DEVICE = 3;

/** A normal close, which clients answer by reconnecting with backoff. */
export const SUPERSEDED_CLOSE_CODE = 1000;

const OPENED_TAG = "opened:";

/** Tags for a new socket: its device id and when it was opened. */
export function socketTags(deviceId: string, now: number): string[] {
  return [deviceId, `${OPENED_TAG}${now}`];
}

/** Closes all but the newest MAX_SOCKETS_PER_DEVICE open sockets of a device, keeping `newest`. */
export function closeOldSockets(ctx: DurableObjectState, deviceId: string, newest: WebSocket): void {
  const opened = (ws: WebSocket) => {
    if (ws === newest) return Infinity;
    const tag = ctx.getTags(ws).find((t) => t.startsWith(OPENED_TAG));
    return tag === undefined ? 0 : Number(tag.slice(OPENED_TAG.length));
  };
  const open = ctx.getWebSockets(deviceId).filter((ws) => ws.readyState === WebSocket.OPEN);
  if (open.length <= MAX_SOCKETS_PER_DEVICE) return;
  open.sort((x, y) => opened(y) - opened(x));
  for (const ws of open.slice(MAX_SOCKETS_PER_DEVICE)) {
    try {
      ws.close(SUPERSEDED_CLOSE_CODE, "superseded");
    } catch {
      // Already closed.
    }
  }
}

/**
 * How far a socket's backlog has been sent (SPEC §7), kept in its hibernation attachment.
 * `sent` is the highest seq sent; `done` means the backlog is drained, so live messages may be
 * sent directly. Until then they wait in the backlog: sending one early would let a cumulative
 * ack skip the queued messages before it.
 */
export type Backlog = { sent: number; done: boolean };

export function backlogOf(ws: WebSocket): Backlog {
  return (ws.deserializeAttachment() as Backlog | null) ?? { sent: 0, done: true };
}

export function setBacklog(ws: WebSocket, backlog: Backlog): void {
  ws.serializeAttachment(backlog);
}

export function safeSend(ws: WebSocket, data: string): void {
  try {
    ws.send(data);
  } catch {
    // The socket is closing; the frame is either redundant or will be fetched on reconnect.
  }
}

export function hasLiveSocket(ctx: DurableObjectState, deviceId: string): boolean {
  return ctx.getWebSockets(deviceId).length > 0;
}

export function sendFrame(ctx: DurableObjectState, deviceId: string, frame: Frame): void {
  const data = JSON.stringify(frame);
  for (const ws of ctx.getWebSockets(deviceId)) safeSend(ws, data);
}

/**
 * Sends a new message live, without re-parsing its envelope JSON, to sockets whose backlog is
 * drained. Sockets still paging pick it up with a later page.
 */
export function sendMessageFrame(ctx: DurableObjectState, deviceId: string, seq: number, envelopeJson: string): void {
  const data = messageFrame(seq, envelopeJson);
  for (const ws of ctx.getWebSockets(deviceId)) {
    if (backlogOf(ws).done) safeSend(ws, data);
  }
}

export function messageFrame(seq: number, envelopeJson: string): string {
  return `{"t":"msg","seq":${seq},"envelope":${envelopeJson}}`;
}

export function broadcastDir(ctx: DurableObjectState, exceptId?: string): void {
  const data = JSON.stringify({ t: "dir" } satisfies Frame);
  for (const ws of ctx.getWebSockets()) {
    if (exceptId === undefined || deviceOf(ctx, ws) !== exceptId) safeSend(ws, data);
  }
}

/** Tells a device it was revoked, then closes its sockets. */
export function revokeSockets(ctx: DurableObjectState, deviceId: string): void {
  for (const ws of ctx.getWebSockets(deviceId)) closeRevoked(ws);
}

export function closeRevoked(ws: WebSocket): void {
  safeSend(ws, JSON.stringify({ t: "revoked" } satisfies Frame));
  try {
    ws.close(REVOKED_CLOSE_CODE, "revoked");
  } catch {
    // Already closed.
  }
}

export function deviceOf(ctx: DurableObjectState, ws: WebSocket): string | undefined {
  return ctx.getTags(ws).find((t) => !t.startsWith(OPENED_TAG));
}
