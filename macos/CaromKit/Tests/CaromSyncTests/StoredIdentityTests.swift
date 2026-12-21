import CaromHub
import CaromProtocol
import CaromStore
import Foundation
import Testing
import os

@testable import CaromSync

/// A Keychain that can refuse reads (the user clicked Deny, or the keychain is locked).
final class RefusingSecretStore: SecretStore {
    let inner = InMemorySecretStore()
    private let refusing = OSAllocatedUnfairLock(initialState: false)

    func refuse(_ on: Bool) { refusing.withLock { $0 = on } }

    func read(_ key: String) throws(SecretStoreError) -> Data? {
        if refusing.withLock({ $0 }) { throw .keychain(errSecAuthFailed) }
        return inner.read(key)
    }
    func write(_ key: String, _ data: Data) throws(SecretStoreError) { inner.write(key, data) }
    func delete(_ key: String) throws(SecretStoreError) { inner.delete(key) }
    func deleteAll() throws(SecretStoreError) { inner.deleteAll() }
}

/// A state file that fails to decode.
final class CorruptStateStore: StateStore {
    private let corrupt = OSAllocatedUnfairLock(initialState: true)
    let inner = InMemoryStateStore()
    private let wipes = OSAllocatedUnfairLock(initialState: 0)
    var wiped: Bool { wipes.withLock { $0 } > 0 }

    func repair(_ state: SyncState?) {
        corrupt.withLock { $0 = false }
        if let state { inner.save(state) }
    }
    func load() throws -> SyncState? {
        if corrupt.withLock({ $0 }) { throw CocoaError(.coderReadCorrupt) }
        return inner.load()
    }
    func save(_ state: SyncState) throws { inner.save(state) }
    func wipe() throws {
        wipes.withLock { $0 += 1 }
        inner.wipe()
    }
}

@Suite("Stored identity that can't be read")
struct StoredIdentityTests {
    private func engine(_ secrets: any SecretStore, _ state: any StateStore, _ hub: FakeHub) -> SyncEngine {
        SyncEngine(configuration: SyncConfiguration(deviceName: "Mac"), secrets: secrets, state: state,
                   hub: hub.factory)
    }

    @Test("a refused Keychain read is not 'not paired': setup is blocked and nothing is overwritten")
    func keychainRefused() async throws {
        let hub = FakeHub()
        let secrets = RefusingSecretStore()
        let state = InMemoryStateStore()
        let first = engine(secrets, state, hub)
        try await first.setup(hubURL: hubURL, setupToken: hub.setupToken)
        let original = try #require(secrets.inner.read(SecretVault.itemKey))

        secrets.refuse(true)
        let relaunched = engine(secrets, state, hub)
        await #expect(throws: SyncError.storedIdentity(.keysUnreadable)) { try await relaunched.load() }
        #expect(state.load() != nil)
        await #expect(throws: SyncError.storedIdentity(.keysUnreadable)) {
            try await relaunched.setup(hubURL: hubURL, setupToken: hub.setupToken)
        }
        await #expect(throws: SyncError.storedIdentity(.keysUnreadable)) {
            _ = try await relaunched.beginJoin(uri: "carom://pair?hub=https%3A%2F%2Fhub.test&id=x&s=y")
        }
        #expect(secrets.inner.read(SecretVault.itemKey) == original)

        // Retry after the user allows access.
        secrets.refuse(false)
        #expect(try await relaunched.load())
        #expect(await relaunched.deviceId == (await first.deviceId))
    }

    @Test("a corrupt state file keeps the Keychain identity")
    func corruptState() async throws {
        let hub = FakeHub()
        let secrets = InMemorySecretStore()
        let good = InMemoryStateStore()
        let first = engine(secrets, good, hub)
        try await first.setup(hubURL: hubURL, setupToken: hub.setupToken)
        let original = try #require(secrets.read(SecretVault.itemKey))

        let corrupt = CorruptStateStore()
        let relaunched = engine(secrets, corrupt, hub)
        await #expect(throws: SyncError.storedIdentity(.stateUnreadable)) { try await relaunched.load() }
        #expect(!corrupt.wiped)
        await #expect(throws: SyncError.storedIdentity(.stateMissing)) {
            try await relaunched.setup(hubURL: hubURL, setupToken: hub.setupToken)
        }
        #expect(secrets.read(SecretVault.itemKey) == original)

        corrupt.repair(good.load())
        #expect(try await relaunched.load())
    }

    @Test("keys without state are kept until the user resets")
    func keysWithoutState() async throws {
        let hub = FakeHub()
        let secrets = InMemorySecretStore()
        let state = InMemoryStateStore()
        let first = engine(secrets, state, hub)
        try await first.setup(hubURL: hubURL, setupToken: hub.setupToken)
        state.wipe()

        let relaunched = engine(secrets, state, hub)
        await #expect(throws: SyncError.storedIdentity(.stateMissing)) { try await relaunched.load() }
        #expect(secrets.read(SecretVault.itemKey) != nil)

        // The explicit reset clears the way to a new setup.
        await relaunched.wipe()
        #expect(try await relaunched.load() == false)
        #expect(secrets.keys.isEmpty)
    }

    @Test("a corrupt state file with no keys is discarded")
    func corruptStateNoKeys() async throws {
        let corrupt = CorruptStateStore()
        let fresh = engine(InMemorySecretStore(), corrupt, FakeHub())
        #expect(try await fresh.load() == false)
        #expect(corrupt.wiped)
    }
}

