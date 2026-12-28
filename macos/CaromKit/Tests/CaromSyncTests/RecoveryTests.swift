import CaromHub
import CaromProtocol
import CaromStore
import Foundation
import Testing
import os

@testable import CaromSync

private let offline = HubError.transport(.notConnectedToInternet)
private let forbidden = HubError.api(HubAPIError(status: 403, code: .forbidden, message: ""))
private let serverError = HubError.api(HubAPIError(status: 503, code: .badRequest, message: ""))

@Suite("Sync engine: recovery after failed Hub calls")
struct RecoveryTests {
    private func pairedDevices(retryBaseMs: Int = 50) async throws -> (hub: FakeHub, mac: TestDevice, phone: TestDevice) {
        let hub = FakeHub()
        let mac = await TestDevice.make("Mac", hub: hub, retryBaseMs: retryBaseMs)
        let phone = await TestDevice.make("Pixel", kind: .phone, hub: hub)
        try await mac.engine.setup(hubURL: hubURL, setupToken: hub.setupToken)
        try await pair(phone, via: mac)
        return (hub, mac, phone)
    }

    // MARK: Outbox

    @Test("overlapping flushes post a queued message once")
    func overlappingFlushes() async throws {
        let (hub, mac, _) = try await pairedDevices(retryBaseMs: 0)
        await hub.injectPostFailures([offline])
        #expect(try await mac.engine.send(ClipboardSet(text: "queued")) == .queued)
        let before = await hub.postCount

        await hub.holdPosts()
        async let first = mac.engine.flushOutbox()
        #expect(await waitUntil { await hub.heldPostCount == 1 })
        #expect(await mac.engine.flushOutbox().isEmpty)
        await hub.injectPostFailures([offline])
        await hub.releasePosts()
        #expect(await first == [.queued])
        #expect(await hub.postCount == before + 1)
        #expect(await mac.engine.outbox.first?.attempts == 2)
    }

    @Test("a reconnect sends queued messages without waiting out their backoff")
    func reconnectIgnoresBackoff() async throws {
        let (hub, mac, _) = try await pairedDevices(retryBaseMs: 60_000)
        await hub.injectPostFailures([offline])
        #expect(try await mac.engine.send(ClipboardSet(text: "queued")) == .queued)
        #expect(await mac.engine.flushOutbox().isEmpty)  // not due
        await mac.engine.handle(.connected)
        #expect(await mac.engine.outbox.isEmpty)
    }

    @Test("queued messages go out once the socket is really up")
    func flushesWhenHubAnswers() async throws {
        let (hub, mac, _) = try await pairedDevices(retryBaseMs: 60_000)
        // The first post and the flush on `.connected` (before the handshake) both fail.
        await hub.injectPostFailures([offline, offline])
        #expect(try await mac.engine.send(ClipboardSet(text: "queued")) == .queued)
        let connector = GatedPingConnector()
        _ = await mac.engine.startRealtime(connector: connector)
        #expect(await waitUntil { await mac.engine.outbox.first?.attempts == 2 })
        connector.open()
        #expect(await waitUntil { await mac.engine.outbox.isEmpty })
        await mac.engine.stopRealtime()
    }

    private func queueTwo(_ hub: FakeHub, _ mac: TestDevice) async throws -> [String] {
        await hub.injectPostFailures([offline, offline])
        #expect(try await mac.engine.send(ClipboardSet(text: "first")) == .queued)
        #expect(try await mac.engine.send(ClipboardSet(text: "second")) == .queued)
        return await mac.engine.outbox.map(\.envelope.msgId)
    }

    private func arrived(_ hub: FakeHub, at device: TestDevice) async -> [String] {
        await hub.framesFor(await device.id).compactMap {
            guard case .msg(_, let envelope) = $0 else { return nil }
            return envelope["msg_id"]?.stringValue
        }
    }

