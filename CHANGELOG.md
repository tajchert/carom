# Changelog

All notable changes to Carom are listed here. Versions apply to the whole project: the Android app,
the Mac app and the Hub are released together under one `vX.Y.Z` tag.

## [1.3.0] - 2026-12-28

Fixes and polish from a review of the whole project. The Hub API and message formats are
unchanged, so these versions work with 1.2.1.

### 💻 Mac app

- **The menu-bar icon tells the truth.** It looks live only while connected; connecting, asleep
  and offline no longer look connected, and unreadable keys show the attention icon.
- **Add a phone and open at login.** The menu offers **Add a Phone** when none is paired, and the
  last setup step offers **Open Carom at login**.
- **Problems are visible.** A denied notification permission shows in the menu, waking without a
  network says so, and copied text that is too large to send is reported as such.
- **Unpairing starts over cleanly.** Once the keys are erased, setup returns to Welcome.
- **Clearer wording.** Pause is **Pause Carom** everywhere, and Carom no longer asks for Focus
  access or claims to respect Focus in builds that can't read it.
- **No lost messages.** A message that arrives while a key or device refresh fails is held and
  retried instead of dropped.
- **Removing a device finishes.** A failed key change is retried, a just-paired device is not left
  out of the new key, and a failed name or setting change is published again.
- **Sends catch up.** Queued items go out as soon as the connection is back, each only once.
- **Smaller fixes.** Notification rows work with VoiceOver, QR images are read without freezing
  the window, the code-access beacon restarts after a Bluetooth reset, a reset removes every
  Keychain item, and the app wakes less often when idle.

### 📱 Android app

- **Results show where you are.** Messages in Settings and Devices appear at the bottom of the
  screen instead of at the top of a long page, and Devices shows when it is loading or busy.
- **Problems are visible.** Adding a device says when the Hub can't be reached, and a clipboard
  that can't be sent is reported instead of crashing the app.
- **Settings without a Hub offer setup** instead of switches that do nothing.
- **Skipped notifications stay skipped.** With **Only when screen is locked or off**, ones skipped
  while you used the phone are no longer sent after a restart.
- **Leaving the Hub completes.** A phone whose earlier attempt stopped halfway no longer stays
  paired with a dead key.
- **Fewer interruptions.** A failed fetch or media update no longer stops forwarding, a send cut
  off by a listener restart is finished, and rotating the phone no longer cancels or repeats a
  clipboard send.
- **Smaller fixes.** "Last sync" and "Last seen" times stay current, receive rules have plain names
  and larger touch targets, the keyboard no longer covers the setup code, and warnings on Home
  take less space.

### ☁️ Hub

- **Pairing can't leave a ghost device.** A newly approved device keeps its welcome even if the
  inviting device is removed, and is deleted if it never fetches it.
- **Bad key changes are refused** before they can block the next one.
- **Better deploy errors.** A missing `workers.dev` subdomain now shows what to do.
- **Fewer storage reads** per request, and for devices that mostly send.

## [1.2.1] - 2026-12-21

A reliability release: fewer lost or repeated messages, safer keys, and less work in the
background. Update the Hub first (`carom-hub deploy`), then the apps. The Hub update changes its
storage and can't be rolled back to an older version. (1.2.0 was tagged but never published.)

### 💻 Mac app

- **Keys survive a locked Keychain.** If the Keychain can't be read at launch, Carom retries
  instead of offering a fresh setup, and no longer treats a refused read as "not set up".
- **Setup can be retried.** If the answer to a setup is lost, trying again with the same link
  finishes it instead of leaving a Hub that refuses everyone.
- **Less background work.** State is written less often, the clipboard is checked once a second
  and not at all while the Mac is locked or asleep, and images are decoded at the size shown.
- **Quicker reconnects.** Carom reconnects when the network changes, not only when it comes back,
  and a VPN interface coming or going no longer drops a working connection.
- **Tidier notifications.** The panel keeps at most 200 cards, and cards it drops leave
  Notification Center too.
- **A clear message for a used-up setup link**, with what to run on the Hub.

### 📱 Android app

- **Notifications aren't missed after a restart.** Ones posted while Carom wasn't listening (a
  reboot, an app update) are sent when it reconnects, quietly, without alerting on the Mac.
- **No lost messages on a bad connection.** A message the phone couldn't finish handling is
  delivered again instead of being dropped, and messages stay in order.
- **Keys survive a slow Keystore.** A temporary Keystore error no longer erases the pairing or
  crashes the app; Carom waits and retries.
