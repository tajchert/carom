import { runInDurableObject } from "cloudflare:test";
import { env } from "cloudflare:workers";
import { describe, expect, it } from "vitest";
import type { Hub } from "../src/hub";
import { DATA_TABLES, migrate } from "../src/schema";

/** The v1–v4 lockouts table, which v5 drops; rewinding to an older version puts it back. */
const LOCKOUTS = "CREATE TABLE lockouts (route TEXT PRIMARY KEY, window_start INTEGER NOT NULL, failures INTEGER NOT NULL, locked_until INTEGER NOT NULL) WITHOUT ROWID";

describe("schema migrations", () => {
  it("v2 keeps queued v1 messages; v6 leaves only the expiry index besides the unique ones", async () => {
    const stub = env.HUB.get(env.HUB.idFromName("migration-test"));
    const result = await runInDurableObject(stub, (_hub: Hub, state) => {
      const sql = state.storage.sql;
      // Put the database back into its v1 shape, with one queued message.
      sql.exec("DROP TABLE messages");
      sql.exec("DROP TABLE blobs");
      sql.exec("DROP INDEX pairings_expires");
      sql.exec("ALTER TABLE devices DROP COLUMN pending");
      for (const column of ["push_endpoint", "push_p256dh", "push_auth"]) sql.exec(`ALTER TABLE devices ADD COLUMN ${column} TEXT`);
      sql.exec("ALTER TABLE devices ADD COLUMN push_sent_at INTEGER");
      sql.exec(`CREATE TABLE messages (
        seq INTEGER PRIMARY KEY, sender TEXT NOT NULL, msg_id TEXT NOT NULL, collapse TEXT,
        recipients TEXT NOT NULL, envelope TEXT NOT NULL, expires_at INTEGER NOT NULL, UNIQUE (sender, msg_id))`);
      sql.exec("CREATE UNIQUE INDEX messages_collapse ON messages (sender, collapse) WHERE collapse IS NOT NULL");
      sql.exec(`INSERT INTO messages VALUES (7, 'dev_a', 'm1', 'c1', '["dev_b"]', '{"x":1}', 123)`);
      sql.exec(LOCKOUTS);
      sql.exec("ALTER TABLE pairings DROP COLUMN fetched");
      sql.exec("UPDATE meta SET value = '1' WHERE key = 'schema_version'");

      migrate(state.storage);
      return {
        version: sql.exec("SELECT value FROM meta WHERE key = 'schema_version'").one().value,
        rows: sql.exec("SELECT * FROM messages").toArray(),
        indexes: sql.exec("SELECT name FROM sqlite_master WHERE type = 'index' AND name NOT LIKE 'sqlite_%' ORDER BY name").toArray().map((r) => r.name),
        nullable: sql.exec("SELECT \"notnull\" AS nn FROM pragma_table_info('messages') WHERE name = 'envelope'").one().nn,
      };
    });
    expect(result).toEqual({
      version: "8",
      rows: [{ seq: 7, sender: "dev_a", msg_id: "m1", collapse: "c1", recipients: '["dev_b"]', envelope: '{"x":1}', expires_at: 123 }],
      indexes: ["blobs_expires", "blobs_msg", "messages_collapse", "messages_expires", "pairings_expires"],
      nullable: 0,
    });
  });

  it("v3 drops the push columns and the stored VAPID key, keeping devices", async () => {
    const stub = env.HUB.get(env.HUB.idFromName("migration-test-v3"));
    const result = await runInDurableObject(stub, (_hub: Hub, state) => {
      const sql = state.storage.sql;
      // Put the devices table back into its v2 shape, with a push subscription and a VAPID key.
      sql.exec("DROP TABLE devices");
      sql.exec("DROP TABLE blobs");
      sql.exec(`CREATE TABLE devices (
        id TEXT PRIMARY KEY, status TEXT NOT NULL CHECK (status IN ('pending', 'active')), sign_pub TEXT NOT NULL,
        kx_pub TEXT NOT NULL, token_hash TEXT NOT NULL, created_at INTEGER NOT NULL, last_seen INTEGER NOT NULL,
        cursor INTEGER NOT NULL DEFAULT 0, record TEXT, push_endpoint TEXT, push_p256dh TEXT, push_auth TEXT,
        push_sent_at INTEGER) WITHOUT ROWID`);
      sql.exec(`INSERT INTO devices VALUES ('dev_a', 'active', 'sp', 'kp', 'th', 1, 2, 5, '{"r":1}', 'https://p.example/x', 'k', 'a', 9)`);
      sql.exec("INSERT OR REPLACE INTO meta (key, value) VALUES ('vapid', '{}'), ('claimed', '1')");
      sql.exec(LOCKOUTS);
      sql.exec("ALTER TABLE pairings DROP COLUMN fetched");
      sql.exec("UPDATE meta SET value = '2' WHERE key = 'schema_version'");

      migrate(state.storage);
      return {
        version: sql.exec("SELECT value FROM meta WHERE key = 'schema_version'").one().value,
        devices: sql.exec("SELECT * FROM devices").toArray(),
        meta: sql.exec("SELECT key FROM meta ORDER BY key").toArray().map((r) => r.key),
      };
    });
    expect(result).toEqual({
      version: "8",
      devices: [{ id: "dev_a", status: "active", sign_pub: "sp", kx_pub: "kp", token_hash: "th", created_at: 1, last_seen: 2, cursor: 5, record: '{"r":1}', pending: 0 }],
      meta: ["claimed", "schema_version"],
    });
  });

  it("v4 adds the blobs table with its expiry and message indexes, and reset covers it", async () => {
    const stub = env.HUB.get(env.HUB.idFromName("migration-test-v4"));
    const result = await runInDurableObject(stub, (_hub: Hub, state) => {
      const sql = state.storage.sql;
      sql.exec("DROP TABLE blobs");
      sql.exec("ALTER TABLE devices DROP COLUMN pending");
      sql.exec(LOCKOUTS);
      sql.exec("ALTER TABLE pairings DROP COLUMN fetched");
      sql.exec("UPDATE meta SET value = '3' WHERE key = 'schema_version'");
      migrate(state.storage);
      return {
        version: sql.exec("SELECT value FROM meta WHERE key = 'schema_version'").one().value,
        columns: sql.exec("SELECT name FROM pragma_table_info('blobs') ORDER BY cid").toArray().map((r) => r.name),
        indexes: sql
          .exec("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'blobs' AND name NOT LIKE 'sqlite_%' ORDER BY name")
          .toArray()
          .map((r) => r.name),
      };
    });
    expect(result).toEqual({
      version: "8",
      columns: ["id", "owner", "msg_id", "size", "data", "expires_at"],
      indexes: ["blobs_expires", "blobs_msg"],
    });
    expect(DATA_TABLES).toContain("blobs");
  });

  it("v7 counts each device's pending messages from the queue", async () => {
    const stub = env.HUB.get(env.HUB.idFromName("migration-test-v7"));
    const pending = await runInDurableObject(stub, (_hub: Hub, state) => {
      const sql = state.storage.sql;
      sql.exec("ALTER TABLE devices DROP COLUMN pending");
      sql.exec(`INSERT INTO devices (id, status, sign_pub, kx_pub, token_hash, created_at, last_seen, cursor) VALUES
        ('dev_a', 'active', 's', 'k', 'h', 1, 1, 0), ('dev_b', 'active', 's', 'k', 'h', 1, 1, 2), ('dev_c', 'active', 's', 'k', 'h', 1, 1, 0)`);
      sql.exec(`INSERT INTO messages (seq, sender, msg_id, collapse, recipients, envelope, expires_at) VALUES
        (1, 'dev_a', 'm1', NULL, '["dev_b","dev_c"]', '{}', 9e12), (2, 'dev_a', 'm2', NULL, '["dev_b"]', '{}', 9e12),
        (3, 'dev_a', 'm3', NULL, '["dev_b","dev_c"]', '{}', 9e12), (4, 'dev_a', 'm4', NULL, '[]', NULL, 9e12)`);
      sql.exec("ALTER TABLE pairings DROP COLUMN fetched");
      sql.exec("UPDATE meta SET value = '6' WHERE key = 'schema_version'");
      migrate(state.storage);
      return sql.exec("SELECT id, pending FROM devices ORDER BY id").toArray();
    });
    expect(pending).toEqual([
      { id: "dev_a", pending: 0 },
      { id: "dev_b", pending: 1 },
      { id: "dev_c", pending: 2 },
    ]);
  });

  it("v5 drops the lockouts table, and reset no longer lists it", async () => {
    const stub = env.HUB.get(env.HUB.idFromName("migration-test-v5"));
    const tables = await runInDurableObject(stub, (_hub: Hub, state) => {
      const sql = state.storage.sql;
      sql.exec("ALTER TABLE devices DROP COLUMN pending");
      sql.exec(LOCKOUTS);
      sql.exec("INSERT INTO lockouts VALUES ('setup', 1, 0, 9999999999999)");
      sql.exec("ALTER TABLE pairings DROP COLUMN fetched");
      sql.exec("UPDATE meta SET value = '4' WHERE key = 'schema_version'");
      migrate(state.storage);
      return sql.exec("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'lockouts'").toArray();
    });
    expect(tables).toEqual([]);
    expect(DATA_TABLES).not.toContain("lockouts");
  });

  it("v8 counts welcomes given before it as fetched", async () => {
    const stub = env.HUB.get(env.HUB.idFromName("migration-test-v8"));
    const rows = await runInDurableObject(stub, (_hub: Hub, state) => {
      const sql = state.storage.sql;
      sql.exec("ALTER TABLE pairings DROP COLUMN fetched");
      sql.exec("INSERT INTO pairings (pair_id, offerer, state, expires_at) VALUES ('p1', 'dev_a', 'done', 1), ('p2', 'dev_a', 'accepted', 1)");
      sql.exec("UPDATE meta SET value = '7' WHERE key = 'schema_version'");
      migrate(state.storage);
      return sql.exec("SELECT pair_id, fetched FROM pairings ORDER BY pair_id").toArray();
    });
    expect(rows).toEqual([
      { pair_id: "p1", fetched: 1 },
      { pair_id: "p2", fetched: 0 },
    ]);
  });
});