    @Test("an overlapping flush does not post a later message first")
    func overlappingFlushKeepsOrder() async throws {
        let (hub, mac, phone) = try await pairedDevices(retryBaseMs: 0)
        let queued = try await queueTwo(hub, mac)
        await hub.holdPosts()
        async let first = mac.engine.flushOutbox()
        #expect(await waitUntil { await hub.heldPostCount == 1 })
        async let second: Void = mac.engine.handle(.connected)
        try await Task.sleep(for: .milliseconds(50))
        #expect(await hub.heldPostCount == 1)
        await hub.releasePosts()
        _ = await (first, second)
        #expect(await arrived(hub, at: phone) == queued)
    }

    @Test("a reconnect during a flush that then fails still sends everything")
    func reconnectDuringFlush() async throws {
        let (hub, mac, phone) = try await pairedDevices(retryBaseMs: 60_000)
        let queued = try await queueTwo(hub, mac)
        await hub.holdPosts()
        async let first: Void = mac.engine.handle(.connected)
        #expect(await waitUntil { await hub.heldPostCount == 1 })
        async let second: Void = mac.engine.handle(.connected)
        try await Task.sleep(for: .milliseconds(50))
        await hub.injectPostFailures([offline])
        await hub.releasePosts()
        _ = await (first, second)
        #expect(await arrived(hub, at: phone) == queued)
    }

    // MARK: Own record

    @Test("a rename or receive rule whose publish failed is published later, once")
    func republishesSettings() async throws {
        let (hub, mac, phone) = try await pairedDevices()
        await hub.fail(.putRecord, [offline, offline])
        await #expect(throws: HubError.self) { try await mac.engine.rename("Studio") }
        await #expect(throws: HubError.self) { try await mac.engine.setReceiveRule(nil, for: .clipboardSet) }

        let before = await hub.recordPuts
        await mac.engine.handle(.connected)
        await mac.engine.flushOutbox()
        #expect(await hub.recordPuts == before + 1)
        try await phone.engine.refreshDirectory()
        let record = try #require(await phone.engine.directory.first?.record)
        #expect(record.name == "Studio")
        #expect(record.receive[MessageType.clipboardSet.rawValue] == nil)
    }

    @Test("a refused record is not published again until a dir frame")
    func refusedRecord() async throws {
        let (hub, mac, _) = try await pairedDevices(retryBaseMs: 0)
        await hub.fail(.putRecord, [offline, forbidden])
        await #expect(throws: HubError.self) { try await mac.engine.rename("Studio") }
        let before = await hub.recordPuts
        for _ in 0..<3 { await mac.engine.flushOutbox() }
        #expect(await hub.recordPuts == before)
        await mac.engine.handle(.frame(.dir))
        #expect(await hub.recordPuts == before + 1)
    }

    @Test("a failed publish after a rekey keeps the refresh going and is repeated")
    func republishesUnderNewKey() async throws {
        let (hub, mac, phone) = try await pairedDevices()
        let laptop = await TestDevice.make("Laptop", hub: hub)
        try await pair(laptop, via: mac)
        try await phone.engine.refreshDirectory()
        try await mac.engine.revoke(deviceId: await laptop.id)

        await hub.fail(.putRecord, [offline])
        try await phone.engine.refreshDirectory()
        #expect(await phone.recorder.events.contains(.keyRotated(kv: 2)))
        #expect(await phone.recorder.events.contains(.deviceRemoved(name: "Laptop", by: "Mac")))
        try await mac.engine.refreshDirectory()
        #expect(await mac.engine.directory.first?.kv == 1)

        try await phone.engine.refreshDirectory()
        try await mac.engine.refreshDirectory()
        #expect(await mac.engine.directory.first?.kv == 2)
    }

    // MARK: Rekey and revoke

    @Test("a rekey includes a device that paired since the last refresh")
    func rekeyRefreshesFirst() async throws {
        let (hub, mac, _) = try await pairedDevices()
        let laptop = await TestDevice.make("Laptop", hub: hub)
        let invite = try await mac.engine.createPairingInvite()
        _ = try await laptop.engine.beginJoin(uri: invite.uri)
        _ = try await mac.engine.pollPairing(pairId: invite.pairId)
        try await mac.engine.approvePairing(pairId: invite.pairId)
        try await laptop.engine.completeJoin()
        #expect(await mac.engine.directory.count == 1)

        try await mac.engine.rekey()
        try await laptop.engine.refreshDirectory()
        #expect(await laptop.engine.currentKv == 2)
    }

