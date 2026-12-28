import CaromProtocol
import CaromStore
import Foundation
import os
import Testing

@testable import CaromSync

/// Counts writes and can refuse them, to see when the engine saves its state.
final class CountingStateStore: StateStore {
    private let inner = InMemoryStateStore()
    private let counters = OSAllocatedUnfairLock(initialState: (saves: 0, failing: false))

    var saves: Int { counters.withLock { $0.saves } }
    func setFailing(_ failing: Bool) { counters.withLock { $0.failing = failing } }

    func load() -> SyncState? { inner.load() }
    func save(_ state: SyncState) throws {
        try counters.withLock {
            if $0.failing { throw CocoaError(.fileWriteNoPermission) }
            $0.saves += 1
        }
        inner.save(state)
    }
    func wipe() { inner.wipe() }
}

@Suite("Debounced state writes")
struct PersistTests {
    private func device(_ name: String, kind: DeviceKind = .desktop, hub: FakeHub, delay: Duration,
                        ackDelay: Duration = .milliseconds(50))
        async -> (TestDevice, CountingStateStore)
    {
        var config = SyncConfiguration(deviceName: name)
        config.kind = kind
        if kind == .phone {
            config.platform = "android"
            config.caps = [MessageType.notificationDismiss.rawValue, MessageType.clipboardSet.rawValue]
        }
        config.welcomePollInterval = .milliseconds(10)
        config.persistDelay = delay
        config.ackDelay = ackDelay
        let secrets = InMemorySecretStore()
        let store = CountingStateStore()
        let engine = SyncEngine(configuration: config, secrets: secrets, state: store, hub: hub.factory)
        let recorder = Recorder()
        await engine.setHandler(recorder)
        return (TestDevice(engine: engine, recorder: recorder, secrets: secrets, state: InMemoryStateStore()), store)
    }

    @Test("changes are coalesced until the delay or a flush")
    func coalesces() async throws {
        let hub = FakeHub()
        let (mac, store) = await device("Mac", hub: hub, delay: .seconds(3600))
        try await mac.engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        await mac.engine.flushState()
        let before = store.saves
        for i in 0..<5 { await mac.engine.setSetting("k\(i)", .bool(true)) }
        #expect(store.saves == before)
        await mac.engine.flushState()
        #expect(store.saves == before + 1)
        #expect(store.load()?.settings.count == 5)
        await mac.engine.flushState()
        #expect(store.saves == before + 1)
    }

    @Test("a rename or a receive rule is written at once")
    func userChangesWriteAtOnce() async throws {
        let hub = FakeHub()
        let (mac, store) = await device("Mac", hub: hub, delay: .seconds(3600))
        try await mac.engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        try await mac.engine.rename("Studio")
        #expect(store.load()?.deviceName == "Studio")
        try await mac.engine.setReceiveRule(nil, for: .clipboardSet)
        #expect(store.load()?.receive?[MessageType.clipboardSet.rawValue] == nil)
        #expect(store.load()?.receive != nil)
    }

    @Test("the delayed write happens on its own")
    func writesAfterDelay() async throws {
        let hub = FakeHub()
        let (mac, store) = await device("Mac", hub: hub, delay: .milliseconds(20))
        try await mac.engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        await mac.engine.setSetting("k", .bool(true))
        #expect(await waitUntil { store.load()?.settings["k"] == .bool(true) })
    }

    @Test("a send writes once before the post; the queued message is durable")
    func sendWritesOnce() async throws {
        let hub = FakeHub()
        let (mac, store) = await device("Mac", hub: hub, delay: .seconds(3600))
        let (phone, _) = await device("Pixel", kind: .phone, hub: hub, delay: .seconds(3600))
        try await mac.engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        try await pair(phone, via: mac)
        await mac.engine.flushState()
        let before = store.saves
        let (msgId, _) = try await mac.engine.sendReturningMsgId(ClipboardSet(text: "x"))
        #expect(store.saves == before + 1)
        #expect(store.load()?.lastMsgId == msgId)
    }

