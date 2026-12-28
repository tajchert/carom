import CaromHub
import CaromSync
import Foundation

/// User-facing sentences (docs/CLIENTS.md UX rules: short, plain, name the cause and the fix).
enum UserMessages {
    static let tokenRejected = "Your Hub refused the request because this device was removed. Pair again to continue."
    static let revoked = "This Mac was removed from your devices. Set it up again to continue."
    static let hubUnreachable = "Can't reach your Hub. Carom keeps trying in the background."
    static let notificationsOff = "Notifications are off for Carom."
    static let pairingRejected = "A device tried to join but failed the security check. It was turned away."
    static let nothingToSend = "There's no text on the clipboard to send."
    static let clipboardTooLarge = "Too large to send (60 KB limit)"
    static let noClipboardTargets = "No device takes clipboard items from this Mac. Check Settings › Clipboard."
    static let textTooLarge = "This text is too large to send. The limit is about 60 KB."
    static let queued = "You're offline. Carom will send it when the Hub is reachable."
    static let notURI = "That isn't a Carom code. Copy the whole carom:// link and try again."
    static let noQRInImage = "No Carom QR code was found in that image."
    static let keysStillUnavailable = "Carom still can't read its keys. Make sure your Mac is unlocked and allow Carom access to its Keychain items."
    static let setupTokenSpent = "This setup link was used up when the Hub's last device left. Run carom-hub reset on the Hub, then use the new link it prints."
    static let keysResetFailed = "Carom couldn't remove its keys. Unlock your Mac and try again."
    static let keysDeleteRefused = "The Keychain refused to delete Carom's keys. Unlock your Mac and try again, or delete the items named \"com.mtajchert.carom.mac.secrets\" in Keychain Access, then choose Reset."
    static func keysUnavailable(_ problem: StoredIdentityProblem) -> String {
        switch problem {
        case .keysUnreadable:
            "Carom couldn't read this Mac's keys from the Keychain. This happens when access was denied after an update or the keychain is locked."
        case .stateUnreadable:
            "Carom found this Mac's keys but couldn't read its settings file."
        case .stateMissing:
            "Carom found keys from an earlier setup but not the settings that go with them."
        }
    }
    static let alreadyConnected = "Carom is already connected to a Hub."
    static let contentHiddenOnPhone = "Content hidden on your phone."
    static let loginItemFailed = "Couldn't change the login item. Check System Settings › General › Login Items."
    static let loginItemNeedsApproval = "Allow Carom in System Settings › General › Login Items to open it at login."

    /// The summary for a burst of late notifications (four or more, so always plural).
    static func awayNotifications(_ count: Int) -> String { "\(count) notifications while you were away" }

    /// `skewMs` is hub time minus local time: negative when this Mac's clock is ahead.
    static func clockOff(skewMs: Int) -> String {
        let minutes = max(1, Int((Double(abs(skewMs)) / 60_000).rounded()))
        let unit = minutes == 1 ? "minute" : "minutes"
        let direction = skewMs < 0 ? "ahead" : "behind"
        return "This Mac's clock is \(direction) by about \(minutes) \(unit). Carom can't deliver messages until it's "
            + "fixed. Turn on automatic date and time."
    }

    static func removed(name: String, by: String?) -> String {
        if let by { return by == name ? "\(name) left your devices." : "\(by) removed \(name)." }
        return "\(name) was removed without a key change (no rekey)."
    }

    static func sendDropped(code: String) -> String {
        "Your Hub refused a message (\(code)). It was not delivered."
    }

    /// Desktop to phone messages are pull-only (SPEC §9), so a send whose recipients are all
    /// phones says when it arrives.
    static func sent(to names: [String], onlyPhones: Bool = false) -> String {
        let base = switch names.count {
        case 0: "Sent."
        case 1: "Sent to \(names[0])."
        default: "Sent to \(names.count) devices."
        }
        guard onlyPhones, !names.isEmpty else { return base }
        return base + (names.count == 1 ? " It arrives when Carom is opened on your phone."
                                        : " It arrives when Carom is opened on those phones.")
    }

    /// The hint next to "Send To" in Settings: what phone recipients mean.
    static func arrivesWhenOpened(on phones: [String]) -> String {
        "Arrives when Carom is opened on \(phones.formatted(.list(type: .or, width: .standard)))."
    }

    /// Explains a failed onboarding, pairing or settings action.
    static func describe(_ error: any Error) -> String {
        if let e = error as? SyncError {
            switch e {
            case .invalidURI: return notURI
            case .alreadyConfigured: return "This Mac is already set up."
            case .notConfigured: return "This Mac isn't set up yet."
            case .credentialsMismatch, .welcomeInvalid:
                return "The pairing couldn't be verified. Show a new code on your other device and try again."
            case .unknownPairing, .pairingExpired: return "The pairing code expired. Show a new code and try again."
            case .pairingRejected: return "The other device declined. Show a new code and try again."
            case .payloadTooLarge: return textTooLarge
            case .rekeyFailed: return "Couldn't rotate the group key. Check your connection and try again."
            case .store: return "Carom couldn't save its keys in the Keychain."
            case .storedIdentity: return "This Mac still has keys from an earlier setup. Try again or reset them first."
            }
        }
        if let e = error as? HubError {
            switch e {
            case .transport: return "Can't reach the Hub. Check the address and your connection."
            case .invalidResponse: return "The Hub sent an answer Carom doesn't understand. Update the Hub and try again."
            case .missingToken: return "This Mac isn't set up yet."
            case .api(let api):
                switch api.status {
                case 401: return tokenRejected
                case 403: return "The Hub refused the setup token. Use the code printed by your latest deploy."
                case 404, 410: return "This code was already used or has expired. Show a new one."
                case 409 where api.setupTokenSpent: return setupTokenSpent
                case 409: return "This Hub is already set up. Join from a device that's already paired."
                case 429: return "Too many attempts. Wait a while and try again."
                case 503: return "The Hub isn't ready. Check its SETUP_TOKEN secret and deploy again."
                default: return "The Hub couldn't complete the request (\(api.code.rawValue)). Try again."
                }
            }
        }
        return "Something went wrong. Try again."
    }
}
