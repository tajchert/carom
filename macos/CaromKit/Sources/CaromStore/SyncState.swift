import CaromProtocol
import Foundation
import os

/// A trusted directory member (SPEC §5.3) with the Hub's metadata.
public struct DirectoryEntry: Sendable, Equatable, Codable {
    public var record: DeviceRecord
    /// The key version the record was sealed under.
    public var kv: Int
    public var createdAt: Int?
    public var lastSeen: Int?

    public init(record: DeviceRecord, kv: Int, createdAt: Int? = nil, lastSeen: Int? = nil) {
        self.record = record
        self.kv = kv
        self.createdAt = createdAt
        self.lastSeen = lastSeen
    }
}

/// A sealed message waiting for `POST /v1/messages`. Only the envelope is stored, never the
/// plaintext: a re-seal after `409 inactive` decrypts our own envelope with the group key.
public struct OutboxItem: Sendable, Equatable, Codable {
    public var envelope: Envelope
    public var createdAt: Int
    public var attempts: Int
    public var nextAttemptAt: Int
    /// The notification key of a `notification.posted@1`, kept for the dismiss key check
    /// (SPEC §3.3 rule 7). Not content: the phone's notification key.
    public var notificationKey: String?
    /// The message type, kept for the action_result check (SPEC §3.5). Not content.
    public var messageType: String?
    /// The `session` of a `media.state@1`, kept for the media.command check (SPEC §3.5).
    public var mediaSession: String?

    public init(envelope: Envelope, createdAt: Int, attempts: Int = 0, nextAttemptAt: Int,
                notificationKey: String? = nil, messageType: String? = nil, mediaSession: String? = nil) {
        self.envelope = envelope
        self.createdAt = createdAt
        self.attempts = attempts
        self.nextAttemptAt = nextAttemptAt
        self.notificationKey = notificationKey
        self.messageType = messageType
        self.mediaSession = mediaSession
    }

    public var expiresAt: Int { createdAt + envelope.ttlS * 1000 }
}

/// Recipients or sender of a message, kept for the reply rules (SPEC §3.3 rule 7, §5.2).
public struct MessageRef: Sendable, Equatable, Codable {
    public var peers: [String]
    public var expiresAt: Int
    /// For a `notification.posted@1` we sent: its key (SPEC §3.3 rule 7, dismiss key check).
    public var key: String?
    /// For a message we sent: its type (SPEC §3.5: an action_result must reply to an action).
    public var type: String?
    /// For a `media.state@1` we sent: its session (SPEC §3.5: a media.command must match it).
    public var session: String?

    public init(peers: [String], expiresAt: Int, key: String? = nil, type: String? = nil, session: String? = nil) {
        self.peers = peers
        self.expiresAt = expiresAt
        self.key = key
        self.type = type
        self.session = session
    }
}

/// A device's `sign_pub` as last trusted, and the newest key version it was a member under.
public struct CachedSigner: Sendable, Equatable, Codable {
    public var signPub: String
    public var kv: Int

    public init(signPub: String, kv: Int) {
        self.signPub = signPub
        self.kv = kv
    }
}

/// A device that left the Hub's listing and has not been explained by a rekey yet.
public struct PendingRemoval: Sendable, Equatable, Codable {
    public var name: String
    public var since: Int

    public init(name: String, since: Int) {
        self.name = name
        self.since = since
    }
}

/// What the record the Hub holds for this device says, apart from its timestamp. When it differs
/// from the current settings or key, the record has to be published again.
public struct PublishedRecord: Sendable, Equatable, Codable {
    public var kv: Int
    public var name: String
    public var receive: [String: ReceiveRule]
    public var caps: [String]

    public init(kv: Int, name: String, receive: [String: ReceiveRule], caps: [String]) {
        self.kv = kv
        self.name = name
        self.receive = receive
        self.caps = caps
    }
}

/// Everything non-secret the sync engine persists (Application Support, excluded from backup).
public struct SyncState: Sendable, Equatable, Codable {
    public var hubURL: String?
    public var deviceId: String?
    public var deviceName: String = ""
    /// `receive` rules this device publishes; nil means the defaults for its kind.
    public var receive: [String: ReceiveRule]?
    /// `updated` of the last record we published.
    public var recordUpdated: Int = 0
    /// Trusted members by id, excluding this device.
    public var directory: [String: DirectoryEntry] = [:]
    /// Ids listed by the Hub at the last refresh (trusted or not).
    public var listedIds: [String] = []
    /// Highest accepted `updated` per id (rollback protection).
    public var lastUpdated: [String: Int] = [:]
    /// Ids boxed in each keyring version: the members that remained after that rekey.
    public var rekeyMembers: [Int: [String]] = [:]
    /// Who issued each keyring version.
    public var rekeyBy: [Int: String] = [:]
    /// Seen msg_ids → forget-after time (7 days plus skew).
    public var seen: [String: Int] = [:]
    /// msg_id of messages we sent → their `to`.
    public var sent: [String: MessageRef] = [:]
    /// msg_id of messages we received → `[from]`, so replies go to the original sender.
    public var received: [String: MessageRef] = [:]
    public var outbox: [OutboxItem] = []
    public var lastClipboardTs: Int?
    /// The last msg_id issued, so ids stay monotonic across restarts.
    public var lastMsgId: String?
    public var pendingRemovals: [String: PendingRemoval] = [:]
    /// App settings the kit does not interpret (filters, toggles).
    public var settings: [String: JSON] = [:]
    /// b64 `sign_pub` of every device that was ever a trusted member, kept after it leaves the
    /// directory. SPEC §5.5 step 1: a device that missed keyring versions may use its cached
    /// directory to verify a version written by a device that has since been revoked.
    public var signPubCache: [String: CachedSigner] = [:]
    /// Whether the V2 types were added to `receive` once (a device that wrote its rules before V2
    /// has none of them). After that, removing one is the user's choice.
    public var receiveV2Merged = false
    /// The last record the Hub accepted from us. Nil (state from an older build) republishes once.
    public var publishedRecord: PublishedRecord?