    private func withLaptop(retryBaseMs: Int = 50) async throws
        -> (hub: FakeHub, mac: TestDevice, phone: TestDevice, laptopId: String)
    {
        let (hub, mac, phone) = try await pairedDevices(retryBaseMs: retryBaseMs)
        let laptop = await TestDevice.make("Laptop", hub: hub)
        try await pair(laptop, via: mac)
        try await phone.engine.refreshDirectory()
        return (hub, mac, phone, await laptop.id)
    }

    @Test("a removal whose rekey failed is finished later, also after a restart")
    func retriesRekeyAfterRevoke() async throws {
        let (hub, mac, _, laptopId) = try await withLaptop()
        await hub.fail(.putKeyring, [offline])
        await #expect(throws: HubError.self) { try await mac.engine.revoke(deviceId: laptopId) }
        #expect(await hub.keyringVersions().isEmpty)

        let restarted = SyncEngine(configuration: SyncConfiguration(deviceName: "Mac"), secrets: mac.secrets,
                                   state: mac.state, hub: hub.factory)
        #expect(try await restarted.load())
        await restarted.handle(.connected)
        #expect(await hub.keyringVersions() == [2])
        #expect(await restarted.currentKv == 2)
        await restarted.flushOutbox()
        #expect(await hub.keyringVersions() == [2])
    }

    @Test("removing the same device again after a failed rekey works")
    func revokeAgain() async throws {
        let (hub, mac, _, laptopId) = try await withLaptop()
        await hub.fail(.putKeyring, [offline])
        await #expect(throws: HubError.self) { try await mac.engine.revoke(deviceId: laptopId) }
        try await mac.engine.revoke(deviceId: laptopId)
        #expect(await mac.engine.currentKv == 2)
    }

    @Test("a revoke whose answer was lost is followed by the rekey")
    func revokeAnswerLost() async throws {
        let (hub, mac, _, laptopId) = try await withLaptop()
        await hub.fail(.revoke, [offline], afterEffect: true)
        await #expect(throws: HubError.self) { try await mac.engine.revoke(deviceId: laptopId) }
        await mac.engine.flushOutbox()
        #expect(await mac.engine.currentKv == 2)
        #expect(await mac.recorder.events.contains(.deviceRemoved(name: "Laptop", by: "Mac")))
    }

    @Test("a refused rekey retry waits for a reconnect or a dir frame", arguments: [
        HubSocket.Event.connected, .frame(.dir),
    ])
    func refusedRekeyRetry(event: HubSocket.Event) async throws {
        let (hub, mac, _, laptopId) = try await withLaptop(retryBaseMs: 0)
        await hub.fail(.putKeyring, [offline, forbidden])
        await #expect(throws: HubError.self) { try await mac.engine.revoke(deviceId: laptopId) }
        for _ in 0..<3 { await mac.engine.flushOutbox() }
        #expect(await hub.keyringVersions().isEmpty)

        await mac.engine.handle(event)
        await mac.engine.flushOutbox()
        #expect(await hub.keyringVersions() == [2])
    }

    @Test("a refused token is reported once, not on every flush")
    func tokenRejectedOnce() async throws {
        let (hub, mac, _, laptopId) = try await withLaptop(retryBaseMs: 0)
        await hub.fail(.putKeyring, [offline])
        await #expect(throws: HubError.self) { try await mac.engine.revoke(deviceId: laptopId) }
        await hub.forceRemove(await mac.id)
        for _ in 0..<3 { await mac.engine.flushOutbox() }
        #expect(await mac.recorder.events.filter { $0 == .tokenRejected }.count == 1)
    }

