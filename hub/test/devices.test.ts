import { beforeEach, describe, expect, it } from "vitest";
import {
  api,
  call,
  connect,
  expectError,
  fillQueue,
  hubSql,
  pairDevice,
  send,
  setupFirstDevice,
  setupTokenBody,
  TestDevice,
  wipeHub,
  type Json,
} from "./helpers";

beforeEach(wipeHub);

describe("GET /v1/devices", () => {
  it("lists active devices with their public keys", async () => {
    const a = await setupFirstDevice();
    const b = await pairDevice(a);
    const { devices } = await call("GET", "/v1/devices", { token: b.token });
    expect(devices).toHaveLength(2);
    const entryA = devices.find((d: Json) => d.id === a.id);
    expect(entryA).toEqual({
      id: a.id,
      sign_pub: a.keys.sign_pub,
      kx_pub: a.keys.kx_pub,
      created_at: expect.any(Number),
      last_seen: expect.any(Number),
    });
  });
});

describe("PUT /v1/devices/self/record", () => {
  it("stores the sealed record and notifies the others", async () => {
    const a = await setupFirstDevice();
    const b = await pairDevice(a);
    const socket = await connect(b);
    const record = a.record();
    await call("PUT", "/v1/devices/self/record", { token: a.token, body: { record } });
    expect(await socket.next()).toEqual({ t: "dir" });
    const { devices } = await call("GET", "/v1/devices", { token: b.token });
    expect(devices.find((d: Json) => d.id === a.id).record).toEqual(record);
    socket.ws.close();
  });

  it("rejects someone else's record, a bad signature and bad shapes", async () => {
    const a = await setupFirstDevice();
    const b = await pairDevice(a);
    await expectError(api("PUT", "/v1/devices/self/record", { token: a.token, body: { record: b.record() } }), 403, "forbidden");
    const record = a.record();
    await expectError(api("PUT", "/v1/devices/self/record", { token: a.token, body: { record: { ...record, updated: record.updated + 1 } } }), 400, "bad_request");
    await expectError(api("PUT", "/v1/devices/self/record", { token: a.token, body: { record: { ...record, extra: 1 } } }), 400, "bad_request");
    await expectError(api("PUT", "/v1/devices/self/record", { token: a.token, body: {} }), 400, "bad_request");
  });
});

describe("removed push routes", () => {
  it("answer 404 not_found like any unknown route", async () => {
    const a = await setupFirstDevice();
    for (const method of ["PUT", "DELETE"]) {
      await expectError(api(method, "/v1/devices/self/push", { token: a.token, body: method === "PUT" ? {} : undefined }), 404, "not_found");
    }
  });
});

describe("DELETE /v1/devices/:id", () => {
  it("revokes a device: token dead, deliveries dropped, revoked + dir frames", async () => {
    const a = await setupFirstDevice();
    const b = await pairDevice(a);
    const c = await pairDevice(a);
    const socketB = await connect(b);
    const socketC = await connect(c);
    await send(a, { to: [b.id] });
    await send(a, { to: [b.id, c.id] });
    await socketB.next((f: Json) => f.t === "msg");

    await call("DELETE", `/v1/devices/${b.id}`, { token: a.token });
    expect(await socketB.next((f: Json) => f.t === "revoked")).toEqual({ t: "revoked" });
    const closed = await socketB.closed;
    expect(closed.code).toBe(4001);
    expect(await socketC.next((f: Json) => f.t === "dir")).toEqual({ t: "dir" });

    await expectError(api("GET", "/v1/devices", { token: b.token }), 401, "unauthorized");
    const recipients = await hubSql<{ recipients: string }>("SELECT recipients FROM messages WHERE envelope IS NOT NULL");
    expect(recipients.map((r) => JSON.parse(r.recipients))).toEqual([[c.id]]);
    const body = await expectError(api("POST", "/v1/messages", { token: a.token, body: { envelope: a.seal({ to: [b.id] }) } }), 409, "conflict");
    expect(body.inactive).toEqual([b.id]);
    socketC.ws.close();
  });

  it("erases the Hub when the last active device leaves, and spends its setup token", async () => {
    const a = await setupFirstDevice();
    const candidate = new TestDevice();
    const { pair_id } = await call("POST", "/v1/pair/offer", { token: a.token, body: {} });
    await call("POST", "/v1/pair/accept", { body: candidate.pairRequest(pair_id, crypto.getRandomValues(new Uint8Array(32))) });
    await fillQueue(a, [a.id], 1);
    const socket = await connect(a);
    await call("DELETE", "/v1/devices/self", { token: a.token });
    expect((await socket.closed).code).toBe(4001);
    expect((await call("GET", "/v1/info")).setup_done).toBe(false);
    for (const table of ["devices", "messages", "pairings", "keyring", "blobs"]) expect(await hubSql(`SELECT * FROM ${table}`)).toEqual([]);
    expect(await hubSql("SELECT key FROM meta ORDER BY key")).toEqual([{ key: "schema_version" }, { key: "spent_setup_fingerprint" }]);
    // The old setup token (an old QR code) cannot claim the Hub again; only a new token can.
    const res = await api("POST", "/v1/setup", { body: { ...setupTokenBody(), ...new TestDevice().keys } });
    expect(res.status).toBe(409);
    expect(await res.json()).toMatchObject({ error: { code: "conflict", message: expect.stringContaining("carom-hub reset") }, reason: "setup_token_spent" });
    expect((await call("GET", "/v1/info")).setup_done).toBe(false);
    // A spent marker for another token never blocks this one, and a new claim clears it.
    await hubSql("UPDATE meta SET value = 'another-token-fingerprint' WHERE key = 'spent_setup_fingerprint'");
    await setupFirstDevice();
    expect(await hubSql("SELECT key FROM meta WHERE key = 'spent_setup_fingerprint'")).toEqual([]);
  });

  it("allows self and 404s unknown ids", async () => {
    const a = await setupFirstDevice();
    const b = await pairDevice(a);
    await expectError(api("DELETE", `/v1/devices/${new TestDevice().id}`, { token: a.token }), 404, "not_found");
    await call("DELETE", "/v1/devices/self", { token: b.token });
    await expectError(api("GET", "/v1/devices", { token: b.token }), 401, "unauthorized");
    expect((await call("GET", "/v1/devices", { token: a.token })).devices).toHaveLength(1);
  });
});
