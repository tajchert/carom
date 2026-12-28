import CaromHub
import CaromProtocol
import CaromStore
import CaromSync
import Foundation
@testable import Carom
import CaromDesktop

func devId(_ c: Character) -> String { "dev_" + String(repeating: c, count: 22) }

let macId = devId("M")
let phoneA = devId("A")
let phoneB = devId("B")
let laptopC = devId("C")

func record(_ id: String, _ name: String, kind: DeviceKind, receive: [String: ReceiveRule]? = nil) -> DeviceRecord {
    let caps: [String] = switch kind {
    case .phone: [MessageType.clipboardSet.rawValue, MessageType.notificationDismiss.rawValue]
    case .desktop: Routing.desktopCaps
    case .cli: [MessageType.clipboardSet.rawValue]
    }
    return DeviceRecord(id: id, name: name, kind: kind, platform: kind == .phone ? "android" : "macos",
                        appVersion: "1.0.0", signPub: "", kxPub: "", caps: caps,
                        receive: receive ?? Routing.defaultReceive(kind), updated: 1)
}

func entry(_ record: DeviceRecord) -> DirectoryEntry { DirectoryEntry(record: record, kv: 1) }

/// A phone whose record advertises `notification.action@1` (actions from this Mac).
func actionPhone(_ id: String, _ name: String) -> DeviceRecord {
    var r = record(id, name, kind: .phone)
    r.caps.append(MessageType.notificationAction.rawValue)
    return r
}

/// In-memory `SyncService` that records what the app asks for.
actor FakeSync: SyncService {
    struct Sent: Equatable {
        var type: MessageType
        var body: JSONObject
        var replyTo: String?
        var only: Set<String>?
    }

    var isConfigured = true
    var deviceId: String? = macId
    var deviceName = "Test Mac"
    var hubURL: String? = "https://carom-hub.example.workers.dev"
    var directory: [DirectoryEntry] = []
    var settings: [String: JSON] = [:]
    var receiveRules: [String: ReceiveRule] = Routing.defaultReceive(.desktop)

    var sent: [Sent] = []
    var sendOutcome: SendOutcome = .sent(seq: 1, duplicate: false)
    var stopRealtimeCalls = 0
    var wiped = false
    var revoked: [String] = []
    var invite = Invite(pairId: "pair-1", uri: "carom://pair?v=1", expiresAt: Int.max)
    var polledCandidate: Candidate?
    var approved: [String] = []
    var rejected: [String] = []
    var cancelled: [String] = []
    var setupURIs: [String] = []
    /// Blob plaintexts by id, and the ids that were asked for.
    var blobs: [String: Data] = [:]
    var fetchedBlobs: [String] = []

    init(directory: [DirectoryEntry] = [], settings: [String: JSON] = [:], configured: Bool = true) {
        self.directory = directory
        self.settings = settings
        isConfigured = configured
        if !configured {
            deviceId = nil
            hubURL = nil
        }
    }

    func set(directory: [DirectoryEntry]) { self.directory = directory }
    func set(outcome: SendOutcome) { sendOutcome = outcome }
    func set(candidate: Candidate?) { polledCandidate = candidate }
    func set(configured: Bool) { isConfigured = configured }

    /// When set, `load()` throws it, like `SyncEngine` with unreadable keys.
    var loadProblem: StoredIdentityProblem?
    /// Whether `wipe()` can remove the keys (a locked keychain can't).
    var wipeClearsProblem = true
    func set(loadProblem: StoredIdentityProblem?) { self.loadProblem = loadProblem }
    func set(wipeClearsProblem: Bool) { self.wipeClearsProblem = wipeClearsProblem }

    func load() async throws -> Bool {
        if let loadProblem { throw SyncError.storedIdentity(loadProblem) }
        return isConfigured
    }
    func setSetting(_ key: String, _ value: JSON?) async { settings[key] = value }
    func setHandler(_ handler: (any SyncHandler)?) async {}

    func setup(uri: String) async throws { setupURIs.append(uri) }
    func beginJoinReturningFingerprint(uri: String) async throws -> String { "ABCDEFGH" }
    func completeJoin() async throws {}

    func makeInvite() async throws -> Invite { invite }
    func pollCandidate(pairId: String) async throws -> Candidate? { polledCandidate }
    func approvePairing(pairId: String) async throws { approved.append(pairId) }
    func rejectPairing(pairId: String) async throws { rejected.append(pairId) }
    func cancelPairing(pairId: String) async { cancelled.append(pairId) }

    func refreshDirectory() async throws {}
    struct PublishFailed: Error {}
    /// Like `SyncEngine` when publishing fails: the value is saved, then the call throws.
    var publishFails = false
    func set(publishFails: Bool) { self.publishFails = publishFails }

    func rename(_ name: String) async throws {
        deviceName = name
        if publishFails { throw PublishFailed() }
    }
    func setReceiveRule(_ rule: ReceiveRule?, for type: MessageType) async throws {
        receiveRules[type.rawValue] = rule
        if publishFails { throw PublishFailed() }
    }

    func send<B: MessageBody>(_ body: B, replyTo: String?, only: Set<String>?) async throws -> SendOutcome {
        sent.append(Sent(type: B.type, body: body.json, replyTo: replyTo, only: only))
        return sendOutcome
    }

    var actionIds = 0
    func sendReturningMsgId<B: MessageBody>(_ body: B, replyTo: String?, only: Set<String>?) async throws
        -> (msgId: String?, outcome: SendOutcome)
    {
        let outcome = try await send(body, replyTo: replyTo, only: only)
        actionIds += 1
        return ("act-\(actionIds)", outcome)
    }

    func flushOutbox() async -> [SendOutcome] { [] }
    var flushStateCalls = 0
    func flushState() async { flushStateCalls += 1 }
    func openRealtime() async -> HubSocket? { nil }
    nonisolated let realtime = AsyncStream.makeStream(of: RealtimeState.self)
    nonisolated func realtimeStates() -> AsyncStream<RealtimeState> { realtime.stream }
    func stopRealtime() async { stopRealtimeCalls += 1 }
    func fetchBlob(_ ref: BlobRef) async -> Data? {
        fetchedBlobs.append(ref.id)
        return blobs[ref.id]
    }
    func revoke(deviceId: String) async throws { revoked.append(deviceId) }
    func wipe() async -> Bool {
        wiped = true
        if wipeClearsProblem { loadProblem = nil }
        isConfigured = false
        deviceId = nil
        settings = [:]
        return wipeClearsProblem
    }
}