    @Test("a socket message is acknowledged only after its seen id is saved")
    func flushBeforeAck() async throws {
        let hub = FakeHub()
        let (mac, store) = await device("Mac", hub: hub, delay: .seconds(3600))
        let (phone, _) = await device("Pixel", kind: .phone, hub: hub, delay: .seconds(3600))
        try await mac.engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        try await pair(phone, via: mac)
        let macId = await mac.id

        let (first, _) = try await phone.engine.sendReturningMsgId(ClipboardSet(text: "one"))
        var frames = await hub.framesFor(macId)
        let msg1 = try #require(frames.last { if case .msg = $0 { true } else { false } })
        await mac.engine.handle(.frame(msg1))
        #expect(await hub.pendingCount(for: macId) == 0)
        #expect(store.load()?.seen[try #require(first)] != nil)

        // A write that fails leaves the message unacknowledged, so the Hub redelivers it.
        store.setFailing(true)
        _ = try await phone.engine.send(ClipboardSet(text: "two"))
        frames = await hub.framesFor(macId)
        let msg2 = try #require(frames.last { if case .msg = $0 { true } else { false } })
        await mac.engine.handle(.frame(msg2))
        #expect(await hub.pendingCount(for: macId) == 1)
        await #expect(throws: SyncError.self) { try await mac.engine.fetchMessages() }
        #expect(await hub.pendingCount(for: macId) == 1)

        store.setFailing(false)
        #expect(try await mac.engine.fetchMessages() == 1)
        #expect(await hub.pendingCount(for: macId) == 0)
        // The redelivered copy was handled once: the seen id from the first pass is in memory.
        #expect(await mac.recorder.messages.count == 2)
    }

    @Test("a burst of socket messages shares state writes and acks, saved before each ack")
    func batchesSocketMessages() async throws {
        let hub = FakeHub()
        // Long enough that a stalled runner does not split the burst into many batches.
        let (mac, store) = await device("Mac", hub: hub, delay: .seconds(3600), ackDelay: .milliseconds(500))
        let (phone, _) = await device("Pixel", kind: .phone, hub: hub, delay: .seconds(3600))
        try await mac.engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        try await pair(phone, via: mac)
        for i in 0..<40 { _ = try await phone.engine.send(ClipboardSet(text: "\(i)")) }
        let frames = await hub.messageFrames(for: await mac.id)
        let last = try #require(frames.last)
        #expect(frames.count == 40)

        await mac.engine.flushState()
        let before = store.saves
        let seenAtAck = OSAllocatedUnfairLock<[Int]>(initialState: [])
        let connector = FrameConnector(frames: frames.map(\.text)) { _ in
            seenAtAck.withLock { $0.append(store.load()?.seen.count ?? 0) }
        }
        _ = await mac.engine.startRealtime(connector: connector)
        #expect(await waitUntil { connector.acks.last == last.seq })
        #expect(await mac.recorder.messages.count == 40)
        #expect(connector.acks.count <= 3)
        #expect(store.saves - before <= 3)
        #expect(seenAtAck.withLock { $0.last } == 40)
        await mac.engine.stopRealtime()
    }

    @Test("a wipe cancels the pending write")
    func wipeCancels() async throws {
        let hub = FakeHub()
        let (mac, store) = await device("Mac", hub: hub, delay: .milliseconds(20))
        try await mac.engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        await mac.engine.setSetting("k", .bool(true))
        await mac.engine.wipe()
        try await Task.sleep(for: .milliseconds(100))
        #expect(store.load() == nil)
    }

    @Test("replies to a just-sent message pass the reply rules without a rebuild in between")
    func lookupsFollowSends() async throws {
        let hub = FakeHub()
        let (mac, _) = await device("Mac", hub: hub, delay: .seconds(3600))
        let (phone, _) = await device("Pixel", kind: .phone, hub: hub, delay: .seconds(3600))
        try await mac.engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        try await pair(phone, via: mac)
        // The phone receives once (building its lookups), then sends, then gets a reply to it.
        _ = try await mac.engine.send(ClipboardSet(text: "warm up"))
        _ = try await phone.engine.fetchMessages()
        let posted = NotificationPosted(key: "k1", app: .init(id: "a", name: "A"), title: "t", text: nil,
                                        postedAt: 1)
        let (postedId, _) = try await phone.engine.sendReturningMsgId(posted)
        _ = try await mac.engine.fetchMessages()
        _ = try await mac.engine.send(NotificationDismiss(key: "k1"), replyTo: postedId)
        _ = try await phone.engine.fetchMessages()
        #expect(await phone.recorder.messages.contains { $0.message == .notificationDismiss(NotificationDismiss(key: "k1")) })
    }
}
