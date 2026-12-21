// Small key/value settings: schema_version, claimed.

export function getMeta(sql: SqlStorage, key: string): string | null {
  return sql.exec<{ value: string }>("SELECT value FROM meta WHERE key = ?", key).toArray()[0]?.value ?? null;
}

export function setMeta(sql: SqlStorage, key: string, value: string): void {
  sql.exec("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)", key, value);
}

export function deleteMeta(sql: SqlStorage, key: string): void {
  sql.exec("DELETE FROM meta WHERE key = ?", key);
}

export function deleteMetaExceptSchema(sql: SqlStorage): void {
  sql.exec("DELETE FROM meta WHERE key != 'schema_version'");
}

export function isClaimed(sql: SqlStorage): boolean {
  return getMeta(sql, "claimed") === "1";
}

/**
 * Meta key set once, by the first authenticated request after setup. From then on a setup is never
 * repeated (SPEC §6), so a late duplicate of the setup call cannot replace a token in use.
 */
export const SETUP_SEALED_KEY = "setup_sealed";

/**
 * Meta key holding the fingerprint of a SETUP_TOKEN used up when the Hub erased itself after its
 * last device left (SPEC §5.4). Setup refuses that token; a new token works.
 */
export const SPENT_SETUP_KEY = "spent_setup_fingerprint";

/** Meta key holding the fingerprint of the SETUP_TOKEN the Hub was set up under (hub.ts). */
export const SETUP_FINGERPRINT_KEY = "setup_fingerprint";
