// Keyring (SPEC §5.5): serialized group-key versions with per-device boxes.

import { callerOf, ok, stillActiveCaller, type Handler } from "../call";
import { verifyEd25519 } from "../crypto";
import { U32_MAX, b64decode, concat, lp, u64 } from "../encoding";
import { HttpError, badRequest } from "../errors";
import { DEVICE_ID } from "../ids";
import { broadcastDir } from "../sockets";
import { insertKeyring, keyringAfter, latestKv } from "../store/keyring";
import { expectB64, expectInt, expectKeys, expectObject, expectString, parseIntParam, readJson } from "../validate";

const MAX_BOXES = 64;
/** A boxed 32-byte group key plus the AEAD tag; a little headroom for future formats. */
const MAX_BOX_CT_BYTES = 256;

/**
 * kv must be the stored kv + 1. An empty keyring means only the setup key exists, which is kv 1
 * and is never stored in the keyring (SPEC §5.5), so only 2 is accepted then.
 */
function isNextKv(sql: SqlStorage, kv: number): boolean {
  const latest = latestKv(sql);
  return latest === null ? kv === 2 : kv === latest + 1;
}

type Box = { epk: Uint8Array; ct: Uint8Array };

/** lp("carom/v1/rekey") || lp(by) || u64(kv) || lp(id) || lp(epk) || lp(ct) ..., ids ascending. */
export function rekeySigInput(by: string, kv: number, boxes: ReadonlyMap<string, Box>): Uint8Array {
  const parts = [...boxes.keys()].sort().flatMap((id) => {
    const { epk, ct } = boxes.get(id)!;
    return [lp(id), lp(epk), lp(ct)];
  });
  return concat(lp("carom/v1/rekey"), lp(by), u64(kv), ...parts);
}

export const put: Handler = async (call) => {
  const { hub } = call;
  const caller = callerOf(call);
  const body = expectObject(await readJson(call.request), "body");
  expectKeys(body, "body", ["kv", "by", "boxes", "sig"]);
  const kv = expectInt(body.kv, "kv", 1, U32_MAX);
  const by = expectString(body.by, "by", DEVICE_ID);
  if (by !== caller.id) throw new HttpError("forbidden", "by must be the calling device");
  const boxes = expectObject(body.boxes, "boxes");
  const ids = Object.keys(boxes);
  if (ids.length < 1 || ids.length > MAX_BOXES) throw badRequest(`boxes must hold 1..${MAX_BOXES} entries`);
  const parsed = new Map<string, Box>();
  for (const id of ids) {
    if (!DEVICE_ID.test(id)) throw badRequest("boxes keys must be device ids");
    const box = expectObject(boxes[id], `boxes.${id}`);
    expectKeys(box, `boxes.${id}`, ["epk", "ct"]);
    parsed.set(id, {
      epk: expectB64(box.epk, `boxes.${id}.epk`, 32),
      ct: expectB64(box.ct, `boxes.${id}.ct`, [16, MAX_BOX_CT_BYTES]),
    });
  }
  const sig = expectString(body.sig, "sig");
  const signature = expectB64(sig, "sig", 64);
  // Every device would refuse a version with a bad signature, yet it would use up this kv.
  if (!(await verifyEd25519(b64decode(caller.sign_pub)!, signature, rekeySigInput(by, kv, parsed)))) {
    throw badRequest("sig does not verify");
  }

  // A device revoked during the awaits above must not install a key it would know.
  stillActiveCaller(call);
  if (!isNextKv(hub.sql, kv)) {
    throw new HttpError("conflict", "kv must be the current kv + 1", { kv: latestKv(hub.sql) ?? 1 });
  }
  insertKeyring(hub.sql, kv, by, sig, JSON.stringify(boxes));
  broadcastDir(hub.ctx);
  return ok();
};

export const get: Handler = (call) => {
  const have = parseIntParam(call.url.searchParams.get("have"), "have", 0, 0, U32_MAX);
  const versions = keyringAfter(call.hub.sql, have).map((r) => ({
    kv: r.kv,
    by: r.by_device,
    sig: r.sig,
    boxes: JSON.parse(r.boxes) as unknown,
  }));
  return ok({ versions });
};
