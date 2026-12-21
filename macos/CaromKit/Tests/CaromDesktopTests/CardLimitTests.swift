import Foundation
import Testing

@testable import CaromDesktop

@MainActor
@Suite("Card limits")
struct CardLimitTests {
    final class Clock {
        var now = Date(timeIntervalSince1970: 1_800_000_000)
    }

    func coordinator(maxCards: Int = 200, clock: Clock, native: FakeNative = FakeNative()) -> NotificationCoordinator {
        var options = NotificationCoordinator.Options()
        options.maxCards = maxCards
        return NotificationCoordinator(native: native, panel: FakePanel(), focus: FakeFocus(), options: options,
                                       now: { clock.now }, sleep: CoordinatorTimers().sleep)
    }

    @Test("the oldest cards go once there are more than maxCards")
    func capsByCount() async {
        let clock = Clock()
        let native = FakeNative()
        let c = coordinator(maxCards: 3, clock: clock, native: native)
        for i in 0..<5 {
            await c.posted(Fixture.card(Fixture.posted("k\(i)"), at: clock.now.addingTimeInterval(Double(i))), quiet: true)
        }
        #expect(Set(c.cards.keys) == Set(["k2", "k3", "k4"].map { Fixture.id($0) }))
        #expect(Set(native.withdrawn) == ["k0", "k1"])
        // An update of a kept card does not push anything out.
        await c.posted(Fixture.card(Fixture.posted("k2", text: "new"), at: clock.now.addingTimeInterval(9)), quiet: true)
        #expect(c.cards.count == 3)
    }

    @Test("a card not updated for longer than the posted TTL is forgotten")
    func agesOut() async {
        let clock = Clock()
        let native = FakeNative()
        let c = coordinator(clock: clock, native: native)
        await c.posted(Fixture.card(Fixture.posted("old"), at: clock.now), quiet: true)
        clock.now = clock.now.addingTimeInterval(2 * 86_400 + 601)
        await c.posted(Fixture.card(Fixture.posted("new"), at: clock.now), quiet: true)
        #expect(Array(c.cards.keys) == [Fixture.id("new")])
        #expect(native.withdrawn == ["old"])
    }

    @Test("cards on the panel are never trimmed")
    func keepsPanelCards() async {
        let clock = Clock()
        let c = coordinator(maxCards: 1, clock: clock)
        await c.posted(Fixture.card(Fixture.posted("shown"), at: clock.now))
        await c.posted(Fixture.card(Fixture.posted("quiet"), at: clock.now.addingTimeInterval(1)), quiet: true)
        #expect(c.cards[Fixture.id("shown")] != nil)
        #expect(c.onPanel.contains(Fixture.id("shown")))
    }
}