@Suite("Setup whose response is lost")
struct PendingSetupTests {
    @Test("a retry, even after a relaunch, repeats the setup with the same key and succeeds")
    func retryAfterLostResponse() async throws {
        let hub = FakeHub()
        await hub.loseSetupResponses(1)
        let mac = await TestDevice.make("Mac", hub: hub)
        await #expect(throws: HubError.self) { try await mac.engine.setup(hubURL: hubURL, setupToken: hub.setupToken) }
        let claimedBy = try #require(await hub.activeIds().first)
        let pending = try #require(try SecretVault(store: mac.secrets).loadPendingSetup(hubURL: hubURL))
        #expect(pending.hubURL == hubURL)
        #expect(pending.identity.deviceId == claimedBy)

        let relaunched = SyncEngine(configuration: SyncConfiguration(deviceName: "Mac"), secrets: mac.secrets,
                                    state: mac.state, hub: hub.factory)
        #expect(try await relaunched.load() == false)
        try await relaunched.setup(hubURL: hubURL, setupToken: hub.setupToken)
        #expect(await relaunched.deviceId == claimedBy)
        #expect(await hub.activeIds() == [claimedBy])
        #expect(try SecretVault(store: mac.secrets).loadPendingSetups().isEmpty)
        guard case .noRecipients = try await relaunched.send(ClipboardSet(text: "x")) else {
            Issue.record("token not usable")
            return
        }
    }

    @Test("a setup of a different Hub keeps the first pending identity until one succeeds")
    func differentHub() async throws {
        let first = FakeHub()
        await first.loseSetupResponses(1)
        let mac = await TestDevice.make("Mac", hub: first)
        await #expect(throws: HubError.self) { try await mac.engine.setup(hubURL: hubURL, setupToken: first.setupToken) }
        let vault = SecretVault(store: mac.secrets)
        let old = try #require(try vault.loadPendingSetup(hubURL: hubURL))

        let second = FakeHub()
        let other = SyncEngine(configuration: SyncConfiguration(deviceName: "Mac"), secrets: mac.secrets,
                               state: mac.state, hub: second.factory)
        await second.loseSetupResponses(1)
        await #expect(throws: HubError.self) {
            try await other.setup(hubURL: "https://other.test", setupToken: second.setupToken)
        }
        let added = try #require(try vault.loadPendingSetup(hubURL: "https://other.test"))
        #expect(added.identity.deviceId != old.identity.deviceId)
        #expect(try vault.loadPendingSetup(hubURL: hubURL) == old)