- **Setup and pairing can be retried.** A lost answer during setup or Approve no longer leaves the
  phone half paired; onboarding resumes where it stopped.
- **"Pair again" only when it's true.** A proxy or network error is retried instead of asking you
  to pair again, and Settings can forget a Hub that can't be reached.
- **Less battery and data.** Sending no longer waits behind a queue flush, the live connection
  opens sooner, idle connections aren't pinged, and app icons load off the main thread.

### ☁️ Hub

- **Setup can be repeated** with the same link and keys until that device's first request, so a
  lost answer doesn't lock the Hub.
- **Removing the last device erases the Hub's data.** The old setup link stops working; run
  `carom-hub reset` for a new one.
- **Cheaper to run.** Fewer storage rows per message, alarms in 5-minute steps, a 1 MiB cap per
  page of messages and at most 3 live connections per device.
- **No rollback.** This version migrates the Hub's storage; older Hub versions can't read it.

## [1.1.3] - 2026-11-29 (macOS only)

### 💻 Mac app

- **Click to open on the web.** Clicking a notification from Instagram, Messenger, Facebook or X
  (the banner, a card or a row in the menu) opens it in your browser. Instagram DMs and
  Messenger chats open the conversation itself; other notifications open the app's inbox or
  notifications page. Cards and menu rows also get **Open in Browser** in their right-click menu.

## [1.1.2] - 2026-11-07 (macOS only)

### 💻 Mac app

- **Actions clear the notification.** When you press one of the app's buttons or send a reply
  and the phone confirms it, the notification is dismissed on the phone and on the Mac. Turn it
  off with **Dismiss after an action** in Settings → Notifications.
- **One Copy code button.** Apps that add their own "Copy code" (WhatsApp does) no longer show
  a second one next to Carom's, which copies to the Mac.

## [1.1.1] - 2026-11-01 (macOS only)

### 💻 Mac app

- **Swipe banners away.** Swipe right with two fingers on a notification card or collapsed group
  to hide it on the Mac. Short or cancelled swipes snap back. The notification stays on your
  phone, in the Mac menu, and in Notification Center.

## [1.1.0] - 2026-11-01

A simpler first run: one Get Started for any code, and Carom opens straight from `carom://` links.

### 💻 Mac app

- **One Get Started.** There is no "set up or join" choice any more: paste or drop any code and
  Carom does the right thing. A "Don't have a Hub yet?" link shows how to set one up.
- **`carom://` links open Carom.** Carom asks you to confirm before it sets up or joins, and
  ignores the link if it is already connected.

### 📱 Android app

- **One Get Started.** Scan or paste any code; no "set up or join" choice. A "Don't have a Hub
  yet?" link shows how to set one up.
- **`carom://` links open Carom**, with the same confirmation step.
- **Notification access is required.** Setup no longer lets you skip it, since Carom can't send
  anything without it.
- **Add your Mac after setup.** The phone that sets up the Hub offers to show the code for your Mac.

### ☁️ Hub

- **`carom-hub deploy` opens Carom on your Mac** with the setup code, so you only confirm. Use
  `--no-open` to skip it.

## [1.0.9] - 2026-10-31

Calls you make or answer stay on your phone, and conversation cards fade on the Mac.

### 💻 Mac app

- **Conversation cards fade like other notifications.** Messaging cards used to stay on the panel
  until handled. Now they fade after the usual delay, unless the pointer is over them or a reply
  is open, and stay in the menu list. Calls and Live Updates still stay until handled or removed.

### 📱 Android app

- **Calls in progress aren't forwarded.** An outgoing call, or one you've answered, no longer
  shows up on the Mac, so it can't be left behind there after you hang up. Incoming calls still
  ring on the Mac with Answer and Decline. Turn on **Ongoing: Forward** for the Phone app to get
  the old behavior.
- **Answering a call clears it on the Mac.** The ringing card goes away as soon as you pick up.

## [1.0.8] - 2026-10-28

The Mac menu fills in again after a restart.

### 💻 Mac app

- **The menu fills in after a restart.** At launch the Mac asks your phone to re-send the
  notifications it still shows, so the list isn't empty. They appear quietly, without banners or
  sounds. With **Actions from Mac: Always** they arrive at once; otherwise the next time the phone
  connects.

### 📱 Android app

- Answers the Mac's request with the notifications it currently shows, following Pause and your
  per-app settings.

## [1.0.7] - 2026-10-28

One-time codes show up on the Mac right after pairing.

### 📱 Android app

