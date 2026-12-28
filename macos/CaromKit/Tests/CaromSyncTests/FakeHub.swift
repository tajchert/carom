import CaromHub
import CaromProtocol
import Foundation

/// An in-memory Hub with the SPEC §6 semantics the clients depend on: auth and pending devices,
/// pairing, keyring serialization, directory, message posting (shape, from, signature, inactive
/// recipients, dedupe, collapse), fetch and cumulative acks. Frames that a real Hub would push
/// over the WebSocket are recorded per device.
actor FakeHub {
    struct Device {
        var id: String
        var signPub: String
        var kxPub: String
        var token: String
        var active: Bool
        var createdAt: Int
        var record: JSON?
        var cursor = 0
    }

    struct Pairing {
        var offerer: String
        var expiresAt: Int
        var state: PairStatus.State = .waiting
        var candidate: String?
        var mac: String?
        var pop: String?
        var box: JSON?
    }

    struct Stored {
        var seq: Int
        var from: String
        var msgId: String
        var collapse: String?
        var pending: Set<String>
        var envelope: JSON
    }

    let setupToken: String
    private(set) var claimed = false
    private var devices: [String: Device] = [:]
    private var pairings: [String: Pairing] = [:]
    private var keyring: [Int: JSON] = [:]
    private var messages: [Stored] = []
    private var seenMsgIds: [String: Int] = [:]  // "from/msg_id" -> seq
    private var nextSeq = 1
    private(set) var frames: [String: [ServerFrame]] = [:]
    private var injected: [HubError] = []
    private(set) var postCount = 0
    private var blobs: [String: Data] = [:]
    private(set) var recordPuts = 0
    var now: Int { Int(Date().timeIntervalSince1970 * 1000) }

    init(setupToken: String = "correct-horse-battery-staple-0123456789") { self.setupToken = setupToken }

    nonisolated func client(_ token: String?) -> FakeHubClient { FakeHubClient(hub: self, token: token) }
    nonisolated var factory: HubFactory { { _, token in self.client(token) } }

    /// The next `postMessage` calls fail with these errors (transport faults, 5xx, ...).
    func injectPostFailures(_ errors: [HubError]) { injected = errors }

    private var holdingPosts = false
    private var heldPosts: [CheckedContinuation<Void, Never>] = []
    var heldPostCount: Int { heldPosts.count }

    /// Posts wait before reaching the Hub until `releasePosts`.
    func holdPosts() { holdingPosts = true }
    func releasePosts() {
        holdingPosts = false
        for c in heldPosts { c.resume() }
        heldPosts = []
    }
    func waitWhileHeld() async {
        if holdingPosts { await withCheckedContinuation { heldPosts.append($0) } }
    }

    private var holdingListings = false
    private var heldListings: [CheckedContinuation<Void, Never>] = []
    var heldListingCount: Int { heldListings.count }

    /// Answers to `devices` are computed, then wait until `releaseListings`.
    func holdListings() { holdingListings = true }
    func releaseListings() {
        holdingListings = false
        for c in heldListings { c.resume() }
        heldListings = []
    }
    func waitWhileListingHeld() async {
        if holdingListings { await withCheckedContinuation { heldListings.append($0) } }
    }

    enum Route { case devices, keyring, putKeyring, putRecord, revoke }
    private var failures: [Route: [(error: HubError, afterEffect: Bool)]] = [:]

    /// The next calls of `route` fail, one per error; with `afterEffect` the Hub applies the call
    /// and only its response is lost.
    func fail(_ route: Route, _ errors: [HubError], afterEffect: Bool = false) {
        failures[route, default: []] += errors.map { ($0, afterEffect) }
    }

    private func failIfInjected(_ route: Route, afterEffect: Bool = false) throws(HubError) {
        guard let next = failures[route]?.first, next.afterEffect == afterEffect else { return }
        failures[route]?.removeFirst()
        throw next.error
    }

    /// Deletes a device behind everyone's back (as another client's revoke would).
    func forceRemove(_ id: String) { devices[id] = nil }

    func framesFor(_ id: String) -> [ServerFrame] { frames[id] ?? [] }
    /// The `msg` frames pushed to `id`, as sent over the WebSocket.
    func messageFrames(for id: String) -> [(seq: Int, text: String)] {
        framesFor(id).compactMap {
            guard case .msg(let seq, let envelope) = $0 else { return nil }
            return (seq, JSON.object(["t": "msg", "seq": JSON(seq), "envelope": envelope]).serialized())
        }
    }
    func activeIds() -> [String] { devices.values.filter(\.active).map(\.id).sorted() }
    func pendingCount(for id: String) -> Int { messages.filter { $0.pending.contains(id) }.count }
    func keyringVersions() -> [Int] { keyring.keys.sorted() }

    // MARK: - Helpers

    private func fail(_ status: Int, _ code: String, extra: JSONObject = [:]) -> HubError {
        var body = extra
        body["error"] = ["code": .string(code), "message": "fake"]
        return .api(HubAPIError(status: status, code: HubErrorCode(code), message: "fake", body: .object(body)))
    }

    private func caller(_ token: String?, allowPending: Bool = false) throws(HubError) -> Device {
        guard let token else { throw .missingToken }
        guard let d = devices.values.first(where: { $0.token == token }) else { throw fail(401, "unauthorized") }
        guard d.active || allowPending else { throw fail(403, "forbidden") }
        return d
    }

    private func push(_ id: String, _ frame: ServerFrame) { frames[id, default: []].append(frame) }

    private func broadcastDir(except: String? = nil) {
        for id in devices.keys where id != except { push(id, .dir) }
    }

    private func mint(_ id: String) -> String {
        Token.make(tokenKey: KDF.tokenKey(setupToken: setupToken), deviceId: id, rand: Wire.randomBytes(32))
    }

    // MARK: - Routes

    func info() -> HubInfo {
        HubInfo(name: "carom-hub", protocolVersion: 1, version: "fake", setupDone: claimed, jurisdiction: nil)
    }

    func setup(_ token: String, _ signPub: Data, _ kxPub: Data) throws(HubError) -> HubCredentials {
        let id = DeviceID.from(signPub: signPub)
        if claimed {
            // A repeat by the claiming device while it is still the only one gets a fresh token.
            guard token == setupToken, devices.count == 1, let d = devices[id], d.signPub == B64.encode(signPub) else {
                throw fail(409, "conflict")
            }
            let t = mint(id)
            devices[id]?.token = t
            return try deliverSetup(HubCredentials(deviceId: id, token: t))
        }
        guard token == setupToken else { throw fail(403, "forbidden") }
        let t = mint(id)
        devices[id] = Device(id: id, signPub: B64.encode(signPub), kxPub: B64.encode(kxPub), token: t, active: true,
                             createdAt: now)
        claimed = true
        return try deliverSetup(HubCredentials(deviceId: id, token: t))
    }

    private var loseSetupResponses = 0
    /// The next `count` setups take effect on the Hub but their response is lost.
    func loseSetupResponses(_ count: Int) { loseSetupResponses = count }

    private func deliverSetup(_ creds: HubCredentials) throws(HubError) -> HubCredentials {
        guard loseSetupResponses == 0 else {
            loseSetupResponses -= 1
            throw .transport(.networkConnectionLost)
        }
        return creds
    }

    func putKeyring(_ token: String?, _ v: KeyringVersion) throws(HubError) {
        try failIfInjected(.putKeyring)
        let c = try caller(token)
        guard v.by == c.id else { throw fail(403, "forbidden") }
        let latest = keyring.keys.max()
        guard latest == nil ? v.kv == 2 : v.kv == latest! + 1 else {
            throw fail(409, "conflict", extra: ["kv": JSON(latest ?? 1)])
        }
        keyring[v.kv] = v.json
        broadcastDir()
        try failIfInjected(.putKeyring, afterEffect: true)
    }

    func getKeyring(_ token: String?, _ have: Int) throws(HubError) -> [JSON] {
        try failIfInjected(.keyring)
        _ = try caller(token)
        return keyring.keys.sorted().filter { $0 > have }.map { keyring[$0]! }
    }

    func pairOffer(_ token: String?) throws(HubError) -> PairOffer {
        let c = try caller(token)
        let id = B64.encode(Wire.randomBytes(16))
        pairings[id] = Pairing(offerer: c.id, expiresAt: now + 300_000)
        return PairOffer(pairId: id, expiresAt: now + 300_000)
    }

    private func candidateJSON(_ p: Pairing) -> JSON? {
        guard let id = p.candidate, let d = devices[id], let mac = p.mac, let pop = p.pop else { return nil }
        return ["device_id": .string(id), "sign_pub": .string(d.signPub), "kx_pub": .string(d.kxPub),
                "mac": .string(mac), "pop": .string(pop)]
    }

    func pairStatus(_ token: String?, _ pairId: String) throws(HubError) -> PairStatus {
        let c = try caller(token)
        guard let p = pairings[pairId], p.offerer == c.id else { throw fail(404, "not_found") }
        return PairStatus(status: p.state, candidate: candidateJSON(p))
    }

    func pairAccept(_ body: PairAcceptBody) throws(HubError) -> HubCredentials {
        guard var p = pairings[body.pairId] else { throw fail(404, "not_found") }
        guard p.state == .waiting else { throw fail(409, "conflict") }
        guard let signPub = B64.decode(body.signPub, length: 32) else { throw fail(400, "bad_request") }
        let id = DeviceID.from(signPub: signPub)
        guard devices[id] == nil else { throw fail(409, "conflict") }
        let t = mint(id)
        devices[id] = Device(id: id, signPub: body.signPub, kxPub: body.kxPub, token: t, active: false, createdAt: now)
        p.state = .accepted
        p.candidate = id
        p.mac = body.mac
        p.pop = body.pop
        pairings[body.pairId] = p
        if let cj = candidateJSON(p) { push(p.offerer, .pair(pairId: body.pairId, candidate: cj)) }
        return HubCredentials(deviceId: id, token: t)
    }

    func pairWelcome(_ token: String?, _ pairId: String, _ box: Box) throws(HubError) {
        let c = try caller(token)
        guard var p = pairings[pairId], p.offerer == c.id else { throw fail(404, "not_found") }
        guard p.state == .accepted, let cand = p.candidate, devices[cand]?.active == false else {
            throw fail(409, "conflict")
        }
        devices[cand]?.active = true
        p.state = .done
        p.box = box.json
        pairings[pairId] = p
        broadcastDir()
    }

    func pairReject(_ token: String?, _ pairId: String) throws(HubError) {
        let c = try caller(token)
        guard let p = pairings[pairId], p.offerer == c.id else { throw fail(404, "not_found") }
        guard p.state != .done else { throw fail(409, "conflict") }
        if let cand = p.candidate { devices[cand] = nil }
        pairings[pairId] = nil
    }

    func pairWelcomeFetch(_ token: String?, _ pairId: String) throws(HubError) -> JSON? {
        let c = try caller(token, allowPending: true)
        guard let p = pairings[pairId], p.candidate == c.id else { throw fail(404, "not_found") }
        return p.state == .done ? p.box : nil
    }

    func listDevices(_ token: String?) throws(HubError) -> [DeviceListing] {
        try failIfInjected(.devices)
        _ = try caller(token)
        return devices.values.filter(\.active).sorted { $0.id < $1.id }.map {
            DeviceListing(id: $0.id, signPub: $0.signPub, kxPub: $0.kxPub, createdAt: $0.createdAt, lastSeen: now,
                          record: $0.record)
        }
    }

    func putRecord(_ token: String?, _ record: SealedRecord) throws(HubError) {
        try failIfInjected(.putRecord)
        let c = try caller(token)
        guard record.id == c.id else { throw fail(400, "bad_request") }
        devices[c.id]?.record = record.json
        recordPuts += 1
        broadcastDir(except: c.id)
    }

    func revoke(_ token: String?, _ target: String) throws(HubError) {
        try failIfInjected(.revoke)
        let c = try caller(token)
        let id = target == "self" ? c.id : target
        guard devices[id] != nil else { throw fail(404, "not_found") }
        devices[id] = nil
        for i in messages.indices { messages[i].pending.remove(id) }
        push(id, .revoked)
        broadcastDir(except: id)
        try failIfInjected(.revoke, afterEffect: true)
    }

    func post(_ token: String?, _ envelope: Envelope) throws(HubError) -> PostResult {
        postCount += 1
        if !injected.isEmpty { throw injected.removeFirst() }
        let c = try caller(token)
        guard case .success(let env) = EnvelopeCodec.validateShape(envelope.json) else { throw fail(400, "bad_request") }
        guard env.from == c.id else { throw fail(403, "forbidden") }
        guard let pub = B64.decode(c.signPub), env.verifySignature(signPub: pub) else { throw fail(400, "bad_request") }
        let inactive = env.to.filter { devices[$0]?.active != true }
        if !inactive.isEmpty { throw fail(409, "conflict", extra: ["inactive": JSON(inactive)]) }
        if let seq = seenMsgIds["\(env.from)/\(env.msgId)"] { return PostResult(seq: seq, duplicate: true, superseded: false) }
        if let collapse = env.collapse,
           let i = messages.firstIndex(where: { $0.from == env.from && $0.collapse == collapse }) {
            if env.msgId < messages[i].msgId { return PostResult(seq: nil, duplicate: false, superseded: true) }
            messages.remove(at: i)
        }
        let seq = nextSeq
        nextSeq += 1
        seenMsgIds["\(env.from)/\(env.msgId)"] = seq
        messages.append(Stored(seq: seq, from: env.from, msgId: env.msgId, collapse: env.collapse,
                               pending: Set(env.to), envelope: env.json))
        for id in env.to { push(id, .msg(seq: seq, envelope: env.json)) }
        return PostResult(seq: seq, duplicate: false, superseded: false)
    }

    func fetch(_ token: String?, _ limit: Int) throws(HubError) -> MessagePage {
        let c = try caller(token)
        let mine = messages.filter { $0.pending.contains(c.id) && $0.seq > c.cursor }.sorted { $0.seq < $1.seq }
        return MessagePage(messages: mine.prefix(limit).map { InboundMessage(seq: $0.seq, envelope: $0.envelope) },
                           more: mine.count > limit)
    }

    func putBlob(_ token: String?, _ id: String, _ ct: Data) throws(HubError) -> BlobInfo {
        _ = try caller(token)
        guard B64.encode(Crypto.sha256(ct)) == id else { throw fail(400, "bad_request") }
        blobs[id] = ct
        return BlobInfo(id: id, size: ct.count, expiresAt: now + 3_600_000)
    }

    func hasBlob(_ token: String?, _ id: String) throws(HubError) -> Bool {
        _ = try caller(token)
        return blobs[id] != nil
    }

    func getBlob(_ token: String?, _ id: String) throws(HubError) -> Data? {
        _ = try caller(token)
        return blobs[id]
    }

    /// Stores a blob as if a phone had uploaded it.
    func seedBlob(id: String, ct: Data) { blobs[id] = ct }

    /// Replaces a stored blob behind everyone's back (a corrupt or swapped answer).
    func corruptBlob(_ id: String, with data: Data) { blobs[id] = data }

    func ack(_ token: String?, _ upTo: Int) throws(HubError) {
        let c = try caller(token)
        let target = min(upTo, nextSeq - 1)
        guard target > c.cursor else { return }
        devices[c.id]?.cursor = target
        for i in messages.indices where messages[i].seq <= target { messages[i].pending.remove(c.id) }
        messages.removeAll { $0.pending.isEmpty }
    }
}