    @Test("a rekey retry that failed offline backs off until the connection is back")
    func rekeyRetryBacksOff() async throws {
        let (hub, mac, _, laptopId) = try await withLaptop(retryBaseMs: 60_000)
        await hub.fail(.putKeyring, [offline, offline])
        await #expect(throws: HubError.self) { try await mac.engine.revoke(deviceId: laptopId) }
        for _ in 0..<3 { await mac.engine.flushOutbox() }
        #expect(await hub.keyringVersions().isEmpty)
        await mac.engine.handle(.connected)
        #expect(await hub.keyringVersions() == [2])
    }

    @Test("a revoke during the refresh of a rekey retry is not forgotten", arguments: [true, false])
    func revokeDuringRetry(sameDevice: Bool) async throws {
        let (hub, mac, phone, laptopId) = try await withLaptop()
        await hub.fail(.revoke, [offline])
        await #expect(throws: HubError.self) { try await mac.engine.revoke(deviceId: laptopId) }

        await hub.holdListings()
        async let retry = mac.engine.flushOutbox()
        #expect(await waitUntil { await hub.heldListingCount == 1 })
        await hub.fail(.revoke, [offline], afterEffect: true)
        let id = sameDevice ? laptopId : await phone.id
        await #expect(throws: HubError.self) { try await mac.engine.revoke(deviceId: id) }
        await hub.releaseListings()
        _ = await retry

        await mac.engine.flushOutbox()
        #expect(await mac.engine.currentKv == 2)
    }

    @Test("a revoke that never reached the Hub does not cut the device off")
    func revokeNotApplied() async throws {
        let (hub, mac, _, laptopId) = try await withLaptop()
        await hub.fail(.revoke, [offline])
        await #expect(throws: HubError.self) { try await mac.engine.revoke(deviceId: laptopId) }
        await mac.engine.flushOutbox()
        #expect(await mac.engine.currentKv == 1)
        #expect(await mac.engine.directory.count == 2)
    }

    @Test("removing this device can be repeated after any step failed", arguments: [
        (FakeHub.Route.putKeyring, true), (.revoke, false), (.revoke, true),
    ])
    func leaveAgain(route: FakeHub.Route, afterEffect: Bool) async throws {
        let (hub, mac, phone) = try await pairedDevices()
        let macId = await mac.id
        await hub.fail(route, [offline], afterEffect: afterEffect)
        await #expect(throws: HubError.self) { try await mac.engine.revoke(deviceId: macId) }
        #expect(await mac.engine.isConfigured)

        try await mac.engine.revoke(deviceId: macId)
        #expect(await !mac.engine.isConfigured)
        #expect(await hub.activeIds() == [await phone.id])
        #expect(await hub.keyringVersions() == [2])
    }

    @Test("this device can leave after a peer already rekeyed without it")
    func leaveAfterPeerRekeyedWithoutUs() async throws {
        let (hub, mac, phone) = try await pairedDevices()
        let macId = await mac.id
        // The phone has not republished, so the Mac still counts it as a member under the old key.
        await hub.fail(.putRecord, [offline])
        try await phone.engine.rekey(excluding: [macId])
        try await mac.engine.revoke(deviceId: macId)
        #expect(await !mac.engine.isConfigured)
        #expect(await hub.activeIds() == [await phone.id])
        #expect(await hub.keyringVersions() == [2])
    }

    // MARK: Messages that need a directory refresh

    /// The phone rekeys and sends under the new key, which the Mac has not fetched yet.
    private func messageUnderNewKey() async throws -> (hub: FakeHub, mac: TestDevice) {
        let (hub, mac, phone) = try await pairedDevices()
        try await phone.engine.rekey()
        guard case .sent = try await phone.engine.send(ClipboardSet(text: "new key")) else {
            Issue.record("not sent")
            return (hub, mac)
        }
        return (hub, mac)
    }