- **Codes unlock as soon as the phone pairs with the Mac.** Android only checks whether Carom may
  see codes when its notification listener connects, so after pairing codes stayed hidden until a
  reboot. Carom now reconnects the listener after pairing. Phones paired with 1.0.5 or 1.0.6 heal
  on their own: the first code still arrives hidden, the next ones come through.

## [1.0.6] - 2026-10-28

Pair for codes from Settings, and a taller list in the Mac menu.

### 📱 Android app

- **Verification codes in Settings.** A new row under Forwarding opens code forwarding at any
  time, so existing installs can pair with the Mac without waiting for the reminder.
- **Code forwarding shows as on only once the phone is paired with the Mac.** A permission set
  with adb alone is lost on reboot, so it now counts as off and the screen offers pairing.

### 💻 Mac app

- **The menu shows more.** The recent activity list was squeezed to part of one notification. It
  now fits about two and a half notifications and scrolls for the rest.

## [1.0.5] - 2026-10-28

One-time codes on Android 15 and later without adb: the Mac poses as a watch for a moment.

### 📱 Android app

- **Code forwarding without adb.** Enable code forwarding now pairs the phone with your Mac as a
  companion watch, the only kind of companion that Android 15 and later trusts with verification
  codes. It survives reboots, so you no longer need to run the adb command again after each
  restart. The adb command remains as a fallback.

### 💻 Mac app

- **Make Discoverable** in Settings → Notifications advertises the Mac over Bluetooth LE for 3
  minutes so the phone can pair with it. Nothing stays connected afterwards.

## [1.0.4] - 2026-10-15

Change many apps at once, and the forwarding switches now live in Settings.

### 📱 Android app

- **Select several apps.** On the Apps screen, long-press an app to start selecting. Tap more
  apps, or use **Select all**, then choose Forward, Hide content or Off for all of them at once.
- **Forwarding switches moved to Settings.** "Only when screen is locked or off" is now in
  Settings, next to **Pause notification forwarding**. The duplicate pause switch on the Apps
  screen is gone.

## [1.0.3] - 2026-10-15

A quieter one-time code reminder and a more consistent Android app.

### 📱 Android app

- **Fewer "One-time codes" reminders.** The reminder to turn on code forwarding now really shows
  at most once a day. Before, it came back whenever Android restarted Carom in the background.
- **Don't show again.** The reminder has a button that turns it off for good. You can still turn
  on code forwarding from the app.
- **Consistent screens.** Every screen now uses the same cards, buttons and status chips.

## [1.0.2] - 2026-10-12

The Mac app now has a download and a Homebrew cask.

### 💻 Mac app

- **Install with Homebrew:** `brew install --cask tajchert/tap/carom`.
- **Download:** `Carom-1.0.2-macos.zip` on the release page runs on Apple Silicon and Intel Macs
  with macOS 14 or newer.
- **Not notarized yet.** The app is ad-hoc signed, so on first launch open **System Settings →
  Privacy & Security** and choose **Open Anyway**. After an update, macOS may ask once to let Carom
  use its keychain items.

## [1.0.1] - 2026-10-12

A small update that makes the Android app start faster.

### 📱 Android app

- **Faster startup.** The app now ships Baseline and Startup Profiles, so Android compiles the code
  Carom needs at launch when it installs the app, instead of over the first few runs.

## [1.0.0] - 2026-10-12

The first release of Carom. Your Android phone's notifications show up on your Mac, end-to-end
encrypted, through a small Hub that runs on your own Cloudflare account on the free plan.

### Highlights

- 🔔 **Rich notifications on your Mac.** Icons, colours, pictures, conversations with avatars,
  progress bars and grouped stacks, close to how they look on the phone.
- 💬 **Act without picking up the phone.** Reply inline, tap the app's own buttons, dismiss on the
  phone or copy the text.
- 🔑 **One-time codes, one click.** A **Copy code** button, with optional auto-copy that clears
  itself after 60 seconds.
- 📋 **Clipboard both ways.** Phone → Mac with one tap, Mac → phone automatically or by hotkey.
- 🔒 **Private by design.** Everything is encrypted on the sending device. The Hub only ever sees
  ciphertext and never holds a key.

### 📱 Android app

- **Forwarding:** the full notification, including big pictures, conversations, inbox and progress
  styles. Removing it on the phone removes it on the Mac.
- **Per-app control:** Forward, Hide content or Off for each app, plus **Only when locked** and a
  global pause.