    /// Devices we removed whose rekey has not landed yet: they may still hold the current key.
    public var pendingRekey: Set<String> = []

    public init() {}

    private enum CodingKeys: String, CodingKey {
        case hubURL, deviceId, deviceName, receive, recordUpdated, directory, listedIds, lastUpdated, rekeyMembers,
             rekeyBy, seen, sent, received, outbox, lastClipboardTs, lastMsgId, pendingRemovals, settings,
             signPubCache, receiveV2Merged, publishedRecord, pendingRekey
    }

    /// Every field is optional on disk, so state written by an older build still loads.
    public init(from decoder: any Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        hubURL = try c.decodeIfPresent(String.self, forKey: .hubURL)
        deviceId = try c.decodeIfPresent(String.self, forKey: .deviceId)
        deviceName = try c.decodeIfPresent(String.self, forKey: .deviceName) ?? ""
        receive = try c.decodeIfPresent([String: ReceiveRule].self, forKey: .receive)
        recordUpdated = try c.decodeIfPresent(Int.self, forKey: .recordUpdated) ?? 0
        directory = try c.decodeIfPresent([String: DirectoryEntry].self, forKey: .directory) ?? [:]
        listedIds = try c.decodeIfPresent([String].self, forKey: .listedIds) ?? []
        lastUpdated = try c.decodeIfPresent([String: Int].self, forKey: .lastUpdated) ?? [:]
        rekeyMembers = try c.decodeIfPresent([Int: [String]].self, forKey: .rekeyMembers) ?? [:]
        rekeyBy = try c.decodeIfPresent([Int: String].self, forKey: .rekeyBy) ?? [:]
        seen = try c.decodeIfPresent([String: Int].self, forKey: .seen) ?? [:]
        sent = try c.decodeIfPresent([String: MessageRef].self, forKey: .sent) ?? [:]
        received = try c.decodeIfPresent([String: MessageRef].self, forKey: .received) ?? [:]
        outbox = try c.decodeIfPresent([OutboxItem].self, forKey: .outbox) ?? []
        lastClipboardTs = try c.decodeIfPresent(Int.self, forKey: .lastClipboardTs)
        lastMsgId = try c.decodeIfPresent(String.self, forKey: .lastMsgId)
        pendingRemovals = try c.decodeIfPresent([String: PendingRemoval].self, forKey: .pendingRemovals) ?? [:]
        settings = try c.decodeIfPresent([String: JSON].self, forKey: .settings) ?? [:]
        signPubCache = try c.decodeIfPresent([String: CachedSigner].self, forKey: .signPubCache) ?? [:]
        receiveV2Merged = try c.decodeIfPresent(Bool.self, forKey: .receiveV2Merged) ?? false
        publishedRecord = try c.decodeIfPresent(PublishedRecord.self, forKey: .publishedRecord)
        pendingRekey = try c.decodeIfPresent(Set<String>.self, forKey: .pendingRekey) ?? []
    }

    /// Drops expired seen ids and message references.
    public mutating func prune(now: Int) {
        seen = seen.filter { $0.value > now }
        sent = sent.filter { $0.value.expiresAt > now }
        received = received.filter { $0.value.expiresAt > now }
        outbox.removeAll { $0.expiresAt <= now }
    }
}

/// Persistence for `SyncState`.
public protocol StateStore: Sendable {
    func load() throws -> SyncState?
    func save(_ state: SyncState) throws
    func wipe() throws
}

/// In-memory test double.
public final class InMemoryStateStore: StateStore {
    private let value = OSAllocatedUnfairLock<SyncState?>(initialState: nil)
    public init(_ initial: SyncState? = nil) { value.withLock { $0 = initial } }
    public func load() -> SyncState? { value.withLock { $0 } }
    public func save(_ state: SyncState) { value.withLock { $0 = state } }
    public func wipe() { value.withLock { $0 = nil } }
}

/// One JSON file, written atomically, excluded from backups.
public struct JSONFileStateStore: StateStore {
    public let url: URL

    public init(url: URL) { self.url = url }

    /// `~/Library/Application Support/<appFolder>/state.json` (inside the container for a
    /// sandboxed app).
    public static func applicationSupport(appFolder: String = "Carom") throws -> JSONFileStateStore {
        let base = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                               appropriateFor: nil, create: true)
        return JSONFileStateStore(url: base.appendingPathComponent(appFolder).appendingPathComponent("state.json"))
    }

    public func load() throws -> SyncState? {
        guard FileManager.default.fileExists(atPath: url.path) else { return nil }
        return try JSONDecoder().decode(SyncState.self, from: Data(contentsOf: url))
    }

    public func save(_ state: SyncState) throws {
        let dir = url.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        var dirURL = dir
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? dirURL.setResourceValues(values)
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        try encoder.encode(state).write(to: url, options: [.atomic])
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
    }

    public func wipe() throws {
        if FileManager.default.fileExists(atPath: url.path) { try FileManager.default.removeItem(at: url) }
    }
}
