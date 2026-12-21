// GET /v1/info, POST /v1/setup. There is no reset route: changing SETUP_TOKEN wipes the Hub (hub.ts).

import pkg from "../../package.json";
import { ok, type Handler } from "../call";
import { jurisdictionOf, setupTokenOf } from "../config";
import { HttpError } from "../errors";
import { deviceIdFor } from "../ids";
import { insertDevice, setTokenHash, type DeviceRow } from "../store/devices";
import { SETUP_FINGERPRINT_KEY, SETUP_SEALED_KEY, SPENT_SETUP_KEY, deleteMeta, getMeta, isClaimed, setMeta } from "../store/meta";
import { b64decode, b64encode } from "../encoding";
import { mintToken, setupFingerprint, setupTokenMatches, tokenHash } from "../token";
import { expectB64, expectKeys, expectObject, expectString, readJson } from "../validate";

export const info: Handler = ({ hub }) => {
  const jurisdiction = jurisdictionOf(hub.env);
  return ok({
    name: "carom-hub",
    protocol: 1,
    version: pkg.version,
    setup_done: isClaimed(hub.sql),
    jurisdiction: jurisdiction === "" ? null : jurisdiction,
  });
};

/**
 * The Worker already refused a wrong setup token (index.ts); this repeats the check in case the
 * Hub is ever reached another way.
 */
async function checkSetupToken(env: Env, presented: unknown): Promise<void> {
  const token = expectString(presented, "setup_token");
  if (!(await setupTokenMatches(setupTokenOf(env), token))) throw new HttpError("forbidden", "wrong setup token");
}

/**
 * The Hub's only device, when it is active, has these keys and has not used its token yet
 * (SPEC §6): a setup whose response was lost may be repeated by it.
 */
function repeatOf(sql: SqlStorage, signPub: string, kxPub: string): DeviceRow | null {
  if (getMeta(sql, SETUP_SEALED_KEY) !== null) return null;
  const rows = sql.exec<DeviceRow>("SELECT * FROM devices LIMIT 2").toArray();
  const only = rows.length === 1 ? rows[0]! : null;
  return only?.status === "active" && only.sign_pub === signPub && only.kx_pub === kxPub ? only : null;
}

export const setup: Handler = async ({ hub, request, now }) => {
  const body = expectObject(await readJson(request), "body");
  expectKeys(body, "body", ["setup_token", "sign_pub", "kx_pub"]);
  await checkSetupToken(hub.env, body.setup_token);
  const signPub = b64encode(expectB64(body.sign_pub, "sign_pub", 32));
  const kxPub = b64encode(expectB64(body.kx_pub, "kx_pub", 32));
  const fingerprint = await setupFingerprint(setupTokenOf(hub.env));
  if (getMeta(hub.sql, SPENT_SETUP_KEY) === fingerprint) {
    throw new HttpError("conflict", "this setup token was used up when the Hub's last device left; run `carom-hub reset` for a new one", {
      reason: "setup_token_spent",
    });
  }
  if (isClaimed(hub.sql) && !repeatOf(hub.sql, signPub, kxPub)) throw new HttpError("conflict", "setup was already done");

  const deviceId = await deviceIdFor(b64decode(signPub)!);
  const token = await mintToken(setupTokenOf(hub.env), deviceId);
  const hash = await tokenHash(token);
  // Re-check after the awaits above: a concurrent setup or pairing may have changed the Hub.
  if (isClaimed(hub.sql)) {
    if (!repeatOf(hub.sql, signPub, kxPub)) throw new HttpError("conflict", "setup was already done");
    setTokenHash(hub.sql, deviceId, hash);
    return ok({ device_id: deviceId, token });
  }
  insertDevice(hub.sql, { id: deviceId, status: "active", signPub, kxPub, tokenHash: hash, now });
  setMeta(hub.sql, "claimed", "1");
  setMeta(hub.sql, SETUP_FINGERPRINT_KEY, fingerprint);
  deleteMeta(hub.sql, SPENT_SETUP_KEY);
  return ok({ device_id: deviceId, token });
};
