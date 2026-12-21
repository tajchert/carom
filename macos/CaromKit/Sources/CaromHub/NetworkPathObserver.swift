import Foundation
import Network

/// What `NetworkPathObserver` reports: whether the network is usable and through which
/// interfaces, in the system's order of preference. A change of interfaces while usable (Wi-Fi
/// to Ethernet, a VPN coming up) is a new path on which the old socket may be dead.
public struct NetworkPath: Sendable, Equatable {
    public var isSatisfied: Bool
    public var interfaces: [String]

    public init(isSatisfied: Bool, interfaces: [String] = []) {
        self.isSatisfied = isSatisfied
        self.interfaces = interfaces
    }

    /// Only the status and the preferred interface matter for the socket: a secondary
    /// interface (an idle utun, a second Wi-Fi) coming or going doesn't move its route.
    func sameRoute(as other: NetworkPath?) -> Bool {
        guard let other else { return false }
        return isSatisfied == other.isSatisfied && interfaces.first == other.interfaces.first
    }

    init(_ path: Network.NWPath) {
        let usable = path.status == .satisfied
        self.init(isSatisfied: usable, interfaces: usable ? path.availableInterfaces.map(\.name) : [])
    }
}

/// Lets a path through once it has stayed the same for `settle`, and only when its route differs
/// from the last one let through, so the burst of updates during a switch causes one reconnect.
struct NetworkPathFilter {
    private(set) var lastEmitted: NetworkPath?
    private var pending: NetworkPath?
    private var generation = 0

    /// Records an update; returns the generation to pass to `settled` once `settle` has passed.
    mutating func update(_ path: NetworkPath) -> Int {
        pending = path
        generation += 1
        return generation
    }

    /// The path to report, if no update arrived since `generation` and it is new.
    mutating func settled(_ generation: Int) -> NetworkPath? {
        guard generation == self.generation, let pending, !pending.sameRoute(as: lastEmitted) else { return nil }
        lastEmitted = pending
        self.pending = nil
        return pending
    }
}

/// Wraps `NWPathMonitor` as an `AsyncStream` of settled path changes. Wire it to
/// `HubSocket.networkPathChanged(isSatisfied:)`:
///
///     let observer = NetworkPathObserver()
///     Task { for await path in observer.updates { await socket.networkPathChanged(isSatisfied: path.isSatisfied) } }
public final class NetworkPathObserver: Sendable {
    public let updates: AsyncStream<NetworkPath>
    private let monitor: NWPathMonitor

    public init(settle: Duration = .milliseconds(750),
                queue: DispatchQueue = DispatchQueue(label: "app.carom.network-path")) {
        let monitor = NWPathMonitor()
        self.monitor = monitor
        let (stream, continuation) = AsyncStream.makeStream(of: NetworkPath.self, bufferingPolicy: .bufferingNewest(1))
        updates = stream
        let filter = FilterBox()
        let delay = Double(settle.components.seconds) + Double(settle.components.attoseconds) / 1e18
        // The handler and the settle timer both run on `queue`, so the filter needs no lock.
        monitor.pathUpdateHandler = { path in
            let generation = filter.value.update(NetworkPath(path))
            queue.asyncAfter(deadline: .now() + delay) {
                if let settled = filter.value.settled(generation) { continuation.yield(settled) }
            }
        }
        continuation.onTermination = { _ in monitor.cancel() }
        monitor.start(queue: queue)
    }

    deinit { monitor.cancel() }
}

private final class FilterBox: @unchecked Sendable {
    var value = NetworkPathFilter()
}