        // Back to the first Hub: its claimed key is reused and the setup succeeds.
        let back = SyncEngine(configuration: SyncConfiguration(deviceName: "Mac"), secrets: mac.secrets,
                              state: mac.state, hub: first.factory)
        try await back.setup(hubURL: hubURL, setupToken: first.setupToken)
        #expect(await back.deviceId == old.identity.deviceId)
        #expect(try vault.loadPendingSetups().isEmpty)
    }

    @Test("the Hub URL is compared and stored in one spelling")
    func normalisedURL() async throws {
        let hub = FakeHub()
        await hub.loseSetupResponses(1)
        let mac = await TestDevice.make("Mac", hub: hub)
        await #expect(throws: HubError.self) {
            try await mac.engine.setup(hubURL: "HTTPS://Hub.Test/", setupToken: hub.setupToken)
        }
        let claimedBy = try #require(await hub.activeIds().first)
        try await mac.engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        #expect(await mac.engine.deviceId == claimedBy)
        #expect(await mac.engine.hubURL == hubURL)
    }

    @Test("a pending item that doesn't decode is replaced, a refused read stops the setup")
    func unreadablePending() async throws {
        let hub = FakeHub()
        let secrets = RefusingSecretStore()
        secrets.inner.write(SecretVault.pendingSetupKey, Data("garbage".utf8))
        let engine = SyncEngine(configuration: SyncConfiguration(deviceName: "Mac"), secrets: secrets,
                                state: InMemoryStateStore(), hub: hub.factory)
        try await engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        #expect(await engine.isConfigured)

        let refused = RefusingSecretStore()
        let blocked = SyncEngine(configuration: SyncConfiguration(deviceName: "Mac"), secrets: refused,
                                 state: InMemoryStateStore(), hub: FakeHub().factory)
        refused.refuse(true)
        await #expect(throws: SyncError.self) { try await blocked.setup(hubURL: hubURL, setupToken: hub.setupToken) }
        #expect(refused.inner.read(SecretVault.pendingSetupKey) == nil)
    }

    @Test("a failed state write leaves no keys behind and the retry reuses the pending identity")
    func stateWriteFails() async throws {
        let hub = FakeHub()
        let secrets = InMemorySecretStore()
        let state = CountingStateStore()
        state.setFailing(true)
        let engine = SyncEngine(configuration: SyncConfiguration(deviceName: "Mac"), secrets: secrets,
                                state: state, hub: hub.factory)
        await #expect(throws: SyncError.self) { try await engine.setup(hubURL: hubURL, setupToken: hub.setupToken) }
        #expect(secrets.read(SecretVault.itemKey) == nil)
        #expect(!(await engine.isConfigured))
        let claimedBy = try #require(await hub.activeIds().first)

        state.setFailing(false)
        try await engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        #expect(await engine.deviceId == claimedBy)
    }

    @Test("a state written without keys is discarded on launch and the pending identity reused")
    func stateWithoutKeys() async throws {
        let hub = FakeHub()
        let mac = await TestDevice.make("Mac", hub: hub)
        try await mac.engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        let id = try #require(await mac.engine.deviceId)
        // A crash between the state and the key write: state on disk, pending item, no keys.
        let identity = try #require(try SecretVault(store: mac.secrets).load()).identity
        mac.secrets.delete(SecretVault.itemKey)
        try SecretVault(store: mac.secrets).savePendingSetups([PendingSetup(hubURL: hubURL, identity: identity)])

        let relaunched = SyncEngine(configuration: SyncConfiguration(deviceName: "Mac"), secrets: mac.secrets,
                                    state: mac.state, hub: hub.factory)
        #expect(try await relaunched.load() == false)
        #expect(mac.state.load() == nil)
        try await relaunched.setup(hubURL: hubURL, setupToken: hub.setupToken)
        #expect(await relaunched.deviceId == id)
    }

    @Test("another key can't take over a claimed Hub")
    func otherKeyStillRefused() async throws {
        let hub = FakeHub()
        let mac = await TestDevice.make("Mac", hub: hub)
        try await mac.engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        let intruder = await TestDevice.make("Other", hub: hub)
        await #expect(throws: HubError.self) {
            try await intruder.engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        }
        #expect(await hub.activeIds() == [await mac.id])
    }
}