@MainActor
final class FakePresenter: NotificationPresenting {
    var onAction: ((NativeNotificationEvent) -> Void)?
    var presented: [(PresentedNotification, Bool)] = []
    var withdrawn: [(String, String)] = []
    var withdrawnAll: [String] = []
    var authorization = true
    var notices: [(title: String, body: String, identifier: String)] = []

    var state: Bool?
    func requestAuthorization() async -> Bool {
        state = authorization
        return authorization
    }
    /// Holds the next `authorizationState()` until `releaseState()`, keeping the value it read.
    var holdsState = false
    private var held: CheckedContinuation<Void, Never>?
    func releaseState() {
        held?.resume()
        held = nil
    }
    func authorizationState() async -> Bool? {
        let value = state
        if holdsState {
            holdsState = false
            await withCheckedContinuation { held = $0 }
        }
        return value
    }
    func present(_ notification: PresentedNotification, showPhoneName: Bool) async {
        presented.append((notification, showPhoneName))
    }
    func notify(title: String, body: String, identifier: String) async {
        notices.append((title, body, identifier))
    }
    func withdraw(phoneId: String, key: String) { withdrawn.append((phoneId, key)) }
    func withdrawAll(phoneId: String) { withdrawnAll.append(phoneId) }
}

@MainActor
final class FakeClipboard: ClipboardWatching {
    var onCopy: ((ClipboardItem) -> Void)?
    var accessBehavior: PasteboardAccess = .alwaysAllow
    var running = false
    var written: [ClipboardItem] = []
    var current: ClipboardItem?
    var onTooLarge: ((Int) -> Void)?
    /// Makes `read()` report this many bytes of text, over the limit.
    var oversized: Int?
    var reads = 0
    /// Bumped by every write, like `NSPasteboard.changeCount`. Tests bump it to fake a copy.
    var changeCount = 0
    var clears = 0

    func start() { running = true }
    func stop() { running = false }
    func write(text: String, sensitive: Bool) {
        written.append(ClipboardItem(text: text, sensitive: sensitive))
        changeCount += 1
    }
    func clear(ifChangeCount count: Int) -> Bool {
        guard count == changeCount else { return false }
        clears += 1
        return true
    }
    func read() -> ClipboardRead {
        reads += 1
        if let oversized { return .tooLarge(bytes: oversized) }
        return current.map(ClipboardRead.item) ?? .empty
    }
}

