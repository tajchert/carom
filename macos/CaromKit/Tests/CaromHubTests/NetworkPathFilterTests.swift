import Testing

@testable import CaromHub

@Suite("Network path changes")
struct NetworkPathFilterTests {
    let wifi = NetworkPath(isSatisfied: true, interfaces: ["en0"])
    let ethernet = NetworkPath(isSatisfied: true, interfaces: ["en5", "en0"])
    let vpn = NetworkPath(isSatisfied: true, interfaces: ["utun4", "en0"])
    let down = NetworkPath(isSatisfied: false)

    @Test("a switch between usable paths is reported, not only up and down")
    func reportsInterfaceChanges() {
        var filter = NetworkPathFilter()
        #expect(filter.settled(filter.update(wifi)) == wifi)
        #expect(filter.settled(filter.update(ethernet)) == ethernet)
        #expect(filter.settled(filter.update(vpn)) == vpn)
        #expect(filter.settled(filter.update(down)) == down)
    }

    @Test("repeats of the same path are not reported")
    func dropsRepeats() {
        var filter = NetworkPathFilter()
        #expect(filter.settled(filter.update(wifi)) == wifi)
        #expect(filter.settled(filter.update(wifi)) == nil)
    }

    @Test("a secondary interface coming or going is not a new path")
    func ignoresSecondaryInterfaces() {
        var filter = NetworkPathFilter()
        #expect(filter.settled(filter.update(wifi)) == wifi)
        #expect(filter.settled(filter.update(NetworkPath(isSatisfied: true, interfaces: ["en0", "utun3"]))) == nil)
        #expect(filter.settled(filter.update(wifi)) == nil)
    }

    @Test("a burst of updates settles into one report, or none if it ends where it began")
    func settlesBursts() {
        var filter = NetworkPathFilter()
        #expect(filter.settled(filter.update(wifi)) == wifi)
        let first = filter.update(down)
        let second = filter.update(ethernet)
        #expect(filter.settled(first) == nil)
        #expect(filter.settled(second) == ethernet)

        let a = filter.update(down)
        let b = filter.update(ethernet)
        #expect(filter.settled(a) == nil)
        #expect(filter.settled(b) == nil)
    }
}
