import Testing

@testable import CaromDesktop

@MainActor
private final class FakePlayer: RingPlaying {
    var starts = 0
    var stops = 0
    func start() { starts += 1 }
    func stop() { stops += 1 }
}

@MainActor
@Suite struct CallRingerTests {
    private let timers = VirtualTimers()

    private func makeRinger(_ player: FakePlayer) -> CallRinger {
        CallRinger(player: player, stopDelay: .milliseconds(250), sleep: timers.sleep)
    }

    @Test func ringsOnceForRepeatedStarts() {
        let player = FakePlayer()
        let ringer = makeRinger(player)
        ringer.start("a")
        ringer.start("a")
        #expect(player.starts == 1)
    }

    @Test func stopsAfterTheDelay() async {
        let player = FakePlayer()
        let ringer = makeRinger(player)
        ringer.start("a")
        ringer.stop("a")
        await timers.advance(by: .milliseconds(249))
        #expect(player.stops == 0, "not at once")
        await timers.advance(by: .milliseconds(1))
        #expect(player.stops == 1)
        withExtendedLifetime(ringer) {}  // the stop task holds it weakly
    }

    @Test func aRebuiltCardKeepsTheRingGoing() async {
        let player = FakePlayer()
        let ringer = makeRinger(player)
        ringer.start("a")
        ringer.stop("a")
        ringer.start("a")
        await timers.advance(by: .seconds(10))
        #expect(player.starts == 1 && player.stops == 0)
    }

    @Test func ringsUntilTheLastCallEnds() async {
        let player = FakePlayer()
        let ringer = makeRinger(player)
        ringer.start("a")
        ringer.start("b")
        ringer.stop("a")
        await timers.advance(by: .seconds(10))
        #expect(player.stops == 0, "b still rings")
        ringer.stop("b")
        await timers.advance(by: .milliseconds(250))
        #expect(player.stops == 1)
        withExtendedLifetime(ringer) {}
    }

    @Test func canRingAgainLater() async {
        let player = FakePlayer()
        let ringer = makeRinger(player)
        ringer.start("a")
        ringer.stop("a")
        await timers.advance(by: .milliseconds(250))
        #expect(player.stops == 1)
        ringer.start("b")
        #expect(player.starts == 2)
    }

    @Test func stoppingAnUnknownCallIsHarmless() async {
        let player = FakePlayer()
        let ringer = makeRinger(player)
        ringer.stop("zzz")
        await timers.advance(by: .seconds(10))
        #expect(player.stops == 0)
    }
}