@MainActor
final class FakeHotkey: HotkeyRegistering {
    var handler: (@MainActor () -> Void)?
    var unregisterCalls = 0
    var fail = false

    struct Taken: Error {}

    func register(keyCode: UInt32, modifiers: UInt32, handler: @escaping @MainActor () -> Void) throws {
        if fail { throw Taken() }
        self.handler = handler
    }
    func unregister() {
        unregisterCalls += 1
        handler = nil
    }
}

@MainActor
final class FakeChipHost: LiveChipHost {
    /// "show text:5 min", "show progress:0.5", "hide".
    var calls: [String] = []
    func show(_ content: LiveChipContent) {
        switch content {
        case .text(let t): calls.append("show text:\(t)")
        case .progress(let f): calls.append("show progress:\(f)")
        }
    }
    func hide() { calls.append("hide") }
}

@MainActor
final class FakeLoginItem: LoginItemControlling {
    var isEnabled = false
    var requiresApproval = false
    /// Simulates SMAppService registering but waiting for the user's approval.
    var needsApproval = false
    func setEnabled(_ enabled: Bool) throws {
        if enabled, needsApproval {
            requiresApproval = true
            return
        }
        isEnabled = enabled
    }
}

@MainActor
final class FakePanel: CardPanelHosting {
    var shows = 0
    var hides = 0
    var replyModes: [Bool] = []
    var alerts = 0
    func bind(_ coordinator: NotificationCoordinator) {}
    func show() { shows += 1 }
    func hide() { hides += 1 }
    func setReplyMode(_ on: Bool) { replyModes.append(on) }
    func alert(announcement: String, sound: Bool) { alerts += 1 }
}

@MainActor
final class FakeFocus: FocusStatusProviding {
    var isFocused = false
    var authorizationRequests = 0
    func requestAuthorization() async { authorizationRequests += 1 }
}

/// A model wired to fakes, plus handles to inspect them.
@MainActor
struct Harness {
    let model: AppModel
    let sync: FakeSync
    let presenter = FakePresenter()
    let clipboard = FakeClipboard()
    let hotkey = FakeHotkey()
    let loginItem = FakeLoginItem()
    let panel = FakePanel()
    let focus = FakeFocus()
    let chipHost = FakeChipHost()
    let clock: TestClock

    init(directory: [DirectoryEntry] = [entry(record(phoneA, "Pixel", kind: .phone))],
         access: PasteboardAccess = .alwaysAllow, onboarded: Bool = true, configured: Bool = true,
         keyRetryDelays: [Duration] = [], readsFocus: Bool = false) {
        var prefs = Preferences()
        prefs.onboardingComplete = onboarded
        var settings: [String: JSON] = [:]
        if let json = prefs.json { settings[Preferences.settingsKey] = json }
        sync = FakeSync(directory: configured ? directory : [], settings: settings, configured: configured)
        clipboard.accessBehavior = access
        let clock = TestClock()
        self.clock = clock
        var options = AppModel.Options()
        options.systemHooks = false
        options.readsFocus = readsFocus
        options.unreachableAfter = .milliseconds(50)
        options.pairingPollInterval = .milliseconds(20)
        options.outboxInterval = .seconds(3600)
        options.codeClearDelay = .milliseconds(40)
        options.lateSummaryDelay = .milliseconds(30)
        options.now = { clock.now }
        options.keyRetryDelays = keyRetryDelays
        model = AppModel(sync: sync,
                         desktop: DesktopServices(presenter: presenter, clipboard: clipboard, hotkey: hotkey,
                                                  loginItem: loginItem, panel: panel, focus: focus,
                                                  liveChipHost: chipHost),
                         options: options)
    }

    func start() async {
        await model.start()
        await settle()
    }
}

@MainActor
final class TestClock {
    var now = Date(timeIntervalSince1970: 1_800_000_000)
    func advance(_ seconds: TimeInterval) { now = now.addingTimeInterval(seconds) }
}

/// Lets spawned tasks (preference saves, sends) run.
@MainActor
func settle() async {
    for _ in 0..<20 { await Task.yield() }
}