    @Test("a message is held back, not acknowledged, while the refresh it needs fails")
    func holdsMessageBack() async throws {
        let (hub, mac) = try await messageUnderNewKey()
        let macId = await mac.id
        // One failure for the refresh on `.connected`, two for the message.
        await hub.fail(.devices, [serverError, serverError, serverError])
        let connector = FrameConnector(frames: await hub.messageFrames(for: macId).map(\.text))
        _ = await mac.engine.startRealtime(connector: connector)
        #expect(await waitUntil { !connector.acks.isEmpty })
        #expect(await mac.recorder.messages.map(\.message) == [.clipboardSet(ClipboardSet(text: "new key"))])
        #expect(await !mac.recorder.events.contains(.messageDropped(.unknownKv)))
        await mac.engine.stopRealtime()
    }

    @Test("a pull stops before a message it could not judge")
    func pullHoldsMessageBack() async throws {
        let (hub, mac) = try await messageUnderNewKey()
        let macId = await mac.id
        await hub.fail(.keyring, [serverError])
        await #expect(throws: HubError.self) { try await mac.engine.fetchMessages() }
        #expect(await hub.pendingCount(for: macId) == 1)
        #expect(try await mac.engine.fetchMessages() == 1)
        #expect(await mac.recorder.messages.count == 1)
        #expect(await hub.pendingCount(for: macId) == 0)
    }

    @Test("a refresh refused for good still drops the message, so it cannot block the rest")
    func permanentFailureDrops() async throws {
        let (hub, mac) = try await messageUnderNewKey()
        await hub.fail(.devices, [.api(HubAPIError(status: 400, code: .badRequest, message: ""))])
        #expect(try await mac.engine.fetchMessages() == 1)
        #expect(await mac.recorder.events.contains(.messageDropped(.unknownKv)))
    }
}

/// Delivers `frames` on the first connection and records the acks sent back.
final class FrameConnector: WebSocketConnector {
    private let state: OSAllocatedUnfairLock<(frames: [String], acks: [Int])>
    private let onAck: @Sendable (Int) -> Void

    init(frames: [String], onAck: @escaping @Sendable (Int) -> Void = { _ in }) {
        state = OSAllocatedUnfairLock(initialState: (frames, []))
        self.onAck = onAck
    }

    var acks: [Int] { state.withLock { $0.acks } }
    func connect(url: URL, token: String) -> any WebSocketConnection { Connection(self) }

    private final class Connection: WebSocketConnection {
        let owner: FrameConnector
        let idle = PingConnection()
        init(_ owner: FrameConnector) { self.owner = owner }

        func receive() async throws -> WebSocketMessage {
            if let next = owner.state.withLock({ $0.frames.isEmpty ? nil : $0.frames.removeFirst() }) { return .text(next) }
            return try await idle.receive()
        }
        func send(_ text: String) async throws {
            guard let upTo = try JSON.parse(text)["up_to"]?.safeInt else { return }
            owner.onAck(upTo)
            owner.state.withLock { $0.acks.append(upTo) }
        }
        func sendPing() async throws {}
        func close(grace: Duration) { idle.close(grace: grace) }
        var closeCode: Int? { nil }
    }
}

/// A connection whose first pong arrives only after `open()`.
private final class GatedPingConnector: WebSocketConnector {
    private let opened = OSAllocatedUnfairLock(initialState: false)
    func open() { opened.withLock { $0 = true } }
    func connect(url: URL, token: String) -> any WebSocketConnection {
        Connection(inner: PingConnection(), isOpen: { self.opened.withLock { $0 } })
    }

    private final class Connection: WebSocketConnection {
        let inner: PingConnection
        let isOpen: @Sendable () -> Bool
        init(inner: PingConnection, isOpen: @escaping @Sendable () -> Bool) {
            self.inner = inner
            self.isOpen = isOpen
        }
        func receive() async throws -> WebSocketMessage { try await inner.receive() }
        func send(_ text: String) async throws {}
        func sendPing() async throws {
            while !isOpen() { try await Task.sleep(for: .milliseconds(5)) }
        }
        func close(grace: Duration) { inner.close(grace: grace) }
        var closeCode: Int? { nil }
    }
}
