import { beforeEach, describe, expect, it } from "vitest";
import { api, b64, call, connect, expectError, pairDevice, setupFirstDevice, wipeHub } from "./helpers";

beforeEach(wipeHub);

const box = () => ({ epk: b64(crypto.getRandomValues(new Uint8Array(32))), ct: b64(crypto.getRandomValues(new Uint8Array(48))) });

describe("keyring", () => {
  it("serializes versions: kv must be current + 1", async () => {
    const a = await setupFirstDevice();
    const b = await pairDevice(a);
    const socket = await connect(b);
    const v2 = a.keyring(2, { [a.id]: box(), [b.id]: box() });
    await call("PUT", "/v1/keyring", { token: a.token, body: v2 });
    expect(await socket.next()).toEqual({ t: "dir" });
    // A concurrent rekey to the same kv loses.
    await expectError(api("PUT", "/v1/keyring", { token: b.token, body: b.keyring(2, v2.boxes) }), 409, "conflict");
    await expectError(api("PUT", "/v1/keyring", { token: b.token, body: b.keyring(4, v2.boxes) }), 409, "conflict");
    const v3 = b.keyring(3, { [a.id]: box(), [b.id]: box() });
    await call("PUT", "/v1/keyring", { token: b.token, body: v3 });

    expect(await call("GET", "/v1/keyring", { token: a.token })).toEqual({ versions: [v2, v3] });
    expect(await call("GET", "/v1/keyring?have=2", { token: a.token })).toEqual({ versions: [v3] });
    expect(await call("GET", "/v1/keyring?have=3", { token: a.token })).toEqual({ versions: [] });
    socket.ws.close();
  });

  it("accepts only kv 2 on an empty keyring: kv 1 is the setup key and never stored", async () => {
    const a = await setupFirstDevice();
    const kv1 = await expectError(api("PUT", "/v1/keyring", { token: a.token, body: a.keyring(1, { [a.id]: box() }) }), 409, "conflict");
    expect(kv1.kv).toBe(1);
    await expectError(api("PUT", "/v1/keyring", { token: a.token, body: a.keyring(3, { [a.id]: box() }) }), 409, "conflict");
    expect(await call("GET", "/v1/keyring?have=0", { token: a.token })).toEqual({ versions: [] });
    await call("PUT", "/v1/keyring", { token: a.token, body: a.keyring(2, { [a.id]: box() }) });
  });

  it("validates the request", async () => {
    const a = await setupFirstDevice();
    const b = await pairDevice(a);
    const good = a.keyring(2, { [a.id]: box() });
    await expectError(api("PUT", "/v1/keyring", { token: a.token, body: { ...good, by: b.id } }), 403, "forbidden");
    for (const bad of [
      { ...good, kv: 0 },
      { ...good, boxes: {} },
      { ...good, boxes: { nope: box() } },
      { ...good, boxes: { [a.id]: { epk: "AA", ct: box().ct } } },
      { ...good, sig: "AA" },
      { ...good, extra: 1 },
    ]) {
      await expectError(api("PUT", "/v1/keyring", { token: a.token, body: bad }), 400, "bad_request");
    }
    await expectError(api("GET", "/v1/keyring?have=-1", { token: a.token }), 400, "bad_request");
  });

  it("refuses a bad signature without using up the kv", async () => {
    const a = await setupFirstDevice();
    const b = await pairDevice(a);
    const good = a.keyring(2, { [a.id]: box(), [b.id]: box() });
    for (const bad of [
      { ...good, sig: b.keyring(2, good.boxes).sig },
      { ...good, boxes: { ...good.boxes, [b.id]: box() } },
      { ...good, boxes: { [a.id]: good.boxes[a.id] } },
    ]) {
      await expectError(api("PUT", "/v1/keyring", { token: a.token, body: bad }), 400, "bad_request");
    }
    await call("PUT", "/v1/keyring", { token: a.token, body: good });
  });
});
