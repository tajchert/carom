import CaromHub
import CaromProtocol
import CaromStore
import Foundation
import Testing

@testable import CaromSync

private let offline = HubError.transport(.notConnectedToInternet)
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
}
