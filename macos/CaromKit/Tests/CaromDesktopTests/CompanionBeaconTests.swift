import CoreBluetooth
import Testing

@testable import CaromDesktop

private final class FakeRadio: BeaconRadio {
    var delegate: (any CBPeripheralManagerDelegate)?
    var starts = 0
    func startAdvertising(_ advertisementData: [String: Any]?) { starts += 1 }
    func stopAdvertising() {}
}

@MainActor
@Suite struct CompanionBeaconTests {
    @Test func advertisesAgainAfterABluetoothReset() {
        let radio = FakeRadio()
        let beacon = CompanionBeacon { _ in radio }
        defer { beacon.stop() }
        beacon.start()
        beacon.stateChanged(.poweredOn)
        beacon.advertisingStarted(failed: false)
        let first = beacon.state

        beacon.stateChanged(.resetting)
        #expect(beacon.state == .starting)
        beacon.stateChanged(.poweredOn)
        #expect(radio.starts == 2)
        beacon.advertisingStarted(failed: false)
        guard case .advertising = beacon.state else {
            Issue.record("\(beacon.state)")
            return
        }
        #expect(beacon.state == first)  // the same deadline
    }

    @Test func stopsAtTheDeadlineWhenBluetoothDoesNotComeBack() async throws {
        let beacon = CompanionBeacon(window: .milliseconds(50)) { _ in FakeRadio() }
        defer { beacon.stop() }
        beacon.start()
        beacon.stateChanged(.poweredOn)
        beacon.advertisingStarted(failed: false)
        beacon.stateChanged(.resetting)
        #expect(beacon.state == .starting)
        for _ in 0..<200 where beacon.state != .idle { try await Task.sleep(for: .milliseconds(10)) }
        #expect(beacon.state == .idle)
    }
}
