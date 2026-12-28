// Directory (SPEC §5, §6): list, publish record, revoke.

import { callerOf, ok, stillActiveCaller, type Handler, type HubRuntime } from "../call";
import { b64decode } from "../encoding";
import { HttpError } from "../errors";
import { DEVICE_ID } from "../ids";
import { parseRecord } from "../record";
import { broadcastDir, revokeSockets } from "../sockets";
import {
  activeDeviceIds,
  deleteDevice,
  getDevice,
  listActiveDevices,
  setRecord,
  type DeviceRow,
} from "../store/devices";
import { deleteBlobsOf } from "../store/blobs";
import { dropRecipient } from "../store/messages";
import { deletePairingsOf } from "../store/pairings";
import { SETUP_FINGERPRINT_KEY, getMeta } from "../store/meta";
import { expectKeys, expectObject, readJson } from "../validate";

export const list: Handler = ({ hub }) => {
  const devices = listActiveDevices(hub.sql).map((d) => ({
    id: d.id,
    sign_pub: d.sign_pub,
    kx_pub: d.kx_pub,
    created_at: d.created_at,
    last_seen: d.last_seen,
    ...(d.record === null ? {} : { record: JSON.parse(d.record) as unknown }),
  }));
  return ok({ devices });
};

export const putRecord: Handler = async (call) => {
  const caller = callerOf(call);
  const body = expectObject(await readJson(call.request), "body");
  expectKeys(body, "body", ["record"]);
  const record = await parseRecord(body.record, caller.id, b64decode(caller.sign_pub)!);
  stillActiveCaller(call);
  setRecord(call.hub.sql, caller.id, JSON.stringify(record));
  broadcastDir(call.hub.ctx, caller.id);
  return ok();
};

export const revoke: Handler = async (call) => {
  const { hub } = call;
  const param = call.params.id!;
  const id = param === "self" ? callerOf(call).id : param;
  const device = DEVICE_ID.test(id) ? getDevice(hub.sql, id) : null;
  if (!device) throw new HttpError("not_found", "no such device");
  await removeDevice(hub, device, call.now);
  return ok();
};

/** Deletes a device and everything pending for it, and tells the others. */
export async function removeDevice(hub: HubRuntime, device: DeviceRow, now: number): Promise<void> {
  const { id } = device;
  // Without an active device nobody can pair or rekey, so the Hub erases itself and is unclaimed
  // again. Its setup token stays spent, so only a new one can claim it (SPEC §5.4).
  if (device.status === "active" && activeDeviceIds(hub.sql).size === 1) {
    await hub.wipe(getMeta(hub.sql, SETUP_FINGERPRINT_KEY) ?? undefined);
    return;
  }
  deleteDevice(hub.sql, id);
  dropRecipient(hub.sql, id, device.cursor, now);
  deleteBlobsOf(hub.sql, id);
  deletePairingsOf(hub.sql, id);
  revokeSockets(hub.ctx, id);
  broadcastDir(hub.ctx, id);
}
