import CaromProtocol
import Foundation
import Testing
import UserNotifications

@testable import CaromDesktop

@MainActor
@Suite struct WebLinksTests {
    @Test func coreAppsMapToTheirWebPages() {
        func link(_ app: String, message: Bool) -> String? {
            WebLinks.url(appId: app, isMessage: message)?.absoluteString
        }
        #expect(link("com.instagram.android", message: true) == "https://www.instagram.com/direct/inbox/")
        #expect(link("com.instagram.android", message: false) == "https://www.instagram.com/")
        #expect(link("com.facebook.orca", message: true) == "https://www.facebook.com/messages/")
        #expect(link("com.facebook.katana", message: false) == "https://www.facebook.com/notifications")
        #expect(link("com.twitter.android", message: true) == "https://x.com/messages")
        #expect(link("com.twitter.android", message: false) == "https://x.com/notifications")
        #expect(link("com.chat", message: true) == nil)
    }

    @Test func instagramDMOpensTheThreadFromTheKeyTag() {
        let key = "0|com.instagram.android|64278|direct|1234567;thread_id:340282366841710300949128|10234"
        #expect(WebLinks.url(appId: "com.instagram.android", key: key, isMessage: true)?.absoluteString
                == "https://www.instagram.com/direct/t/340282366841710300949128/")
        #expect(WebLinks.url(appId: "com.instagram.android", key: "0|com.instagram.android|1|direct|9;thread_id:|1",
                             isMessage: true)?.absoluteString == "https://www.instagram.com/direct/inbox/")
    }

    @Test func messengerOpensTheThreadFromTheKeyTag() {
        func link(_ app: String, _ tag: String, channel: String? = nil) -> String? {
            WebLinks.url(appId: app, key: "0|\(app)|10000|\(tag)|10321", channelId: channel, isMessage: true)?
                .absoluteString
        }
        #expect(link("dev.local.mymess", "GROUP:1642224995877131") == "https://www.facebook.com/messages/t/1642224995877131")
        #expect(link("com.facebook.orca", "ADVANCED_CRYPTO_ONE_TO_ONE:987654321")
                == "https://www.facebook.com/messages/e2ee/t/987654321")
        #expect(link("com.facebook.orca", "ONE_TO_ONE:1:2") == "https://www.facebook.com/messages/")
        #expect(link("com.example.messenger", "GROUP:42", channel: "messenger_orca_050_direct")
                == "https://www.facebook.com/messages/t/42")
        #expect(link("com.example.other", "GROUP:42") == nil)
    }

    @Test func messageIsTheMsgCategoryOrTheMessagingTemplate() {
        #expect(WebLinks.isMessage(category: "msg", template: nil))
        #expect(WebLinks.isMessage(category: nil, template: "messaging"))
        #expect(!WebLinks.isMessage(category: "social", template: "standard"))
    }

    @Test func nativeClickOpensOnlyAnHttpsLink() {
        let info = ["webLink": "https://x.com/notifications"]
        let r = NotificationPresenter.resolve(actionId: UNNotificationDefaultActionIdentifier, info: info)
        #expect(r?.action == .openWeb(URL(string: "https://x.com/notifications")!))
        #expect(NotificationPresenter.resolve(actionId: UNNotificationDefaultActionIdentifier,
                                              info: ["webLink": "file:///etc/hosts"]) == nil)
        #expect(NotificationPresenter.resolve(actionId: UNNotificationDefaultActionIdentifier, info: [:]) == nil)
    }

    @Test func nativeContentCarriesTheLink() {
        var n = PresentedNotification(phoneId: "p", phoneName: "Pixel", appId: "com.twitter.android", appName: "X",
                                      title: nil, text: "hi", key: "k", msgId: "m")
        #expect(NotificationContentSpec.make(n, showPhoneName: false).userInfo["webLink"] == nil)
        n.webLink = URL(string: "https://x.com/notifications")
        #expect(NotificationContentSpec.make(n, showPhoneName: false).userInfo["webLink"] == "https://x.com/notifications")
    }

    @Test func cardClickOpensThePageAndTakesTheCardOffThePanel() async {
        let (c, native, _, _) = makeCoordinator(timers: CoordinatorTimers())
        var opened: [URL] = []
        c.openURL = { opened.append($0) }
        await c.posted(Fixture.card(Fixture.posted(app: "com.facebook.katana", appName: "Facebook")))
        #expect(native.presented.last?.notification.webLink?.absoluteString == "https://www.facebook.com/notifications")
        #expect(c.perform(.openWeb, on: Fixture.id("k1")))
        #expect(opened.map(\.absoluteString) == ["https://www.facebook.com/notifications"])
        #expect(!c.onPanel.contains(Fixture.id("k1")))
    }

    @Test func cardWithoutALinkOpensNothing() async {
        let (c, _, _, _) = makeCoordinator(timers: CoordinatorTimers())
        var opened: [URL] = []
        c.openURL = { opened.append($0) }
        await c.posted(Fixture.card(Fixture.posted()))
        c.perform(.openWeb, on: Fixture.id("k1"))
        #expect(opened.isEmpty)
    }
}
