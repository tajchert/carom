import AppKit
import CaromProtocol
import Foundation

@testable import CaromDesktop

/// Builders for V2 notification bodies and cards. The only test file in this target that calls
/// the initializers of the nested `NotificationPosted` types (M1s).
enum Fixture {
    static let phone = "dev_" + String(repeating: "A", count: 22)
    static let otherPhone = "dev_" + String(repeating: "B", count: 22)

    static func blob(_ n: Int) -> BlobRef {
        BlobRef(id: "blob\(n)", key: "a2V5", mime: "image/webp", size: 100, hash: "hash\(n)", w: 96, h: 96)
    }

    static func posted(_ key: String = "k1", app: String = "com.chat", appName: String = "Chat",
                       title: String? = "Ana", text: String? = "See you at 8") -> NotificationPosted {
        NotificationPosted(key: key, app: .init(id: app, name: appName), title: title, text: text,
                           postedAt: 1_800_000_000_000)
    }

    static func card(_ posted: NotificationPosted, phone: String = phone, phoneName: String? = nil,
                     msgId: String = "m1", actions: Bool = true,
                     at date: Date = Date(timeIntervalSince1970: 1_800_000_000)) -> CardItem {
        CardItem(phoneId: phone, phoneName: phoneName, msgId: msgId, posted: posted, receivedAt: date,
                 phoneAcceptsActions: actions)
    }

    static func id(_ key: String, phone: String = phone) -> String { CardItem.id(phoneId: phone, key: key) }

    /// "Mark as read" (index 0) and an inline "Reply" (index 1) with two suggested replies.
    static func withActions(_ posted: NotificationPosted) -> NotificationPosted {
        var p = posted
        p.actions = [
            .init(index: 0, title: "Mark as read", semantic: 2, reply: nil),
            .init(index: 1, title: "Reply", semantic: 1, reply: .init(label: "Message", choices: ["On my way", "Thanks!"])),
        ]
        return p
    }

    static func messaging(_ key: String = "chat1") -> NotificationPosted {
        var p = posted(key, title: "Ana", text: "Sure")
        p.template = "messaging"
        p.conversation = .init(title: "Weekend", isGroup: true, icon: blob(1))
        p.messages = [
            .init(sender: .init(name: "Ana", key: "ana", icon: blob(2)), text: "Dinner at 8?", ts: 1_800_000_000_000, image: nil),
            .init(sender: .init(name: "Ben", key: "ben", icon: nil), text: "Look", ts: 1_800_000_001_000, image: blob(3)),
            .init(sender: nil, text: "Sure", ts: 1_800_000_002_000, image: nil),
        ]
        return withActions(p)
    }

    static func bigText() -> NotificationPosted {
        var p = posted("news", app: "com.news", appName: "News", title: "Storm warning", text: "Heavy rain expected tonight")
        p.template = "big_text"
        p.bigText = "Heavy rain expected tonight across the region. Avoid travel after 9 pm and keep away from rivers."
        p.subText = "Weather"
        return p
    }

    static func inbox() -> NotificationPosted {
        var p = posted("mail", app: "com.mail", appName: "Mail", title: "4 new emails", text: "Ana, Ben, Cy, Dee")
        p.template = "inbox"
        p.lines = ["Ana  Lunch?", "Ben  Invoice", "Cy  Photos", "Dee  Re: plan"]
        p.summaryText = "me@example.com"
        return p
    }

    static func bigPicture() -> NotificationPosted {
        var p = posted("photo", app: "com.photos", appName: "Photos", title: "New memory", text: "Summer 2026")
        p.template = "big_picture"
        p.picture = blob(4)
        p.pictureDesc = "A beach at sunset"
        p.largeIcon = blob(5)
        return p
    }

    static func colorized(_ argb: Int) -> NotificationPosted {
        var p = posted("nav", app: "com.maps", appName: "Maps", title: "Turn left", text: "in 200 m")
        p.color = argb
        p.colorized = true
        return p
    }

    static func live(_ key: String = "ride", value: Int = 30) -> NotificationPosted {
        var p = posted(key, app: "com.ride", appName: "Ride", title: "Driver arriving", text: "Blue Corolla")
        p.template = "progress"
        p.ongoing = true
        p.progress = .init(value: value, max: 100, indeterminate: false, segments: nil, points: nil,
                           trackerIcon: nil, startIcon: nil, endIcon: nil)
        p.live = .init(promoted: true, shortCriticalText: "3 min")
        return p
    }

    static func incomingCall(_ key: String = "call") -> NotificationPosted {
        var p = posted(key, app: "com.phone", appName: "Phone", title: "Mom", text: "Incoming call")
        p.template = "call"
        p.call = .init(type: "incoming", person: .init(name: "Mom", key: nil, icon: blob(9)), isVideo: false,
                       verification: nil)
        return p
    }

