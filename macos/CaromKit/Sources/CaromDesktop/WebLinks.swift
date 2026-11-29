import CaromProtocol
import Foundation

/// The web page a click on a phone notification opens, for a few apps with a full web client.
///
/// Android keeps a notification's tap target sealed, but the notification key (`user|pkg|id|tag|uid`)
/// carries the app's tag. Instagram and Messenger put the thread id there, so their DMs open the
/// thread. Everything else opens the app's general page (the inbox, the notifications list).
public enum WebLinks {
    /// - Parameters:
    ///   - key: the Android notification key, which holds the tag.
    ///   - channelId: Messenger builds (also repackaged ones) use `messenger_orca_…` channels.
    ///   - isMessage: a direct message (`category` `msg` or the messaging template).
    public static func url(appId: String, key: String = "", channelId: String? = nil, isMessage: Bool) -> URL? {
        let link: String?
        if isMessenger(appId: appId, channelId: channelId) {
            link = messengerThread(key) ?? "https://www.facebook.com/messages/"
        } else {
            switch appId {
            case "com.instagram.android", "com.instagram.lite":
                link = instagramThread(key)
                    ?? (isMessage ? "https://www.instagram.com/direct/inbox/" : "https://www.instagram.com/")
            case "com.facebook.katana", "com.facebook.lite":
                link = isMessage ? "https://www.facebook.com/messages/" : "https://www.facebook.com/notifications"
            case "com.twitter.android":
                link = isMessage ? "https://x.com/messages" : "https://x.com/notifications"
            default:
                link = nil
            }
        }
        return link.flatMap(URL.init(string:))
    }

    public static func isMessage(category: String?, template: String?) -> Bool {
        category == "msg" || template == "messaging"
    }

    static func isMessenger(appId: String, channelId: String?) -> Bool {
        ["com.facebook.orca", "com.facebook.mlite", "dev.local.mymess"].contains(appId)
            || channelId?.hasPrefix("messenger_orca") == true
    }

    /// Tag `direct|<user>;thread_id:<thread>`.
    static func instagramThread(_ key: String) -> String? {
        firstDigits(after: "thread_id:", in: key).map { "https://www.instagram.com/direct/t/\($0)/" }
    }

    /// Tag `GROUP:<thread>`, or `ADVANCED_CRYPTO_ONE_TO_ONE:<thread>` for an end-to-end encrypted chat.
    static func messengerThread(_ key: String) -> String? {
        if let id = firstDigits(after: "|ADVANCED_CRYPTO_ONE_TO_ONE:", in: key) {
            return "https://www.facebook.com/messages/e2ee/t/\(id)"
        }
        if let id = firstDigits(after: "|GROUP:", in: key) {
            return "https://www.facebook.com/messages/t/\(id)"
        }
        return nil
    }

    /// The digits right after `marker`, only when there is at least one.
    private static func firstDigits(after marker: String, in key: String) -> String? {
        guard let range = key.range(of: marker) else { return nil }
        let digits = key[range.upperBound...].prefix { $0.isASCII && $0.isNumber }
        return digits.isEmpty ? nil : String(digits)
    }
}

extension NotificationPosted {
    public var webLink: URL? {
        WebLinks.url(appId: app.id, key: key, channelId: channel?.id,
                     isMessage: WebLinks.isMessage(category: category, template: template))
    }
}
