import CaromHub
import CaromProtocol
import CaromStore
import Foundation
import os

/// The sync engine from docs/CLIENTS.md: onboarding (setup, join), pairing as inviter,
/// directory refresh and trust, the send pipeline with an outbox, the receive pipeline, rekey on
/// revoke, and revoked handling.
///
/// Usage from the app:
///
///     let engine = SyncEngine(configuration: .init(deviceName: Host.current().localizedName ?? "Mac"),
///                             secrets: KeychainSecretStore(), state: try .applicationSupport(),
///                             hub: HubClient.factory())
///     try await engine.load()
///     await engine.setHandler(myHandler)
///     if await engine.isConfigured { _ = await engine.startRealtime() }
///
/// Errors are `SyncError` or `HubError`.
public actor SyncEngine {
    private let config: SyncConfiguration
    private let vault: SecretVault
    private let stateStore: any StateStore
    private let hubFactory: HubFactory
    private let clock: @Sendable () -> Int
    private let random: RandomSource
    private let log = Logger(subsystem: "app.carom.kit", category: "sync")

    private var handler: (any SyncHandler)?
    private var secrets: DeviceSecrets?
    private var state = SyncState()
    private var generator: UUIDv7Generator
    private var echo = EchoSuppressor()
    private var offers: [String: Offer] = [:]
    private var pendingJoin: PendingJoin?
    private var refreshTask: Task<Void, any Error>?
    private var socket: HubSocket?
    private var socketTask: Task<Void, Never>?
    private let realtime = RealtimeStateBroadcaster()
    private var stateDirty = false
    private var persistTask: Task<Void, Never>?
    private var persistGeneration = 0
    /// Queued messages being posted right now, so overlapping flushes don't post them twice.
    private var delivering: Set<String> = []
    private var flushing = false
    /// The connection came back during a flush, so it owes another pass without the waits.
    private var flushAgain = false
    /// Revokes and rekey retries in progress; a retry waits until there are none.
    private var rekeysRunning = 0
    /// Counts revokes, so a rekey retry can tell that one started during its refresh.
    private var revokesStarted = 0
    private var rekeyRetry = RepairRetry()
    private var publishRetry = RepairRetry()
    /// Socket messages not handled yet, in seq order. None of them is acknowledged, so the Hub
    /// sends them again on the next connection.
    private var inbox: [InboundMessage] = []
    private var inboxTask: Task<Void, Never>?
    /// The wait before messages held back by a failed refresh are tried again.
    private var inboxPause: Task<Void, Never>?
    /// The receiver's view of `state.seen` and `state.sent`, kept between messages so each
    /// message does not copy them. Nil means rebuild from `state`.
    private var receiveLookups: ReceiveLookups?

    private struct ReceiveLookups {
        var seen: Set<String>
        var recipients: [String: [String]]
        var keys: [String: String]
        var types: [String: String]
        var sessions: [String: String]

        init(_ state: SyncState) {
            seen = Set(state.seen.keys)
            recipients = state.sent.mapValues(\.peers)
            keys = state.sent.compactMapValues(\.key)
            types = state.sent.compactMapValues(\.type)
            sessions = state.sent.compactMapValues(\.session)
        }

        mutating func noteSent(_ msgId: String, _ ref: MessageRef) {
            recipients[msgId] = ref.peers
            keys[msgId] = ref.key
            types[msgId] = ref.type
            sessions[msgId] = ref.session
        }
    }

    /// When a failed background repair (a rekey or a record publish) may run again.
    private struct RepairRetry {
        private var attempts = 0
        private var nextAttemptAt = 0
        /// Failed in a way that waiting does not fix: off until a reconnect or a `dir` frame.
        private var isRefused = false

        func isDue(now: Int, ignoringBackoff: Bool) -> Bool {
            !isRefused && (ignoringBackoff || nextAttemptAt <= now)
        }

        mutating func failed(isTransient: Bool, now: Int, delay: (_ attempts: Int) -> Int) {
            attempts += 1
            nextAttemptAt = now + delay(attempts)
            isRefused = !isTransient
        }
    }

    private struct Offer {
        let secret: Data
        let expiresAt: Int
        var verified: VerifiedCandidate?
    }

    private struct PendingJoin {
        let hubURL: String
        let pairId: String
        let secret: Data
        let identity: DeviceIdentity
        let token: String
    }

    public init(configuration: SyncConfiguration, secrets: any SecretStore, state: any StateStore,
                hub: @escaping HubFactory, clock: @escaping @Sendable () -> Int = SyncEngine.systemClock,
                random: @escaping RandomSource = systemRandom) {
        config = configuration
        vault = SecretVault(store: secrets)
        stateStore = state
        hubFactory = hub
        self.clock = clock
        self.random = random
        generator = UUIDv7Generator(now: clock, random: random)
    }

    public static let systemClock: @Sendable () -> Int = { Int(Date().timeIntervalSince1970 * 1000) }

    public func setHandler(_ handler: (any SyncHandler)?) { self.handler = handler }

    /// Loads keys and state. Returns whether the device is set up. When state exists but the
    /// keys are gone (no Keychain item: reinstall, restore), the state is discarded and onboarding
    /// starts again. Keys that exist but can't be used (the Keychain refused the read, the state
    /// is unreadable or missing) are never discarded here: this throws
    /// `SyncError.storedIdentity`, and setup and join stay blocked until a retry succeeds or the
    /// user confirms `wipe()`.
    @discardableResult
    public func load() throws -> Bool {
        let loadedSecrets: DeviceSecrets?
        do { loadedSecrets = try vault.load() } catch {
            log.error("keys unreadable")
            throw SyncError.storedIdentity(.keysUnreadable)
        }
        let loadedState: SyncState?
        do { loadedState = try stateStore.load() } catch {
            log.error("state unreadable")
            guard loadedSecrets == nil else { throw SyncError.storedIdentity(.stateUnreadable) }
            secrets = nil
            replaceState(SyncState())
            try stateStore.wipe()
            return false
        }
        if let loadedSecrets {
            guard var loadedState, loadedState.deviceId == loadedSecrets.identity.deviceId else {
                throw SyncError.storedIdentity(.stateMissing)
            }
            secrets = loadedSecrets
            loadedState.prune(now: clock())
            replaceState(loadedState)
            if let last = state.lastMsgId { generator.resume(after: last) }
            secrets?.pruneKeys(now: clock())
            mergeV2ReceiveDefaults()
        } else {
            secrets = nil
            replaceState(SyncState())
            if loadedState != nil { try stateStore.wipe() }
        }
        return isConfigured
    }

    /// Setup and join write a new identity: refuse while one is stored, readable or not.
    private func requireNoStoredIdentity() throws {
        guard !isConfigured else { throw SyncError.alreadyConfigured }
        let stored: DeviceSecrets?
        do { stored = try vault.load() } catch { throw SyncError.storedIdentity(.keysUnreadable) }
        if stored != nil { throw SyncError.storedIdentity(.stateMissing) }
    }

    // MARK: - Read-only state

    public var isConfigured: Bool { secrets != nil && state.deviceId != nil && state.hubURL != nil }
    public var deviceId: String? { state.deviceId }
    public var deviceName: String { state.deviceName }
    public var hubURL: String? { state.hubURL }
    public var fingerprint: String? { state.deviceId.map(DeviceID.fingerprint) }
    public var currentKv: Int? { secrets?.current?.kv }
    /// Trusted members (excluding this device), sorted by name.
    public var directory: [DirectoryEntry] {
        state.directory.values.sorted { ($0.record.name, $0.record.id) < ($1.record.name, $1.record.id) }
    }
    public var outbox: [OutboxItem] { state.outbox }

    /// State of the realtime WebSocket started by `startRealtime`.
    public nonisolated var realtimeState: RealtimeState { realtime.current }

    /// Yields the current realtime state, then every change. Each call returns an independent
    /// stream; cancel the consuming task to stop observing.
    public nonisolated func realtimeStates() -> AsyncStream<RealtimeState> { realtime.stream() }
    /// App settings persisted with the sync state (the kit does not interpret them).
    public var settings: [String: JSON] { state.settings }

    public func setSetting(_ key: String, _ value: JSON?) {
        state.settings[key] = value
        persist()
    }

    // MARK: - Onboarding: first device

    /// Sets up a new Hub from a `carom://setup` URI (SPEC §8, first device).
    public func setup(uri: String) async throws {
        guard case .setup(let hub, let token)? = QR.parse(uri) else { throw SyncError.invalidURI }
        try await setup(hubURL: hub, setupToken: token)
    }

    public func setup(hubURL rawHubURL: String, setupToken: String) async throws {
        try requireNoStoredIdentity()
        guard QR.isValidHubURL(rawHubURL), let hubURL = QR.normalizedHubURL(rawHubURL),
              let url = URL(string: hubURL) else { throw SyncError.invalidURI }
        let identity = try pendingSetupIdentity(hubURL: hubURL)
        let creds = try await hubFactory(url, nil).setup(setupToken: setupToken, signPub: identity.signPub,
                                                          kxPub: identity.kxPub)
        guard creds.deviceId == identity.deviceId else { throw SyncError.credentialsMismatch }
        try install(identity: identity, token: creds.token, hubURL: hubURL,
                    keys: [GroupKey(kv: 1, key: random(Carom.keyLength))])
        try await publishRecord()
        try await refreshDirectory()
    }

    /// The identity for a setup of `hubURL`: the one a previous attempt sent there (its answer
    /// may have been lost after the Hub was claimed), or a new one, stored before it is sent.
    /// A pending item that no longer decodes is replaced; a Keychain error stops the setup.
    private func pendingSetupIdentity(hubURL: String) throws -> DeviceIdentity {
        do {
            var pending: [PendingSetup]
            do { pending = try vault.loadPendingSetups() } catch SecretStoreError.corrupted {
                log.error("pending setup unreadable, replacing it")
                pending = []
            }
            if let match = pending.last(where: { $0.hubURL == hubURL }) { return match.identity }
            let identity = DeviceIdentity.generate(random: random)
            pending.append(PendingSetup(hubURL: hubURL, identity: identity))
            try vault.savePendingSetups(pending)
            return identity
        } catch {
            throw SyncError.store("\(error)")
        }
    }

    /// Writes the state, then the keys, then forgets the pending setup. Keys without a state
    /// would read as a damaged identity on the next launch; a state without keys is discarded by
    /// `load()` and the pending identity is reused.
    private func install(identity: DeviceIdentity, token: String, hubURL: String, keys: [GroupKey]) throws {
        try requireNoStoredIdentity()
        let newSecrets = DeviceSecrets(identity: identity, token: token, groupKeys: keys)
        var newState = SyncState()
        newState.hubURL = hubURL
        newState.deviceId = identity.deviceId
        newState.deviceName = config.deviceName
        cancelPendingPersist()
        do { try stateStore.save(newState) } catch { throw SyncError.store("\(error)") }
        do { try vault.save(newSecrets) } catch {
            try? stateStore.wipe()
            throw SyncError.store("\(error)")
        }
        do { try vault.clearPendingSetup() } catch { log.error("pending setup not cleared") }
        secrets = newSecrets
        replaceState(newState)
        stateDirty = false
    }

    // MARK: - Onboarding: joining through an existing member

    /// Scans a `carom://pair` URI and posts `POST /v1/pair/accept` (SPEC §8 step 2). Show the
    /// ticket's fingerprint, then call `completeJoin()`.
    public func beginJoin(uri: String) async throws -> JoinTicket {
        try requireNoStoredIdentity()
        guard case .pair(let hub, let pairId, let secret)? = QR.parse(uri), let url = URL(string: hub) else {
            throw SyncError.invalidURI
        }
        let identity = DeviceIdentity.generate(random: random)
        let body = Pairing.buildAccept(pairId: pairId, pairSecret: secret, identity: identity)
        let creds = try await hubFactory(url, nil).pairAccept(body)
        guard creds.deviceId == identity.deviceId else { throw SyncError.credentialsMismatch }
        pendingJoin = PendingJoin(hubURL: hub, pairId: pairId, secret: secret, identity: identity, token: creds.token)
        return JoinTicket(pairId: pairId, deviceId: identity.deviceId)
    }

    /// Polls for the welcome every 2 s, opens it, stores the keys, publishes our record and
    /// fetches the directory (SPEC §8 step 5). Cancel the calling task to give up.
    public func completeJoin() async throws {
        guard let join = pendingJoin, let url = URL(string: join.hubURL) else { throw SyncError.unknownPairing }
        let hub = hubFactory(url, join.token)
        let deadline = ContinuousClock.now + config.pairingTimeout
        var box: JSON?
        while box == nil {
            do {
                box = try await hub.pairWelcomeFetch(pairId: join.pairId)
            } catch {
                if error.status == 401 || error.status == 403 {
                    pendingJoin = nil
                    throw SyncError.pairingRejected
                }
                if !error.isRetryable { throw error }
            }
            if box != nil { break }
            guard ContinuousClock.now < deadline else {
                pendingJoin = nil
                throw SyncError.pairingExpired
            }
            try await Task.sleep(for: config.welcomePollInterval)
        }
        let welcome: Welcome
        switch Pairing.openWelcome(box!, pairId: join.pairId, selfId: join.identity.deviceId,
                                   kxSk: join.identity.kxSk, pairSecret: join.secret) {
        case .success(let w): welcome = w
        case .failure(let e):
            pendingJoin = nil
            throw SyncError.welcomeInvalid(e)
        }
        let now = clock()
        let newest = welcome.keys.map(\.kv).max() ?? 1
        let keys = welcome.groupKeys.map { GroupKey(kv: $0.key, key: $0.value, retiredAt: $0.key == newest ? nil : now) }
            .sorted { $0.kv < $1.kv }
        try install(identity: join.identity, token: join.token, hubURL: join.hubURL, keys: keys)
        pendingJoin = nil
        try await publishRecord()
        try await refreshDirectory()
    }

    /// `beginJoin` then `completeJoin`.
    public func join(uri: String) async throws {
        _ = try await beginJoin(uri: uri)
        try await completeJoin()
    }

    // MARK: - Pairing: the inviting device

    /// `POST /v1/pair/offer` and a fresh pair secret; show `uri` as a QR code for 5 minutes.
    public func createPairingInvite() async throws -> PairingInvite {
        let hub = try requireHub()
        guard let hubURL = state.hubURL else { throw SyncError.notConfigured }
        pruneOffers()
        let offer = try await hub.pairOffer()
        let secret = random(32)
        let uri: String
        do { uri = try QR.buildPairURI(hub: hubURL, pairId: offer.pairId, pairSecret: secret) } catch {
            throw SyncError.invalidURI
        }
        offers[offer.pairId] = Offer(secret: secret, expiresAt: offer.expiresAt)
        // Wipe the pair secret when the pairing expires even if nobody asks again (SPEC §8 step 3).
        let lifetime = max(0, offer.expiresAt - clock())
        Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(lifetime + 1))
            await self?.expireOffers()
        }
        return PairingInvite(pairId: offer.pairId, uri: uri, expiresAt: offer.expiresAt)
    }

    /// Polls `GET /v1/pair/:id` (the fallback when the WebSocket `pair` frame is missed).
    /// Returns the verified candidate once one has arrived.
    public func pollPairing(pairId: String) async throws -> VerifiedCandidate? {
        pruneOffers()
        guard let offer = offers[pairId] else { throw SyncError.unknownPairing }
        if let verified = offer.verified { return verified }
        let status = try await requireHub().pairStatus(pairId: pairId)
        guard let candidate = status.candidate else { return nil }
        return await candidateArrived(pairId: pairId, candidate: candidate)
    }

    /// Checks a candidate (SPEC §8 step 3). A mismatch rejects the pairing and warns the user.
    @discardableResult
    func candidateArrived(pairId: String, candidate: JSON) async -> VerifiedCandidate? {
        pruneOffers()
        guard var offer = offers[pairId] else { return nil }
        if let verified = offer.verified { return verified }
        switch Pairing.verifyCandidate(pairId: pairId, pairSecret: offer.secret, candidate: candidate) {
        case .success(let c):
            offer.verified = c
            offers[pairId] = offer
            await emit(.pairingCandidate(pairId: pairId, candidate: c))
            return c
        case .failure(let e):
            offers[pairId] = nil
            log.error("pairing candidate rejected: \(e.rawValue, privacy: .public)")
            try? await requireHub().pairReject(pairId: pairId)
            await emit(.pairingRejected(pairId: pairId, reason: e))
            return nil
        }
    }

    /// The user said yes: post the welcome box with every group key we hold (SPEC §8 step 4).
    public func approvePairing(pairId: String) async throws {
        pruneOffers()
        guard let offer = offers[pairId], let candidate = offer.verified else { throw SyncError.unknownPairing }
        guard let secrets, let selfId = state.deviceId else { throw SyncError.notConfigured }
        let welcome = Welcome(keys: secrets.groupKeys.map { WelcomeKey(kv: $0.kv, k: B64.encode($0.key)) },
                              inviter: selfId)
        let box = Pairing.sealWelcome(pairId: pairId, candidateId: candidate.deviceId, candidateKxPub: candidate.kxPub,
                                      pairSecret: offer.secret, welcome: welcome, random: random)
        offers[pairId] = nil  // wipe the pair secret on use
        try await requireHub().pairWelcome(pairId: pairId, box: box)
    }

    /// The user said no.
    public func rejectPairing(pairId: String) async throws {
        offers[pairId] = nil
        try await requireHub().pairReject(pairId: pairId)
    }

    /// Forgets an invite locally (the Hub expires it after 5 minutes).
    public func cancelPairing(pairId: String) { offers[pairId] = nil }

    private func expireOffers() { pruneOffers() }

    private func pruneOffers() {
        let now = clock()
        offers = offers.filter { $0.value.expiresAt > now }
    }

    // MARK: - Directory and trust

    /// `GET /v1/devices`, apply newer keyring versions, open every record (SPEC §5.3) and cache
    /// the trusted set. Concurrent calls share one refresh.
    public func refreshDirectory() async throws {
        if let running = refreshTask { return try await running.value }
        let task = Task {
            defer { self.refreshTask = nil }
            try await self.performRefresh()
        }
        refreshTask = task
        try await task.value
    }

    /// A refresh that starts after this call. One already running may have read the Hub's answers
    /// before the change the caller needs to see.
    private func refreshDirectoryAnew() async throws {
        if let running = refreshTask { _ = try? await running.value }
        try await refreshDirectory()
    }

    private func performRefresh() async throws {
        let hub = try requireHub()
        let listing: [DeviceListing]
        do { listing = try await hub.devices() } catch {
            await noteAuthFailure(error)
            throw error
        }
        let applied = try await applyKeyring()
        if !applied.isEmpty { publishRetry = RepairRetry() }
        // SPEC §5.5 step 4: republish our record under K'. Also repeats a publish that failed.
        await republishIfStale()
        await learnCurrentKeyringMembers(listing: listing)
        await rebuildDirectory(listing: listing, applied: applied)
        inboxPause?.cancel()
    }

    /// SPEC §5.3 transitional trust for a device that got the newest key through a welcome
    /// rather than the keyring: it calls `GET /v1/keyring?have=<newest kv − 1>` so it also holds
    /// the newest version's box list, and verifies that version's signature with the `sign_pub`
    /// of a trusted member. Records still sealed under kv − 1 by devices boxed in it then count.
    private func learnCurrentKeyringMembers(listing: [DeviceListing]) async {
        guard let s = secrets, let current = s.current, current.kv > 1, state.rekeyMembers[current.kv] == nil,
              let selfId = state.deviceId
        else { return }
        let versions: [JSON]
        do { versions = try await requireHub().keyring(have: current.kv - 1) } catch {
            log.info("keyring fetch for transitional trust failed")
            return
        }
        guard let json = versions.first(where: { $0["kv"]?.safeInt == current.kv }),
              let version = KeyringVersion(json: json)
        else { return }
        // Members under the current key: records that open with it (plus this device).
        var trusted: [String: Data] = [selfId: s.identity.signPub]
        for l in listing where l.id != selfId {
            guard let recordJSON = l.record,
                  case .success(let record) = RecordCodec.open(recordJSON, groupKey: current.key, kv: current.kv),
                  record.signPub == l.signPub, let pub = record.signPubBytes
            else { continue }
            trusted[l.id] = pub
        }
        guard let signer = Receiver.trustedSenderKey(trusted, version.by),
              Rekey.verifySignature(version, bySignPub: signer)
        else {
            log.error("keyring version for transitional trust rejected")
            return
        }
        state.rekeyMembers[current.kv] = DeviceID.sorted(version.boxes.keys)
        state.rekeyBy[current.kv] = version.by
        persist()
    }

    /// `GET /v1/keyring?have=kv` and install every newer version we can verify (SPEC §5.5). The
    /// caller republishes our record.
    private func applyKeyring() async throws -> [Rekey.Opened] {
        guard let have = secrets?.current?.kv else { throw SyncError.notConfigured }
        let versions = try await requireHub().keyring(have: have)
        guard var s = secrets, let selfId = state.deviceId else { throw SyncError.notConfigured }
        let sorted = versions.sorted { ($0["kv"]?.safeInt ?? 0) < ($1["kv"]?.safeInt ?? 0) }
        // The writer of version current + 1 must be a member under the current key: a trusted
        // directory member, or a device boxed in the current version. The cached sign_pubs cover
        // writers that have since been revoked (SPEC §5.5 step 1).
        var signers = trustedSignPubs(includingSelf: true)
            .merging(knownSignPubs(state.rekeyMembers[have] ?? [])) { current, _ in current }
            .merging(formerMembers(trustedUnder: have)) { current, _ in current }
        var applied: [Rekey.Opened] = []
        for v in sorted {
            guard let kv = v["kv"]?.safeInt, let current = s.current?.kv, kv == current + 1 else { continue }
            switch Rekey.open(v, selfId: selfId, kxSk: s.kxSk, directory: signers) {
            case .success(let opened):
                s.install(kv: opened.kv, key: opened.groupKey, now: clock())
                state.rekeyMembers[opened.kv] = DeviceID.sorted(opened.members)
                state.rekeyBy[opened.kv] = opened.by
                // The signer of the next version must be a member under this one.
                signers = knownSignPubs(opened.members)
                applied.append(opened)
            case .failure(let e):
                log.error("keyring version rejected: \(e.rawValue, privacy: .public)")
            }
            if applied.last?.kv != kv { break }
        }
        guard !applied.isEmpty else { return [] }
        s.pruneKeys(now: clock())
        do { try vault.save(s) } catch { throw SyncError.store("\(error)") }
        secrets = s
        persistImmediately()
        for o in applied { await emit(.keyRotated(kv: o.kv)) }
        return applied
    }

    private func rebuildDirectory(listing: [DeviceListing], applied: [Rekey.Opened]) async {
        guard let s = secrets, let current = s.current, let selfId = state.deviceId else { return }
        let now = clock()
        let previous = s.groupKeys.first { $0.kv == current.kv - 1 }
        let carriedOver = Set(state.rekeyMembers[current.kv] ?? [])
        var newDirectory: [String: DirectoryEntry] = [:]

        for l in listing where l.id != selfId {
            guard let recordJSON = l.record, let sealed = SealedRecord(json: recordJSON) else { continue }
            let result: Result<DeviceRecord, RecordOpenError>
            if sealed.kv == current.kv {
                result = RecordCodec.open(recordJSON, groupKey: current.key, kv: current.kv,
                                          lastUpdated: state.lastUpdated[l.id])
            } else if sealed.kv == current.kv - 1, let previous, carriedOver.contains(l.id) {
                // Transitional trust: the rekey signed by a member boxed K' for this device,
                // which has not republished yet. Its record under the previous key still counts.
                result = RecordCodec.open(recordJSON, groupKey: previous.key, kv: previous.kv,
                                          lastUpdated: state.lastUpdated[l.id])
            } else {
                continue
            }
            switch result {
            case .success(let record):
                guard record.signPub == l.signPub, record.kxPub == l.kxPub else { continue }
                state.lastUpdated[l.id] = max(state.lastUpdated[l.id] ?? 0, record.updated)
                // Trusted now means a member under the current key (transitional records belong to
                // devices boxed in the current version).
                state.signPubCache[l.id] = CachedSigner(signPub: record.signPub, kv: current.kv)
                newDirectory[l.id] = DirectoryEntry(record: record, kv: sealed.kv, createdAt: l.createdAt,
                                                    lastSeen: l.lastSeen)
            case .failure(.rollback):
                if var existing = state.directory[l.id] {
                    existing.lastSeen = l.lastSeen
                    newDirectory[l.id] = existing
                }
            case .failure(let e):
                log.info("record ignored: \(e.rawValue, privacy: .public)")
            }
        }

        // Removal notices (SPEC §5.4).
        let listed = Set(listing.map(\.id))
        for (id, entry) in state.directory where !listed.contains(id) && state.pendingRemovals[id] == nil {
            state.pendingRemovals[id] = PendingRemoval(name: entry.record.name, since: now)
        }
        for id in state.pendingRemovals.keys where listed.contains(id) { state.pendingRemovals[id] = nil }
        var notices: [SyncEvent] = []
        for o in applied {
            let by = o.by == selfId ? state.deviceName : (newDirectory[o.by] ?? state.directory[o.by])?.record.name
            for (id, p) in state.pendingRemovals where !o.members.contains(id) {
                notices.append(.deviceRemoved(name: p.name, by: by ?? DeviceID.fingerprint(o.by)))
                state.pendingRemovals[id] = nil
            }
        }
        // A device that left on its own rekeyed without itself before deleting itself (SPEC §5.4),
        // so the version that dropped it may already be installed when it leaves the listing.
        if let writer = state.rekeyBy[current.kv], let members = state.rekeyMembers[current.kv],
           !members.contains(writer), let p = state.pendingRemovals[writer] {
            notices.append(.deviceRemoved(name: p.name, by: p.name))
            state.pendingRemovals[writer] = nil
        }
        for (id, p) in state.pendingRemovals where now - p.since > config.removalGraceMs {
            notices.append(.deviceRemoved(name: p.name, by: nil))
            state.pendingRemovals[id] = nil
        }

        let changed = newDirectory != state.directory
        state.directory = newDirectory
        state.listedIds = DeviceID.sorted(listed)
        persist()
        for n in notices { await emit(n) }
        if changed { await emit(.directoryChanged) }
    }

    private func trustedSignPubs(includingSelf: Bool = false) -> [String: Data] {
        var out: [String: Data] = [:]
        for (id, e) in state.directory { out[id] = e.record.signPubBytes }
        if includingSelf, let s = secrets { out[s.identity.deviceId] = s.identity.signPub }
        return out
    }

    /// sign_pubs of `ids` from this device, the directory, or the cache of former members.
    private func knownSignPubs(_ ids: some Sequence<String>) -> [String: Data] {
        var out: [String: Data] = [:]
        for id in ids {
            if id == secrets?.identity.deviceId {
                out[id] = secrets?.identity.signPub
            } else if let pub = state.directory[id]?.record.signPubBytes {
                out[id] = pub
            } else if let cached = state.signPubCache[id] {
                out[id] = B64.decode(cached.signPub, length: 32)
            }
        }
        return out
    }

    /// Cached devices whose record was trusted under key version `kv` or later: they were
    /// members under that key even if they have been revoked since.
    private func formerMembers(trustedUnder kv: Int) -> [String: Data] {
        var out: [String: Data] = [:]
        for (id, c) in state.signPubCache where c.kv >= kv { out[id] = B64.decode(c.signPub, length: 32) }
        return out
    }

    // MARK: - Own record

    /// A device that wrote its `receive` rules before V2 has none for the V2 types, so no phone
    /// would send it `media.state@1`. Adds those defaults once; later removals stay removed.
    private func mergeV2ReceiveDefaults() {
        guard !state.receiveV2Merged else { return }
        if var rules = state.receive {
            for (type, rule) in Routing.defaultReceive(config.kind) where Routing.v2Types.contains(type) && rules[type] == nil {
                rules[type] = rule
            }
            state.receive = rules
        }
        state.receiveV2Merged = true
        persist()
    }

    /// Republishes our record when the Hub's copy differs from it: a publish failed after a rename,
    /// a receive rule or a new key, or an upgrade changed the `caps`. A failure is repeated with
    /// the next refresh or outbox flush, unless the Hub refused the record.
    private func republishIfStale(ignoringBackoff: Bool = true) async {
        guard isConfigured, let kv = currentKv, state.publishedRecord != recordContent(kv: kv),
              publishRetry.isDue(now: clock(), ignoringBackoff: ignoringBackoff)
        else { return }
        do { try await publishRecord() } catch {
            log.error("record not published")
            publishRetry.failed(isTransient: Self.isTransient(error), now: clock(), delay: retryDelay)
        }
    }

    private func recordContent(kv: Int) -> PublishedRecord {
        PublishedRecord(kv: kv, name: state.deviceName, receive: receiveRules, caps: config.caps)
    }

    private func ownRecord(updated: Int) throws -> DeviceRecord {
        guard let s = secrets else { throw SyncError.notConfigured }
        return DeviceRecord(identity: s.identity, name: state.deviceName, kind: config.kind, platform: config.platform,
                            appVersion: config.appVersion, caps: config.caps,
                            receive: state.receive ?? Routing.defaultReceive(config.kind), updated: updated)
    }

    /// Seals and publishes our record under the current key.
    public func publishRecord() async throws {
        guard let s = secrets, let key = s.current else { throw SyncError.notConfigured }
        let updated = max(clock(), state.recordUpdated + 1)
        let record = try ownRecord(updated: updated)
        let content = recordContent(kv: key.kv)
        let sealed = RecordCodec.seal(record, groupKey: key.key, kv: key.kv, signSk: s.signSk, random: random)
        try await requireHub().putRecord(sealed)
        state.recordUpdated = max(state.recordUpdated, updated)
        state.publishedRecord = content
        publishRetry = RepairRetry()
        persist()
    }

    /// Renames this device (the only device a user can rename).
    public func rename(_ name: String) async throws {
        state.deviceName = name
        persistImmediately()
        try await publishRecord()
    }

    /// Sets who may send us `type` (`nil` removes the type: "do not send me this").
    public func setReceiveRule(_ rule: ReceiveRule?, for type: MessageType) async throws {
        var receive = state.receive ?? Routing.defaultReceive(config.kind)
        receive[type.rawValue] = rule
        state.receive = receive
        persistImmediately()
        try await publishRecord()
    }

    public var receiveRules: [String: ReceiveRule] { state.receive ?? Routing.defaultReceive(config.kind) }

    // MARK: - Sending

    /// Builds the payload, routes it (SPEC §5.2), seals it, stores it in the outbox and posts it.
    ///
    /// - Parameters:
    ///   - replyTo: msg_id of a received message; the reply goes only to its sender.
    ///   - only: restrict recipients to these ids (for example the clipboard "Send to" setting).
    public func send<B: MessageBody>(_ body: B, replyTo: String? = nil, only: Set<String>? = nil) async throws
        -> SendOutcome
    {
        try await sendReturningMsgId(body, replyTo: replyTo, only: only).outcome
    }

    /// `send`, also returning the msg_id the message was sealed under (nil when nothing was
    /// sealed: an echo, or no recipients). A sender that waits for a reply matches the reply's
    /// `reply_to` against it (`notification.action@1` -> `notification.action_result@1`).
    public func sendReturningMsgId<B: MessageBody>(_ body: B, replyTo: String? = nil, only: Set<String>? = nil)
        async throws -> (msgId: String?, outcome: SendOutcome)
    {
        guard let s = secrets, let key = s.current, let selfId = state.deviceId else { throw SyncError.notConfigured }
        let now = clock()
        if let clip = body as? ClipboardSet, echo.shouldSuppress(clip.text, now: now) { return (nil, .suppressedEcho) }

        var to: [String]
        if let replyTo {
            guard let original = state.received[replyTo]?.peers.first, state.directory[original] != nil else {
                return (nil, .noRecipients)
            }
            to = Routing.recipients(type: B.type.rawValue, sender: selfId, directory: [], replyToSender: original)
        } else {
            to = Routing.recipients(type: B.type.rawValue, sender: selfId,
                                    directory: state.directory.values.map(\.record))
            if let only { to = to.filter(only.contains) }
        }
        guard !to.isEmpty else { return (nil, .noRecipients) }

        let plaintext: Data
        do { plaintext = try Payload(type: B.type.rawValue, ts: now, replyTo: replyTo, body: body).encode() } catch {
            throw SyncError.payloadTooLarge
        }
        let msgId = generator.next()
        state.lastMsgId = msgId
        let collapse = body.collapseRealKey.map { Collapse.value(groupKey: key.key, from: selfId, realKey: $0) }
        let envelope = EnvelopeCodec.seal(msgId: msgId, from: selfId, to: to, collapse: collapse,
                                          ttlS: B.type.defaultTtlS, plaintext: plaintext, groupKey: key.key,
                                          kv: key.kv, signSk: s.signSk, random: random)
        state.outbox.append(OutboxItem(envelope: envelope, createdAt: now, nextAttemptAt: now,
                                       notificationKey: (body as? NotificationPosted)?.key,
                                       messageType: B.type.rawValue, mediaSession: (body as? MediaState)?.session))
        // The queued message and the msg_id counter are durable before the post.
        persistImmediately()
        return (msgId, await deliver(msgId: msgId))
    }

    /// Retries queued messages that are due, and a rekey or record publish that failed. Call on reconnect, on a timer, and after wake.
    @discardableResult
    public func flushOutbox() async -> [SendOutcome] {
        await flushOutbox(ignoringBackoff: false)
    }

    /// `ignoringBackoff`: the connection just came back, so the waits earned offline don't apply.
    /// Passes never overlap, so messages go out in order.
    @discardableResult
    private func flushOutbox(ignoringBackoff: Bool) async -> [SendOutcome] {
        guard !flushing else {
            flushAgain = flushAgain || ignoringBackoff
            return []
        }
        flushing = true
        var ignoringBackoff = ignoringBackoff
        var outcomes = await postQueued(ignoringBackoff: ignoringBackoff)
        while flushAgain {
            flushAgain = false
            ignoringBackoff = true
            outcomes += await postQueued(ignoringBackoff: true)
        }
        flushing = false
        await retryPendingRekey(ignoringBackoff: ignoringBackoff)
        await republishIfStale(ignoringBackoff: ignoringBackoff)
        return outcomes
    }

    private func postQueued(ignoringBackoff: Bool) async -> [SendOutcome] {
        let now = clock()
        prune(now: now)
        let due = state.outbox.filter { ignoringBackoff || $0.nextAttemptAt <= now }.sorted { $0.createdAt < $1.createdAt }
        var outcomes: [SendOutcome] = []
        for item in due {
            if delivering.contains(item.envelope.msgId) { break }  // being sent: don't overtake it
            let outcome = await deliver(msgId: item.envelope.msgId)
            outcomes.append(outcome)
            if outcome == .queued { break }  // still offline: keep the order, try later
        }
        return outcomes
    }

    private func deliver(msgId: String) async -> SendOutcome {
        guard delivering.insert(msgId).inserted else { return .queued }
        defer { delivering.remove(msgId) }
        for _ in 0..<4 {
            guard let item = state.outbox.first(where: { $0.envelope.msgId == msgId }) else {
                return .dropped(code: "gone")
            }
            let hub: any HubAPI
            do { hub = try requireHub() } catch { return .queued }
            do {
                let result = try await hub.postMessage(item.envelope)
                removeFromOutbox(msgId)
                let ref = MessageRef(peers: item.envelope.to, expiresAt: item.expiresAt + Carom.Limits.clockSkewMs,
                                     key: item.notificationKey, type: item.messageType, session: item.mediaSession)
                state.sent[msgId] = ref
                receiveLookups?.noteSent(msgId, ref)
                persist()
                if result.superseded { return .superseded }
                return .sent(seq: result.seq ?? 0, duplicate: result.duplicate)
            } catch {
                if let api = error.apiError, api.status == 409, !api.inactive.isEmpty {
                    // Refetch the directory, drop those ids, re-seal under the same msg_id.
                    try? await refreshDirectory()
                    if !reseal(msgId: msgId, dropping: Set(api.inactive)) { return .noRecipients }
                    continue
                }
                if let api = error.apiError, api.status == 429, !api.full.isEmpty {
                    if !reseal(msgId: msgId, dropping: Set(api.full)) { return .noRecipients }
                    continue
                }
                if error.isRetryable {
                    reschedule(msgId)
                    return .queued
                }
                let code = error.code?.rawValue ?? "invalid_response"
                log.error("message dropped by the Hub: \(code, privacy: .public)")
                removeFromOutbox(msgId)
                persist()
                await noteAuthFailure(error)
                await emit(.sendDropped(code: code))
                return .dropped(code: code)
            }
        }
        removeFromOutbox(msgId)
        persist()
        return .dropped(code: "too_many_retries")
    }

    private func removeFromOutbox(_ msgId: String) {
        state.outbox.removeAll { $0.envelope.msgId == msgId }
    }

    private func reschedule(_ msgId: String) {
        guard let i = state.outbox.firstIndex(where: { $0.envelope.msgId == msgId }) else { return }
        state.outbox[i].attempts += 1
        state.outbox[i].nextAttemptAt = clock() + retryDelay(attempts: state.outbox[i].attempts)
        persist()
    }

    private func retryDelay(attempts: Int) -> Int {
        let delay = min(config.retryMaxMs, config.retryBaseMs << min(attempts - 1, 16))
        return Int(Double(delay) * (0.5 + 0.5 * Double.random(in: 0...1)))
    }

    /// Re-seals our own queued envelope without `dropping`, under the same msg_id, kv and
    /// collapse value. The plaintext comes from decrypting our own envelope, so the outbox never
    /// stores plaintext. Returns false (and drops the message) when nobody is left.
    private func reseal(msgId: String, dropping: Set<String>) -> Bool {
        guard let i = state.outbox.firstIndex(where: { $0.envelope.msgId == msgId }), let s = secrets else {
            return false
        }
        let env = state.outbox[i].envelope
        let to = env.to.filter { !dropping.contains($0) }
        guard !to.isEmpty, let key = s.keysByVersion[env.kv],
              case .success(let opened) = EnvelopeCodec.open(env, signPub: s.identity.signPub, keys: [env.kv: key])
        else {
            removeFromOutbox(msgId)
            persist()
            return false
        }
        state.outbox[i].envelope = EnvelopeCodec.seal(
            msgId: env.msgId, from: env.from, to: to, collapse: env.collapse, ttlS: env.ttlS,
            plaintext: opened.plaintext, groupKey: key, kv: env.kv, signSk: s.signSk, random: random)
        persist()
        return true
    }

    // MARK: - Receiving

    /// `GET /v1/messages` until empty, handling and acknowledging each page (SPEC §9: the pull
    /// that runs when the app is awake, and the fallback for the WebSocket). Returns the number of messages handled.
    @discardableResult
    public func fetchMessages() async throws -> Int {
        let hub = try requireHub()
        var total = 0
        while true {
            let page: MessagePage
            do { page = try await hub.fetchMessages(limit: config.fetchLimit) } catch {
                await noteAuthFailure(error)
                throw error
            }
            guard let last = page.messages.map(\.seq).max() else { break }
            let (handled, failure) = await process(page.messages)
            // The seen ids and the rest of the page's effects are durable before the Hub forgets it.
            guard persistNow() else { throw SyncError.store("state save failed") }
            if handled > 0 { try await hub.ack(upTo: failure == nil ? last : page.messages[handled - 1].seq) }
            total += handled
            if let failure { throw failure }
            if !page.more { break }
        }
        return total
    }

    /// Runs the SPEC §3.3 checks on each message, dispatches the good ones, and drops the rest.
    /// The caller acknowledges the first `handled` messages. The rest could not be judged because
    /// the directory refresh they need failed with `failure`; they must stay unacknowledged.
    private func process(_ messages: [InboundMessage]) async -> (handled: Int, failure: (any Error)?) {
        guard let current = secrets?.current?.kv else { return (messages.count, nil) }
        // A newer kv than ours means a rekey we have not seen; an unknown sender may be a device
        // that just paired. Refresh once before judging the batch.
        let needsRefresh = messages.contains { m in
            (m.envelope["kv"]?.safeInt ?? 0) > current
                || (m.envelope["from"]?.stringValue).map { state.directory[$0] == nil } ?? false
        }
        var failure: (any Error)?
        if needsRefresh {
            do { try await refreshDirectoryAnew() } catch where Self.isTransient(error) { failure = error } catch {}
        }
        for (i, m) in messages.enumerated() {
            guard await receive(m.envelope, isDirectoryFresh: failure == nil) else { return (i, failure) }
        }
        return (messages.count, nil)
    }

    /// A refresh that failed this way can succeed later: the Hub was unreachable or busy, or the
    /// Keychain refused the new key.
    private static func isTransient(_ error: any Error) -> Bool {
        if let error = error as? HubError { return error.isRetryable }
        if case SyncError.store = error { return true }
        return false
    }

    /// Returns false when the message was not handled: it would be dropped, but only because the
    /// directory or keyring is out of date.
    private func receive(_ envelope: JSON, isDirectoryFresh: Bool) async -> Bool {
        guard let s = secrets, let selfId = state.deviceId else { return true }
        let now = clock()
        // Taken out of the property so the insert below does not copy the set.
        var lookups = receiveLookups ?? ReceiveLookups(state)
        receiveLookups = nil
        let outcome = Receiver.receive(envelope, context: ReceiveContext(
            selfId: selfId, directory: trustedSignPubs(), keys: s.keysByVersion, now: now, seen: lookups.seen,
            knownTypes: Set(config.caps), lastClipboardTs: state.lastClipboardTs,
            originalRecipients: lookups.recipients, originalKeys: lookups.keys, originalTypes: lookups.types,
            originalSessions: lookups.sessions))
        if case .success(let r) = outcome { lookups.seen.insert(r.envelope.msgId) }
        receiveLookups = lookups
        switch outcome {
        case .success(let r):
            state.seen[r.envelope.msgId] = now + Carom.Limits.seenRetentionMs
            state.received[r.envelope.msgId] = MessageRef(
                peers: [r.envelope.from], expiresAt: now + r.envelope.ttlS * 1000 + Carom.Limits.clockSkewMs)
            if case .clipboardSet(let clip) = r.message {
                state.lastClipboardTs = r.payload.ts
                echo.noteReceived(clip.text, now: now)
            }
            // The seen mark is written with the next debounced save or the ack, whichever comes
            // first, so a crash in between can show a message twice: delivery is at least once.
            persist()
            guard let sender = state.directory[r.envelope.from]?.record else { return true }
            await handler?.handle(IncomingMessage(received: r, sender: sender))
        case .failure(let e):
            if !isDirectoryFresh {
                let isNewerKv = (envelope["kv"]?.safeInt ?? 0) > (s.current?.kv ?? 0)
                if e == .untrustedSender || (e == .unknownKv && isNewerKv) { return false }
            }
            log.info("message dropped: \(e.rawValue, privacy: .public)")
            await emit(.messageDropped(e))
        }
        return true
    }

    /// Queues a socket message. Messages that arrive close together share one state write and ack.
    private func enqueue(_ message: InboundMessage) {
        inbox.append(message)
        guard inboxTask == nil else { return }
        inboxTask = Task { await self.drainInbox() }
    }

    private func drainInbox() async {
        var failures = 0
        while !inbox.isEmpty {
            if await handleInboxBatch() {
                failures = 0
                continue
            }
            let delay = min(config.retryMaxMs, config.retryBaseMs << min(failures, 16))
            failures += 1
            let pause = Task { _ = try? await Task.sleep(for: .milliseconds(delay)) }
            inboxPause = pause
            await pause.value
            inboxPause = nil
            if socket == nil { inbox = [] }
        }
        inboxTask = nil
    }

    /// Handles what is in the inbox and what arrives within `ackDelay`, up to a page, then
    /// acknowledges it. Returns false when a message had to be held back.
    private func handleInboxBatch() async -> Bool {
        var count = 0
        var upTo = 0
        var heldBack = false
        while !inbox.isEmpty, !heldBack, count < config.fetchLimit {
            let batch = Array(inbox.prefix(config.fetchLimit - count))
            inbox.removeFirst(batch.count)
            let handled = await process(batch).handled
            if handled > 0 { upTo = max(upTo, batch[handled - 1].seq) }
            count += handled
            if handled < batch.count {
                inbox.insert(contentsOf: batch[handled...], at: 0)
                heldBack = true
            } else if inbox.isEmpty {
                try? await Task.sleep(for: config.ackDelay)
            }
        }
        if count > 0 { await acknowledge(upTo: upTo) }
        return !heldBack
    }

    private func acknowledge(upTo seq: Int) async {
        // Flush before the ack: the Hub deletes what we ack, and only the saved seen ids
        // stop a redelivery from being handled twice. A failed write leaves it unacked.
        guard persistNow() else { return }
        if let socket, await socket.sendAck(upTo: seq) { return }
        try? await requireHub().ack(upTo: seq)
    }

    private func clearInbox() {
        inbox = []
        inboxPause?.cancel()
    }

    // MARK: - Blobs

    /// Downloads, verifies and decrypts one image blob (SPEC §3.2). Nil on any failure: no token,
    /// the Hub does not have it (404, expired), a network error, a wrong id, tag or hash. The
    /// caller renders without the image. Nothing about the image is logged.
    public func fetchBlob(_ ref: BlobRef) async -> Data? {
        guard let hub = try? requireHub() else { return nil }
        let ct: Data?
        do throws(HubError) {
            ct = try await hub.getBlob(id: ref.id)
        } catch {
            await noteAuthFailure(error)
            return nil
        }
        guard let ct else { return nil }
        return Blobs.open(ref, ct: ct)
    }

    // MARK: - Realtime (WebSocket)

    /// Creates the Hub WebSocket, starts it, and feeds its events into the engine. The app
    /// forwards sleep/wake and network changes to the returned socket.
    public func startRealtime(connector: any WebSocketConnector = URLSessionWebSocketConnector(),
                              configuration: HubSocket.Configuration = HubSocket.Configuration()) async -> HubSocket? {
        guard let token = secrets?.token, let hubURL = state.hubURL, let url = URL(string: hubURL) else { return nil }
        await stopRealtime()
        let realtime = self.realtime
        let observed = LivenessConnector(inner: connector, report: { [weak self] event in
            // `HubSocket.Event.connected` comes before the handshake; this is when the Hub answered.
            guard realtime.report(event) else { return }
            Task { await self?.flushOutbox(ignoringBackoff: true) }
        })
        let ws = HubSocket(url: HubClient(baseURL: url).webSocketURL, token: token, connector: observed,
                           configuration: configuration)
        socket = ws
        realtime.started()
        socketTask = Task { [weak self] in
            for await event in ws.events {
                if case .frame(.msg(let seq, let envelope)) = event {
                    await self?.enqueue(InboundMessage(seq: seq, envelope: envelope))
                } else {
                    await self?.handle(event)
                }
            }
        }
        await ws.start()
        return ws
    }

    public func stopRealtime() async {
        persistNow()
        clearInbox()
        realtime.stopped()
        socketTask?.cancel()
        socketTask = nil
        if let socket { await socket.stop() }
        socket = nil
    }

    /// Handles one socket event. `startRealtime` calls this, except for messages, which it
    /// batches; it is public for apps that run the socket themselves.
    public func handle(_ event: HubSocket.Event) async {
        switch event {
        case .connected:
            clearInbox()  // the Hub sends everything unacknowledged again
            allowRepairs()
            try? await refreshDirectory()
            await flushOutbox(ignoringBackoff: true)
        case .frame(.msg(let seq, let envelope)):
            if await process([InboundMessage(seq: seq, envelope: envelope)]).handled == 1 {
                await acknowledge(upTo: seq)
            }
        case .frame(.dir):
            allowRepairs()
            try? await refreshDirectory()
        case .frame(.pair(let pairId, let candidate)):
            await candidateArrived(pairId: pairId, candidate: candidate)
        case .frame(.revoked), .revoked:
            await handleRevoked()
        case .frame(.pong), .frame(.unknown), .disconnected:
            break
        }
    }

    // MARK: - Revocation

    /// Revokes any device (SPEC §5.4), then rekeys so it cannot read future messages (§5.5) and
    /// republishes our record. Revoking this device wipes it. When this throws part way, calling
    /// it again finishes the job; a missing rekey is also retried by `flushOutbox` and on reconnect.
    public func revoke(deviceId id: String) async throws {
        guard let selfId = state.deviceId else { throw SyncError.notConfigured }
        if id == selfId || id == "self" {
            // SPEC §5.4: a device leaving on its own first rekeys without itself, so it cannot
            // read what the others send next, and only then deletes itself.
            do {
                try await rekey(excluding: [selfId])
                try await requireHub().revoke(deviceId: "self")
            } catch let error as HubError where error.status == 401 {
                // Already deleted: the answer to an earlier try was lost. Any 401 wipes: the Hub no
                // longer knows this device, so there is nothing left to leave.
            }
            await handleRevoked()
            return
        }
        let hub = try requireHub()
        rekeysRunning += 1
        revokesStarted += 1
        rekeyRetry = RepairRetry()
        defer { rekeysRunning -= 1 }
        // Noted before the call, since its answer may be lost after the Hub deleted the device.
        state.pendingRekey.insert(id)
        persistImmediately()
        do { try await hub.revoke(deviceId: id) } catch {
            // 404: already gone, by an earlier try or another device. The rekey is still due.
            if error.status != 404 {
                if error.apiError != nil, !error.isRetryable {
                    state.pendingRekey.remove(id)
                    persist()
                }
                throw error
            }
        }
        let name = state.directory[id]?.record.name ?? state.pendingRemovals[id]?.name ?? DeviceID.fingerprint(id)
        state.directory[id] = nil
        state.pendingRekey.insert(id)
        persistImmediately()
        do { try await rekey(excluding: [id]) } catch {
            await emit(.directoryChanged)
            throw error
        }
        state.pendingRemovals[id] = nil
        persist()
        await emit(.deviceRemoved(name: name, by: state.deviceName))
        try? await refreshDirectory()
    }

    /// Finishes a `revoke` whose rekey failed. A device the Hub still lists was not removed after
    /// all (the user saw the error), so it keeps its key.
    private func retryPendingRekey(ignoringBackoff: Bool) async {
        guard !state.pendingRekey.isEmpty, rekeysRunning == 0,
              rekeyRetry.isDue(now: clock(), ignoringBackoff: ignoringBackoff)
        else { return }
        rekeysRunning += 1
        defer { rekeysRunning -= 1 }
        let revokesBefore = revokesStarted
        do {
            try await refreshDirectoryAnew()
            // The listing may be older than a revoke that started meanwhile: judge again next time.
            guard revokesStarted == revokesBefore else { return }
            let removed = state.pendingRekey.subtracting(state.listedIds)
            state.pendingRekey = removed
            persist()
            guard !removed.isEmpty else { return }
            try await rekey(excluding: removed)
            rekeyRetry = RepairRetry()
            for id in removed {
                guard let p = state.pendingRemovals.removeValue(forKey: id) else { continue }
                persist()
                await emit(.deviceRemoved(name: p.name, by: state.deviceName))
            }
        } catch {
            log.error("rekey after a removal failed")
            rekeyRetry.failed(isTransient: Self.isTransient(error), now: clock(), delay: retryDelay)
        }
    }

    private func allowRepairs() {
        rekeyRetry = RepairRetry()
        publishRetry = RepairRetry()
    }

    /// Generates K' (kv + 1), boxes it for every remaining member and `PUT /v1/keyring`. On 409
    /// (a concurrent rekey) it installs the newer version and tries again. Each try refreshes the
    /// directory first, so a device paired moments ago gets the key too.
    public func rekey(excluding: Set<String> = []) async throws {
        for _ in 0..<3 {
            try await refreshDirectoryAnew()
            let hub = try requireHub()
            guard let s = secrets, let current = s.current, let selfId = state.deviceId else {
                throw SyncError.notConfigured
            }
            let leaving = excluding.contains(selfId)
            var members = leaving ? [] : [RekeyMember(id: selfId, kxPub: s.identity.kxPub)]
            for (id, e) in state.directory where !excluding.contains(id) {
                guard let kx = e.record.kxPubBytes else { continue }
                members.append(RekeyMember(id: id, kxPub: kx))
            }
            // The last device leaving: nobody is left to protect.
            if members.isEmpty { return }
            let newKv = current.kv + 1
            let newKey = random(Carom.keyLength)
            let version = Rekey.build(by: s.identity, kv: newKv, groupKey: newKey, members: members, leaving: leaving,
                                      random: random)
            do {
                try await hub.putKeyring(version)
            } catch {
                if error.status == 409 {
                    if leaving, try await hasLeftKeyring(since: current.kv) { return }
                    continue
                }
                throw error
            }
            // A leaving device does not keep K'; it deletes itself next.
            if leaving { return }
            guard var updated = secrets else { throw SyncError.notConfigured }
            updated.install(kv: newKv, key: newKey, now: clock())
            do { try vault.save(updated) } catch { throw SyncError.store("\(error)") }
            secrets = updated
            state.rekeyMembers[newKv] = DeviceID.sorted(members.map(\.id))
            state.rekeyBy[newKv] = selfId
            state.pendingRekey.formIntersection(members.map(\.id))
            persistImmediately()
            publishRetry = RepairRetry()
            await republishIfStale()
            await emit(.keyRotated(kv: newKv))
            return
        }
        throw SyncError.rekeyFailed
    }

    /// Whether a newer keyring version already leaves this device out: our own, from an earlier
    /// try to leave, or a peer's. We cannot rekey on top of a key we do not hold, and need not to.
    private func hasLeftKeyring(since kv: Int) async throws -> Bool {
        let versions = try await requireHub().keyring(have: kv)
        guard let selfId = secrets?.identity.deviceId else { throw SyncError.notConfigured }
        return versions.compactMap(KeyringVersion.init(json:)).contains { $0.kv > kv && $0.boxes[selfId] == nil }
    }

    /// This device was revoked (a `revoked` frame, close code 4001, or our own revoke): wipe
    /// keys and state and return to onboarding.
    public func handleRevoked() async {
        guard secrets != nil || state.deviceId != nil else { return }
        await wipe()
        await emit(.revoked)
    }

    /// Erases keys and local state (used on revoke and for "reset this Mac").
    /// Returns false when the Keychain items could not be deleted (the state is wiped anyway).
    @discardableResult
    public func wipe() async -> Bool {
        realtime.stopped()
        clearInbox()
        let ws = socket
        socket = nil
        socketTask?.cancel()
        socketTask = nil
        if let ws { await ws.stop() }
        cancelPendingPersist()
        stateDirty = false
        let keysRemoved: Bool
        do {
            try vault.wipe()
            keysRemoved = true
        } catch {
            log.error("keys not removed")
            keysRemoved = false
        }
        try? stateStore.wipe()
        secrets = nil
        replaceState(SyncState())
        offers = [:]
        pendingJoin = nil
        allowRepairs()
        echo = EchoSuppressor()
        return keysRemoved
    }

    // MARK: - Helpers

    private func requireHub() throws -> any HubAPI {
        guard let token = secrets?.token, let hubURL = state.hubURL, let url = URL(string: hubURL) else {
            throw SyncError.notConfigured
        }
        return hubFactory(url, token)
    }

    /// Writes any unsaved state now. Call before quitting and before the Mac sleeps.
    public func flushState() {
        persistNow()
    }

    /// Marks the state changed and writes it after `persistDelay`, coalescing changes in between.
    private func persist() {
        stateDirty = true
        guard config.persistDelay > .zero else {
            persistNow()
            return
        }
        guard persistTask == nil else { return }
        let generation = persistGeneration
        let delay = config.persistDelay
        persistTask = Task { [weak self] in
            try? await Task.sleep(for: delay)
            await self?.persistAfterDelay(generation)
        }
    }

    /// For changes that go with a Keychain write or a post: written before going on.
    private func persistImmediately() {
        stateDirty = true
        persistNow()
    }

    private func persistAfterDelay(_ generation: Int) {
        guard generation == persistGeneration else { return }
        persistNow()
    }

    /// Writes unsaved state at once. Returns false when the write failed (the state stays unsaved).
    @discardableResult
    private func persistNow() -> Bool {
        cancelPendingPersist()
        guard stateDirty else { return true }
        do {
            try stateStore.save(state)
            stateDirty = false
            return true
        } catch {
            log.error("state save failed")
            return false
        }
    }

    private func cancelPendingPersist() {
        persistTask?.cancel()
        persistTask = nil
        persistGeneration += 1
    }

    private func replaceState(_ new: SyncState) {
        state = new
        receiveLookups = nil
    }

    private func prune(now: Int) {
        let counts = (state.seen.count, state.sent.count)
        state.prune(now: now)
        if counts != (state.seen.count, state.sent.count) { receiveLookups = nil }
    }

    private func noteAuthFailure(_ error: HubError) async {
        if error.status == 401 { await emit(.tokenRejected) }
    }

    private func emit(_ event: SyncEvent) async {
        await handler?.handle(event)
    }
}