struct FakeHubClient: HubAPI {
    let hub: FakeHub
    let token: String?

    func info() async throws(HubError) -> HubInfo { await hub.info() }
    func setup(setupToken: String, signPub: Data, kxPub: Data) async throws(HubError) -> HubCredentials {
        try await hub.setup(setupToken, signPub, kxPub)
    }
    func putKeyring(_ version: KeyringVersion) async throws(HubError) { try await hub.putKeyring(token, version) }
    func keyring(have: Int) async throws(HubError) -> [JSON] { try await hub.getKeyring(token, have) }
    func pairOffer() async throws(HubError) -> PairOffer { try await hub.pairOffer(token) }
    func pairStatus(pairId: String) async throws(HubError) -> PairStatus { try await hub.pairStatus(token, pairId) }
    func pairAccept(_ body: PairAcceptBody) async throws(HubError) -> HubCredentials { try await hub.pairAccept(body) }
    func pairWelcome(pairId: String, box: Box) async throws(HubError) { try await hub.pairWelcome(token, pairId, box) }
    func pairReject(pairId: String) async throws(HubError) { try await hub.pairReject(token, pairId) }
    func pairWelcomeFetch(pairId: String) async throws(HubError) -> JSON? {
        try await hub.pairWelcomeFetch(token, pairId)
    }
    func devices() async throws(HubError) -> [DeviceListing] {
        let listing = try await hub.listDevices(token)
        await hub.waitWhileListingHeld()
        return listing
    }
    func putRecord(_ record: SealedRecord) async throws(HubError) { try await hub.putRecord(token, record) }
    func revoke(deviceId: String) async throws(HubError) { try await hub.revoke(token, deviceId) }
    func postMessage(_ envelope: Envelope) async throws(HubError) -> PostResult {
        await hub.waitWhileHeld()
        return try await hub.post(token, envelope)
    }
    func fetchMessages(limit: Int) async throws(HubError) -> MessagePage { try await hub.fetch(token, limit) }
    func ack(upTo: Int) async throws(HubError) { try await hub.ack(token, upTo) }
    func putBlob(id: String, ct: Data, ttlS: Int, msgId: String?) async throws(HubError) -> BlobInfo {
        try await hub.putBlob(token, id, ct)
    }
    func headBlob(id: String, touchTtlS: Int?) async throws(HubError) -> Bool { try await hub.hasBlob(token, id) }
    func getBlob(id: String) async throws(HubError) -> Data? { try await hub.getBlob(token, id) }
}