    static func grouped(_ key: String, group: String = "g1", summary: Bool = false, sortKey: String? = nil,
                        when: Int? = nil, alert: String = "all") -> NotificationPosted {
        var p = posted(key, title: summary ? "3 new messages" : "Message \(key)")
        p.group = .init(key: group, summary: summary, sortKey: sortKey, alert: alert)
        p.when = when
        return p
    }

    /// Every image field set: with `NoImageProvider` none of them loads (index Review Focus 3).
    static func everyImage() -> NotificationPosted {
        var p = messaging("all")
        p.app.icon = blob(10)
        p.smallIcon = blob(11)
        p.largeIcon = blob(12)
        p.picture = blob(13)
        p.color = 0xFF1E88E5
        return p
    }
}

@MainActor
final class FakeNative: NativeNotifying {
    var presented: [(notification: PresentedNotification, showPhoneName: Bool)] = []
    var withdrawn: [String] = []
    var withdrawnAll: [String] = []

    func present(_ notification: PresentedNotification, showPhoneName: Bool) async {
        presented.append((notification, showPhoneName))
    }
    func withdraw(phoneId: String, key: String) { withdrawn.append(key) }
    func withdrawAll(phoneId: String) { withdrawnAll.append(phoneId) }
}

@MainActor
final class FakePanel: CardPanelHosting {
    var bound = false
    var shows = 0
    var hides = 0
    var replyModes: [Bool] = []
    var alerts: [(announcement: String, sound: Bool)] = []

    func bind(_ coordinator: NotificationCoordinator) { bound = true }
    func show() { shows += 1 }
    func hide() { hides += 1 }
    func setReplyMode(_ on: Bool) { replyModes.append(on) }
    func alert(announcement: String, sound: Bool) { alerts.append((announcement, sound)) }
}

@MainActor
final class FakeFocus: FocusStatusProviding {
    var isFocused = false
    var authorizationRequests = 0
    func requestAuthorization() async { authorizationRequests += 1 }
}

/// A clock that moves one second per reading, so cards shown one after another order strictly.
@MainActor
private final class TickClock {
    private var now = Date(timeIntervalSince1970: 1_800_000_000)
    func next() -> Date {
        now = now.addingTimeInterval(1)
        return now
    }
}

/// Main-actor timers (the coordinator's fade and asleep, the ringer's stop) on virtual time: they fire only when a test calls
/// `advance(by:)`, so a busy main actor (parallel renders) cannot make them late.
@MainActor
final class VirtualTimers {
    private var now: Duration = .zero
    private var nextId = 0
    private var waiting: [Int: (deadline: Duration, resume: CheckedContinuation<Void, Never>)] = [:]

    /// The closure the code under test sleeps with. It stays on the main actor, so `settle()`
    /// really waits for a new timer to register and for a woken one to run.
    nonisolated var sleep: @MainActor @Sendable (Duration) async -> Void {
        { [self] delay in await self.wait(delay) }
    }

    private func wait(_ delay: Duration) async {
        let id = nextId
        nextId += 1
        await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                if Task.isCancelled {
                    continuation.resume()
                } else {
                    waiting[id] = (now + delay, continuation)
                }
            }
        } onCancel: {
            Task { @MainActor in self.wake(id) }
        }
    }

    private func wake(_ id: Int) { waiting.removeValue(forKey: id)?.resume.resume() }

    /// Moves virtual time on, fires every timer that is due, and lets the woken tasks run.
    func advance(by delay: Duration) async {
        await settle()  // timer tasks created just now register their sleep first
        now += delay
        for (id, entry) in waiting where entry.deadline <= now { wake(id) }
        await settle()
    }
}

/// Lets tasks already queued on the main actor (sends, woken timers) run.
@MainActor
func settle() async {
    for _ in 0..<20 { await Task.yield() }
}

@MainActor
func makeCoordinator(focused: Bool = false, fade: Duration = .seconds(6), asleep: Duration = .seconds(30),
                     timers: VirtualTimers = VirtualTimers())
    -> (NotificationCoordinator, FakeNative, FakePanel, FakeFocus)
{
    let native = FakeNative(), panel = FakePanel(), focus = FakeFocus(), clock = TickClock()
    focus.isFocused = focused
    var options = NotificationCoordinator.Options()
    options.fadeAfter = fade
    options.asleepAfter = asleep
    let coordinator = NotificationCoordinator(native: native, panel: panel, focus: focus, options: options,
                                              now: { clock.next() }, sleep: timers.sleep)
    return (coordinator, native, panel, focus)
}