- **Live Updates:** Android 16 Live Updates, progress bars and timers update in place on the Mac.
- **Media and calls:** a Now Playing card with play/pause, skip and seek, and an incoming-call card
  with **Answer** and **Decline**. Audio stays on the phone.
- **One-time codes:** 4 to 10 digit and letter-digit codes. On Android 15 and later, a one-time
  **Enable code forwarding** step gets past Android's code hiding.
- **Clipboard:** send from the home screen, a Quick Settings tile, the share sheet or an optional
  ongoing notification.
- **Battery friendly:** no polling and no push connection. After a notification, Carom listens for
  your Mac for a few minutes so replies and buttons are quick. You can shorten or turn this off.
- **Native and modern:** Kotlin, Jetpack Compose and Material 3, with dynamic colour, light and dark
  themes, and layouts for phones, foldables and tablets.

### 💻 Mac app

- **Menu-bar app** with a notification history and real app icons.
- **Notification cards** next to the menu bar, plus a quiet copy in Notification Center. Focus is
  respected.
- **Actions:** inline **Reply** with suggested replies, the app's own buttons, **Dismiss on phone**
  and **Copy text**, with clear status when the phone is asleep.
- **Live Update chip** in the menu bar for promoted Live Updates.
- **Clipboard:** sends to your phone automatically, from the menu or with ⌃⌥⌘C.
- **Mute apps** on the Mac without changing the phone.

### ☁️ Hub

- **One command to deploy:** `carom-hub deploy` logs in to Cloudflare, deploys one Worker and one
  SQLite Durable Object, and prints a setup QR code.
- **Zero maintenance:** nothing to patch, back up or keep online. Messages are kept only until
  they're delivered, one or two days at most.
- **Built-in protection:** rate limits stop strangers before they cost anything, and a reset by
  secret rotation wipes the Hub if you need a fresh start.
- **EU option:** `--jurisdiction eu` keeps data in the EU.

### 🔒 Security and privacy

- **End-to-end encryption:** Ed25519 signatures, X25519 key agreement and ChaCha20-Poly1305.
- **Pairing by QR code** with a short confirmation code on both screens, so the Hub can't intercept
  it.
- **Any number of devices.** Remove a lost one from any other device and the rest switch to a new
  key.
- **No open ports:** every device connects outward to your Hub, so it works on any network.
- **One protocol, four implementations:** the TypeScript, Kotlin and Swift code and the Hub all pass
  the same shared test vectors.

### Requirements

- An Android 10+ phone
- A Mac with macOS 14+
- A free Cloudflare account, and Node.js 22+ to deploy the Hub

### Known limitations

- **No prebuilt Mac download yet.** Build the Mac app from source (see the
  [setup guide](https://github.com/tajchert/carom/blob/v1.0.0/docs/SETUP.md#building-from-source)).
- **Messages to the phone can wait.** Replies and commands arrive at once during the few minutes
  after the phone sends a notification. Outside that window they wait until you open Carom.
- **Free plan quota.** A flood of requests from many addresses can use up the Free plan's 100k daily
  requests, and the Hub then pauses until the next day. Your data stays safe.

[1.3.0]: https://github.com/tajchert/carom/releases/tag/v1.3.0
[1.2.1]: https://github.com/tajchert/carom/releases/tag/v1.2.1
[1.1.3]: https://github.com/tajchert/carom/releases/tag/macos-v1.1.3
[1.1.2]: https://github.com/tajchert/carom/releases/tag/macos-v1.1.2
[1.1.1]: https://github.com/tajchert/carom/releases/tag/macos-v1.1.1
[1.1.0]: https://github.com/tajchert/carom/releases/tag/v1.1.0
[1.0.9]: https://github.com/tajchert/carom/releases/tag/v1.0.9
[1.0.8]: https://github.com/tajchert/carom/releases/tag/v1.0.8
[1.0.7]: https://github.com/tajchert/carom/releases/tag/v1.0.7
[1.0.6]: https://github.com/tajchert/carom/releases/tag/v1.0.6
[1.0.5]: https://github.com/tajchert/carom/releases/tag/v1.0.5
[1.0.4]: https://github.com/tajchert/carom/releases/tag/v1.0.4
[1.0.3]: https://github.com/tajchert/carom/releases/tag/v1.0.3
[1.0.2]: https://github.com/tajchert/carom/releases/tag/v1.0.2
[1.0.1]: https://github.com/tajchert/carom/releases/tag/v1.0.1
[1.0.0]: https://github.com/tajchert/carom/releases/tag/v1.0.0
