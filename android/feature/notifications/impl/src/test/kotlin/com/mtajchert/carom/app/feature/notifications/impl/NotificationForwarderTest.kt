package com.mtajchert.carom.app.feature.notifications.impl

import com.mtajchert.carom.app.core.data.runtime.ActivitySignal
import com.mtajchert.carom.app.core.data.sync.CaromSync
import com.mtajchert.carom.app.core.data.sync.FetchResult
import com.mtajchert.carom.app.core.data.sync.SendResult
import com.mtajchert.carom.app.core.model.AppForwardingMode
import com.mtajchert.carom.app.core.model.UserPreferences
import com.mtajchert.carom.app.core.protocol.MessageBodies
import com.mtajchert.carom.app.core.protocol.MessageTypes
import com.mtajchert.carom.app.core.security.VaultUnavailableException
import com.mtajchert.carom.app.core.testing.repository.FakeUserPreferencesRepository
import com.mtajchert.carom.app.core.testing.sync.FakeCaromSync
import com.mtajchert.carom.app.core.testing.sync.FakeSyncWorkScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationForwarderTest {
    private val fake = FakeCaromSync()
    private val sync = CountingSync(fake)
    private val scheduler = FakeSyncWorkScheduler()
    private val apps = FakeNotificationAppsRepository()
    private val prefs = FakeUserPreferencesRepository()
    private val forwardedKeys = FakeForwardedKeys()
    private val filteredKeys = FakeFilteredKeys()
    private val signal = RecordingSignal()
    private var locked = false
    private val logged = mutableListOf<String>()

    private fun TestScope.forwarder(
        images: ImageLoader = ImageLoader.None,
        uploader: BlobUploader = BlobUploader.None,
        scope: CoroutineScope = backgroundScope,
    ): NotificationForwarder {
        val env = object : ForwardingEnvironment {
            override val ownPackage = "com.mtajchert.carom.app"
            override fun isScreenLocked() = locked
            override fun now() = testScheduler.currentTime
            override fun log(event: String, detail: String?) {
                logged += if (detail == null) event else "$event $detail"
            }
        }
        return NotificationForwarder(
            scope = scope,
            sync = sync,
            scheduler = scheduler,
            apps = apps,
            preferences = prefs,
            forwarded = forwardedKeys,
            env = env,
            images = images,
            uploader = uploader,
            activity = signal,
            filtered = filteredKeys,
        )
    }

    private fun snapshot(key: String = "k1", pkg: String = "com.chat", text: String = "hello") = NotificationSnapshot(
        key = key,
        packageName = pkg,
        appLabel = "Chat",
        postedAt = 1,
        importance = 3,
        title = "Anna",
        text = text,
    )

    /** A snapshot that carries one image, so the upload path runs. */
    private fun withImage(text: String, key: String = "k1") = snapshot(key = key, text = text).copy(
        imageSources = mapOf(ImageSlot.LargeIcon to ImageSource.FromApp("com.chat", null)),
    )

    private val encodeAll = ImageLoader { sources -> sources.mapValues { EncodedImage(byteArrayOf(1, 2, 3), 8, 8) } }

    /** A schema-valid ref (32-byte id and key, 16-byte hash as base64url) whose id starts with [name]. */
    private fun blobRef(name: String) = MessageBodies.BlobRef(
        id = name.padEnd(43, 'A'),
        key = "k".padEnd(43, 'A'),
        mime = "image/webp",
        size = 3,
        hash = "h".padEnd(22, 'A'),
        w = 8,
        h = 8,
    )

    private val sentTypes get() = fake.sent.map { it.type }

    private fun postedText(i: Int) = fake.sent[i].body["text"]!!.jsonPrimitive.content

    @Test
    fun `forwards a notification and records the app on first sight`() = runTest {
        val f = forwarder()
        f.onPosted("k1") { snapshot() }
        runCurrent()
        assertEquals(emptyList<String>(), logged)
        assertEquals(listOf(MessageTypes.NOTIFICATION_POSTED), sentTypes)
        val body = MessageBodies.fromJson(MessageBodies.NotificationPosted.serializer(), fake.sent.single().body)!!
        assertEquals("Chat", body.app.name)
        assertEquals("hello", body.text)
        assertEquals("standard", body.template)
        assertEquals(AppForwardingMode.FORWARD, apps.settings["com.chat"]!!.mode)
        assertEquals(1, sync.fetches) // piggyback fetch after a successful send
    }

    @Test
    fun `resync sends posted copies only to the requester, flagged, uncollapsed and with a one day ttl`() = runTest {
        val f = forwarder()
        f.resync("dev_mac") { listOf(snapshot(key = "a"), snapshot(key = "b", text = "second")) }
        runCurrent()
        assertEquals(emptyList<String>(), logged)
        assertEquals(listOf("a", "b"), fake.sent.map { it.body["key"]!!.jsonPrimitive.content })
        for (s in fake.sent) {
            assertEquals(MessageTypes.NOTIFICATION_POSTED, s.type)
            assertEquals(setOf("dev_mac"), s.onlyTo)
            assertEquals(false, s.collapse)
            assertEquals(86_400L, s.ttlS)
            assertEquals(true, MessageBodies.fromJson(MessageBodies.NotificationPosted.serializer(), s.body)!!.resync)
        }
        assertEquals(setOf("a", "b"), forwardedKeys.all())
    }

    @Test
    fun `live posts carry no resync flag and keep collapsing`() = runTest {
        val f = forwarder()
        f.onPosted("k1") { snapshot() }
        runCurrent()
        assertTrue("resync" !in fake.sent.single().body)
        assertEquals(true, fake.sent.single().collapse)
        assertEquals(null, fake.sent.single().ttlS)
    }

    @Test
    fun `resync sends nothing while forwarding is paused`() = runTest {
        prefs.setForwardingPaused(true)
        val f = forwarder()
        f.resync("dev_mac") { listOf(snapshot()) }
        runCurrent()
        assertTrue(fake.sent.isEmpty())
    }

    @Test
    fun `resync ignores only when locked but still honours per app modes and the filters`() = runTest {
        prefs.setForwardOnlyWhenLocked(true)
        locked = false
        apps.recordSeen("com.off", "Off", 0)
        apps.setMode("com.off", AppForwardingMode.OFF)
        val f = forwarder()
        f.onPosted("live") { snapshot(key = "live") }
        f.resync("dev_mac") {
            listOf(snapshot(key = "a"), snapshot(key = "b", pkg = "com.off"), snapshot(key = "c").copy(importance = 1))
        }
        runCurrent()
        assertEquals(listOf("a"), fake.sent.map { it.body["key"]!!.jsonPrimitive.content })
    }

    @Test
    fun `resync sends keys that were already forwarded again and caps at fifty`() = runTest {
        val f = forwarder()
        f.onPosted("k0") { snapshot(key = "k0") }
        runCurrent()
        f.resync("dev_mac") { (0 until 60).map { snapshot(key = "k$it") } }
        runCurrent()
        assertEquals(51, fake.sent.size)
        assertEquals("k0", fake.sent[1].body["key"]!!.jsonPrimitive.content)
        assertEquals(true, fake.sent[1].body["resync"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `resync uploads only the convergent icons`() = runTest {
        val uploaded = mutableListOf<Set<ImageSlot>>()
        val f = forwarder(
            images = ImageLoader { sources -> sources.mapValues { EncodedImage(byteArrayOf(1, 2, 3), 8, 8) } },
            uploader = BlobUploader { images ->
                uploaded += images.keys
                images.mapValues { blobRef("x") }
            },
        )
        val n = snapshot().copy(
            imageSources = mapOf(
                ImageSlot.AppIcon to ImageSource.FromApp("com.chat", null),
                ImageSlot.Picture to ImageSource.FromApp("com.chat", null),
            ),
        )
        f.resync("dev_mac") { listOf(n) }
        runCurrent()
        assertEquals(listOf<Set<ImageSlot>>(setOf(ImageSlot.AppIcon)), uploaded)
    }

    @Test
    fun `resync with an unreadable list sends nothing`() = runTest {
        forwarder().resync("dev_mac") { null }
        runCurrent()
        assertTrue(fake.sent.isEmpty())
    }

    @Test
    fun `structurally filtered notifications are neither sent nor recorded`() = runTest {
        val f = forwarder()
        f.onPosted("a") { snapshot(key = "a", pkg = "com.mtajchert.carom.app") }
        f.onPosted("b") { snapshot(key = "b").copy(importance = 1) }
        f.onPosted("c") { snapshot(key = "c").copy(localOnly = true) }
        f.onPosted("d") { snapshot(key = "d").copy(groupSummary = true, autogroupSummary = true) }
        f.onPosted("e") { null } // unreadable
        runCurrent()
        assertTrue(fake.sent.isEmpty())
        assertTrue(apps.settings.isEmpty())
    }

    @Test
    fun `silent channels and app group summaries are forwarded`() = runTest {
        val f = forwarder()
        f.onPosted("silent") { snapshot(key = "silent").copy(importance = 2) }
        f.onPosted("summary") { snapshot(key = "summary").copy(groupSummary = true) }
        runCurrent()
        assertEquals(2, fake.sent.size)
    }

    @Test
    fun `an ongoing notification is recorded but forwarded only when the app setting allows it`() = runTest {
        val f = forwarder()
        f.onPosted("k1") { snapshot().copy(ongoing = true) }
        runCurrent()
        assertTrue(fake.sent.isEmpty())
        assertTrue("com.chat" in apps.settings)

        apps.setForwardOngoing("com.chat", true)
        f.onPosted("k2") { snapshot(key = "k2").copy(ongoing = true) }
        runCurrent()
        assertEquals(1, fake.sent.size)
    }

    @Test
    fun `ongoing notifications pass for Live Updates, progress and calls`() = runTest {
        val f = forwarder()
        f.onPosted("live") { snapshot(key = "live").copy(ongoing = true, promoted = true) }
        f.onPosted("dl") { snapshot(key = "dl").copy(ongoing = true, rich = RichContent(progress = SnapProgress(1, 10, false))) }
        f.onPosted("call") {
            snapshot(key = "call").copy(
                ongoing = true,
                rich = RichContent(template = RichContent.TEMPLATE_CALL, call = SnapCall(type = "incoming")),
            )
        }
        f.onPosted("fgs") { snapshot(key = "fgs").copy(ongoing = true, foregroundService = true) }
        runCurrent()
        assertEquals(setOf("live", "dl", "call"), fake.sent.map { it.body["key"]!!.jsonPrimitive.content }.toSet())
    }

    @Test
    fun `pause and only-when-locked stop forwarding but still record the app`() = runTest {
        val f = forwarder()
        prefs.setPreferences(UserPreferences(forwardingPaused = true))
        f.onPosted("k1") { snapshot() }
        runCurrent()
        assertTrue(fake.sent.isEmpty())
        assertTrue("com.chat" in apps.settings)

        prefs.setPreferences(UserPreferences(forwardOnlyWhenLocked = true))
        f.onPosted("k2") { snapshot(key = "k2") }
        runCurrent()
        assertTrue(fake.sent.isEmpty())

        locked = true
        f.onPosted("k3") { snapshot(key = "k3") }
        runCurrent()
        assertEquals(1, fake.sent.size)
    }

    @Test
    fun `per-app modes off and hide content`() = runTest {
        val f = forwarder()
        apps.setMode("com.off", AppForwardingMode.OFF)
        apps.setMode("com.hide", AppForwardingMode.HIDE_CONTENT)
        f.onPosted("a") { snapshot(key = "a", pkg = "com.off") }
        f.onPosted("b") { snapshot(key = "b", pkg = "com.hide", text = "secret") }
        f.onPosted("c") { snapshot(key = "c", pkg = "com.android.systemui") }
        runCurrent()
        assertEquals(1, fake.sent.size)
        val body = MessageBodies.fromJson(MessageBodies.NotificationPosted.serializer(), fake.sent.single().body)!!
        assertEquals(null, body.text)
        assertEquals(null, body.title)
        assertEquals(true, body.redacted)
        assertEquals(AppForwardingMode.OFF, apps.settings["com.android.systemui"]!!.mode) // deny list default
    }

    @Test
    fun `hide content loads and uploads only the app icon and sends no content`() = runTest {
        val loaded = mutableListOf<Set<ImageSlot>>()
        val uploaded = mutableListOf<Set<ImageSlot>>()
        val f = forwarder(
            images = ImageLoader { sources ->
                loaded += sources.keys
                sources.mapValues { EncodedImage(byteArrayOf(1), 1, 1) }
            },
            uploader = BlobUploader { images ->
                uploaded += images.keys
                images.mapValues { blobRef("id-${it.key}") }
            },
        )
        apps.setMode("com.hide", AppForwardingMode.HIDE_CONTENT)
        val source = ImageSource.FromApp("com.hide", null)
        f.onPosted("k1") {
            snapshot(pkg = "com.hide", text = "secret").copy(
                rich = RichContent(actions = listOf(MessageBodies.Action(index = 0, title = "Reply"))),
                imageSources = mapOf(ImageSlot.AppIcon to source, ImageSlot.LargeIcon to source, ImageSlot.Picture to source),
            )
        }
        runCurrent()
        assertEquals(listOf(setOf<ImageSlot>(ImageSlot.AppIcon)), loaded)
        assertEquals(listOf(setOf<ImageSlot>(ImageSlot.AppIcon)), uploaded)
        val body = fake.sent.single().body
        assertEquals(setOf("key", "app", "posted_at", "redacted"), body.keys)
        assertEquals(blobRef("id-AppIcon").id, body["app"]!!.jsonObject["icon"]!!.jsonObject["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `uploaded images reach the body`() = runTest {
        val f = forwarder(
            images = encodeAll,
            uploader = BlobUploader { mapOf(ImageSlot.LargeIcon to blobRef("large-id")) },
        )
        f.onPosted("k1") { withImage("hi") }
        runCurrent()
        assertEquals(blobRef("large-id").id, fake.sent.single().body["large_icon"]!!.jsonObject["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a body that fails validation falls back to the V1 fields and logs only a code`() = runTest {
        val f = forwarder(
            images = encodeAll,
            uploader = BlobUploader { mapOf(ImageSlot.AppIcon to blobRef("app"), ImageSlot.LargeIcon to blobRef("large")) },
        )
        f.onPosted("k1") {
            snapshot(text = "secret text").copy(
                subText = "Work",
                category = "msg",
                rich = RichContent(
                    template = RichContent.TEMPLATE_PROGRESS,
                    progress = SnapProgress(value = 1, max = 10, indeterminate = false, points = listOf(MessageBodies.Point(position = -5))),
                    actions = listOf(MessageBodies.Action(index = 0, title = "Reply")),
                ),
                imageSources = mapOf(
                    ImageSlot.AppIcon to ImageSource.FromApp("com.chat", null),
                    ImageSlot.LargeIcon to ImageSource.FromApp("com.chat", null),
                ),
            )
        }
        runCurrent()
        val body = fake.sent.single().body
        assertTrue(MessageTypes.isValidBody(MessageTypes.NOTIFICATION_POSTED, body))
        assertEquals(setOf("key", "app", "title", "text", "sub_text", "category", "posted_at", "redacted"), body.keys)
        assertEquals(setOf("id", "name"), body["app"]!!.jsonObject.keys)
        assertEquals("secret text", body["text"]!!.jsonPrimitive.content)
        assertEquals(listOf("notification_invalid_body"), logged)
        assertTrue(logged.none { "secret" in it })
    }

    @Test
    fun `a valid rich body passes the pre-send check unchanged`() = runTest {
        val f = forwarder()
        f.onPosted("k1") {
            snapshot().copy(
                rich = RichContent(
                    template = RichContent.TEMPLATE_PROGRESS,
                    progress = SnapProgress(value = 1, max = 10, indeterminate = false, points = listOf(MessageBodies.Point(position = 5))),
                ),
            )
        }
        runCurrent()
        val body = fake.sent.single().body
        assertTrue("progress" in body)
        assertEquals(emptyList<String>(), logged)
    }

    @Test
    fun `a failed upload still sends the notification without the image`() = runTest {
        val f = forwarder(images = encodeAll, uploader = BlobUploader { emptyMap() })
        f.onPosted("k1") { withImage("hi") }
        runCurrent()
        assertEquals(1, fake.sent.size)
        assertTrue("large_icon" !in fake.sent.single().body)
    }

    @Test
    fun `updates are throttled to one per 1_5 seconds per key and the newest wins`() = runTest {
        val f = forwarder()
        f.onPosted("k1") { snapshot(text = "1") }
        runCurrent()
        advanceTimeBy(500)
        f.onPosted("k1") { snapshot(text = "2") }
        f.onPosted("other") { snapshot(key = "other", text = "x") }
        runCurrent()
        advanceTimeBy(500)
        f.onPosted("k1") { snapshot(text = "3") }
        runCurrent()
        assertEquals(listOf("1", "x"), fake.sent.indices.map { postedText(it) })

        advanceTimeBy(499) // t = 1499
        runCurrent()
        assertEquals(2, fake.sent.size)

        advanceTimeBy(1) // t = 1500
        runCurrent()
        assertEquals(listOf("1", "x", "3"), fake.sent.indices.map { postedText(it) })

        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(3, fake.sent.size)
    }

    @Test
    fun `an unchanged update is dropped, a changed one is sent`() = runTest {
        val f = forwarder()
        f.onPosted("k1") { snapshot(text = "1") }
        runCurrent()
        advanceTimeBy(2_000)
        f.onPosted("k1") { snapshot(text = "1").copy(postedAt = 99) } // the system re-posted the same content
        runCurrent()
        assertEquals(1, fake.sent.size)

        f.onPosted("k1") { snapshot(text = "2") }
        runCurrent()
        assertEquals(listOf("1", "2"), fake.sent.indices.map { postedText(it) })
    }

    @Test
    fun `a dropped send does not make an identical update look like a duplicate`() = runTest {
        val f = forwarder()
        fake.nextSendResult = SendResult.NoRecipients
        f.onPosted("k1") { snapshot(text = "1") }
        runCurrent()
        advanceTimeBy(2_000)
        fake.nextSendResult = SendResult.Sent("01a1268a-e800-7000-8000-000000000000")
        f.onPosted("k1") { snapshot(text = "1") }
        runCurrent()
        assertEquals(2, fake.sent.size)
    }

    private fun progressing(value: Int) = snapshot(text = "download").copy(
        rich = RichContent(template = RichContent.TEMPLATE_PROGRESS, progress = SnapProgress(value, 100, false)),
    )

    @Test
    fun `progress completing is sent at once`() = runTest {
        val f = forwarder()
        f.onPosted("k1") { progressing(50) }
        runCurrent()
        advanceTimeBy(100)
        f.onPosted("k1") { progressing(60) }
        runCurrent()
        assertEquals(1, fake.sent.size) // throttled

        advanceTimeBy(100)
        f.onPosted("k1") { progressing(100) }
        runCurrent()
        assertEquals(2, fake.sent.size)
        assertEquals(100, fake.sent[1].body["progress"]!!.jsonObject["value"]!!.jsonPrimitive.int)
    }

    private fun call(type: String, key: String = "k1") = snapshot(key = key, text = "Anna").copy(
        ongoing = true,
        foregroundService = true,
        rich = RichContent(template = RichContent.TEMPLATE_CALL, call = SnapCall(type = type)),
    )

    @Test
    fun `a call type change is sent at once`() = runTest {
        val f = forwarder()
        f.onPosted("k1") { call("incoming") }
        runCurrent()
        advanceTimeBy(100)
        f.onPosted("k1") { call("screening") }
        runCurrent()
        assertEquals(2, fake.sent.size)
        assertEquals("screening", fake.sent[1].body["call"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an outgoing or ongoing call is not forwarded, even as a Live Update`() = runTest {
        val f = forwarder()
        f.onPosted("k1") { call("ongoing") }
        f.onPosted("promoted") { call("ongoing", key = "promoted").copy(promoted = true) }
        runCurrent()
        assertTrue(fake.sent.isEmpty())
        assertTrue(forwardedKeys.keys.isEmpty())

        f.onRemoved("k1") // hanging up sends nothing either
        runCurrent()
        assertTrue(fake.sent.isEmpty())
    }

    @Test
    fun `an answered call is withdrawn at once`() = runTest {
        val f = forwarder()
        f.onPosted("k1") { call("incoming") }
        runCurrent()
        advanceTimeBy(100)
        f.onPosted("k1") { call("ongoing") }
        runCurrent()
        assertEquals(listOf(MessageTypes.NOTIFICATION_POSTED, MessageTypes.NOTIFICATION_REMOVED), sentTypes)
        assertEquals("k1", fake.sent[1].body["key"]!!.jsonPrimitive.content)

        f.onPosted("k1") { call("ongoing") } // later updates of the call send nothing
        f.onRemoved("k1")
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(2, fake.sent.size)
    }

    @Test
    fun `an answered call drops a ringing update that was still waiting`() = runTest {
        val f = forwarder()
        f.onPosted("k1") { call("incoming") }
        runCurrent()
        f.onPosted("k1") { call("incoming").copy(text = "Anna (work)") } // throttled
        f.onPosted("k1") { call("ongoing") }
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(MessageTypes.NOTIFICATION_POSTED, MessageTypes.NOTIFICATION_REMOVED), sentTypes)
    }

    @Test
    fun `pausing does not withdraw what was already forwarded`() = runTest {
        val f = forwarder()
        f.onPosted("k1") { snapshot(text = "1") }
        runCurrent()
        prefs.setForwardingPaused(true)
        f.onPosted("k1") { snapshot(text = "2") }
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(MessageTypes.NOTIFICATION_POSTED), sentTypes)
    }

    @Test
    fun `a burst of updates while images upload never lets an older state overtake a newer one`() = runTest {
        val uploader = SlowUploader(delayMs = 5_000)
        val f = forwarder(images = encodeAll, uploader = uploader)
        f.onPosted("k1") { withImage("1") }
        runCurrent()
        for (i in 2..4) {
            advanceTimeBy(1_000)
            f.onPosted("k1") { withImage("$i") }
            runCurrent()
        }
        advanceTimeBy(30_000)
        runCurrent()

        assertEquals("only the first and the newest state were sent, in order", listOf("1", "4"), fake.sent.indices.map { postedText(it) })
        assertEquals("never two uploads or sends for one key at once", 1, uploader.maxActive)
        assertEquals(2, uploader.calls)
        assertEquals(setOf("k1"), forwardedKeys.keys)
    }

    @Test
    fun `a progress storm reads only the newest state and loads images only for the states it sends`() = runTest {
        var loads = 0
        val reads = mutableListOf<Int>()
        val f = forwarder(images = ImageLoader { sources -> loads++; encodeAll.load(sources) })
        fun post(value: Int) = f.onPosted("k1") {
            reads += value
            progressing(value).copy(imageSources = mapOf(ImageSlot.LargeIcon to ImageSource.FromApp("com.chat", null)))
        }
        post(1)
        runCurrent()
        for (v in 2..9) post(v) // a burst before the worker looks again: only the newest is read
        runCurrent()
        for (v in 10..20) {
            advanceTimeBy(100)
            post(v)
            runCurrent()
        }
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(listOf(1, 20), fake.sent.map { it.body["progress"]!!.jsonObject["value"]!!.jsonPrimitive.int })
        assertEquals("images are loaded after the throttle, once per send", 2, loads)
        assertTrue("2..8 were never read", reads.none { it in 2..8 })
    }

    @Test
    fun `a slow image load holds no other key and gives up after the timeout`() = runTest {
        val f = forwarder(
            images = ImageLoader { sources ->
                if (sources.values.any { (it as ImageSource.FromApp).packageName == "com.slow" }) {
                    withContext(NonCancellable) { delay(60_000) } // a content provider that does not answer
                }
                encodeAll.load(sources)
            },
            uploader = BlobUploader { images -> images.mapValues { blobRef("x") } },
        )
        f.onPosted("slow") {
            snapshot(key = "slow", text = "s").copy(imageSources = mapOf(ImageSlot.LargeIcon to ImageSource.FromApp("com.slow", null)))
        }
        f.onPosted("fast") { withImage("f", key = "fast") }
        f.onRemoved("gone")
        runCurrent()
        assertEquals(listOf("f"), fake.sent.indices.map { postedText(it) })

        advanceTimeBy(NotificationForwarder.IMAGE_LOAD_TIMEOUT_MS)
        runCurrent()
        assertEquals(listOf("f", "s"), fake.sent.indices.map { postedText(it) })
        assertTrue("sent without the image it could not load", "large_icon" !in fake.sent[1].body)
        assertEquals(listOf("notification_images_timeout"), logged)

        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, fake.sent.size)
    }

    @Test
    fun `while an image load of a key is stuck, its later states go out without images`() = runTest {
        var loads = 0
        val f = forwarder(
            images = ImageLoader { sources ->
                loads++
                withContext(NonCancellable) { delay(60_000) } // a provider call that cannot be interrupted
                encodeAll.load(sources)
            },
        )
        fun post(text: String) = f.onPosted("k1") { withImage(text) }
        post("1")
        runCurrent()
        advanceTimeBy(NotificationForwarder.IMAGE_LOAD_TIMEOUT_MS)
        runCurrent()
        advanceTimeBy(2_000)
        post("2")
        runCurrent()
        assertEquals(listOf("1", "2"), fake.sent.indices.map { postedText(it) })
        assertEquals("no second thread for the same key", 1, loads)
        assertEquals(listOf("notification_images_timeout", "notification_images_skipped"), logged)

        advanceTimeBy(60_000) // the stuck call returned
        runCurrent()
        post("3")
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, loads)
    }

    @Test
    fun `updates of different keys upload at the same time`() = runTest {
        val uploader = SlowUploader(delayMs = 5_000)
        val f = forwarder(images = encodeAll, uploader = uploader)
        f.onPosted("ka") { withImage("a", key = "ka") }
        f.onPosted("kb") { withImage("b", key = "kb") }
        runCurrent()
        advanceTimeBy(5_001)
        runCurrent()
        assertEquals(2, fake.sent.size)
        assertEquals(2, uploader.maxActive)
    }

    @Test
    fun `a notification removed while it is being read is neither loaded nor sent`() = runTest {
        var loads = 0
        val f = forwarder(images = ImageLoader { sources -> loads++; encodeAll.load(sources) })
        f.onPosted("k1") {
            delay(100) // a slow read; the user dismisses the notification meanwhile
            withImage("1")
        }
        runCurrent()
        f.onRemoved("k1")
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(fake.sent.isEmpty())
        assertEquals(0, loads)
    }

    @Test
    fun `a removal waits for the send of the same key that is in flight`() = runTest {
        val f = forwarder(images = encodeAll, uploader = SlowUploader(delayMs = 5_000))
        f.onPosted("k1") { withImage("1") }
        runCurrent()
        f.onRemoved("k1") // the user dismissed it while its image was uploading
        runCurrent()
        assertTrue(fake.sent.isEmpty())

        advanceTimeBy(6_000)
        runCurrent()
        assertEquals(listOf(MessageTypes.NOTIFICATION_POSTED, MessageTypes.NOTIFICATION_REMOVED), sentTypes)
        assertTrue(forwardedKeys.keys.isEmpty())
    }

    @Test
    fun `removed is sent only for forwarded keys and cancels a pending update`() = runTest {
        val f = forwarder()
        f.onRemoved("never-forwarded")
        f.onPosted("k1") { snapshot(text = "1") }
        runCurrent()
        f.onPosted("k1") { snapshot(text = "2") } // throttled
        f.onRemoved("k1")
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(MessageTypes.NOTIFICATION_POSTED, MessageTypes.NOTIFICATION_REMOVED), sentTypes)
        assertEquals("k1", fake.sent[1].body["key"]!!.jsonPrimitive.content)

        f.onRemoved("k1") // only once
        runCurrent()
        assertEquals(2, fake.sent.size)
    }

    @Test
    fun `a forwarded key survives a listener reconnect and its removal is still sent`() = runTest {
        forwarder().onPosted("k1") { snapshot() }
        runCurrent()
        assertEquals(setOf("k1"), forwardedKeys.keys)

        // The listener reconnected (or the process restarted): a new forwarder, same stored keys.
        val next = forwarder()
        next.onRemoved("k1")
        runCurrent()
        assertEquals(listOf(MessageTypes.NOTIFICATION_POSTED, MessageTypes.NOTIFICATION_REMOVED), sentTypes)
        assertTrue(forwardedKeys.keys.isEmpty())
    }

    @Test
    fun `reconcile sends removed for forwarded keys that are no longer showing`() = runTest {
        val f = forwarder()
        f.onPosted("gone") { snapshot(key = "gone") }
        f.onPosted("still") { snapshot(key = "still") }
        runCurrent()

        forwarder().reconcile { setOf("still", "other") }
        runCurrent()
        assertEquals(MessageTypes.NOTIFICATION_REMOVED, fake.sent.last().type)
        assertEquals("gone", fake.sent.last().body["key"]!!.jsonPrimitive.content)
        assertEquals(setOf("still"), forwardedKeys.keys)

        // An unreadable list changes nothing.
        forwarder().reconcile { null }
        runCurrent()
        assertEquals(3, fake.sent.size)
    }

    @Test
    fun `catch up sends what was posted while the listener was unbound as resync copies to every desktop`() = runTest {
        forwarder().onPosted("old") { snapshot(key = "old") }
        runCurrent()
        apps.setMode("com.off", AppForwardingMode.OFF)

        // The listener reconnected after a reboot: "old" was forwarded before, the rest is new.
        val reads = mutableListOf<String>()
        fun active(n: NotificationSnapshot) = NotificationForwarder.Active(n.key, n.postedAt) { reads += n.key; n }
        forwarder().catchUp {
            listOf(
                active(snapshot(key = "old", text = "changed")),
                active(snapshot(key = "new", text = "missed")),
                active(snapshot(key = "off", pkg = "com.off")),
                active(snapshot(key = "own", pkg = "com.mtajchert.carom.app")),
            )
        }
        runCurrent()
        assertEquals(listOf("old", "new"), fake.sent.map { it.body["key"]!!.jsonPrimitive.content })
        assertEquals("missed", postedText(1))
        val copy = fake.sent[1]
        assertEquals("every desktop", null, copy.onlyTo)
        assertEquals(false, copy.collapse)
        assertEquals(86_400L, copy.ttlS)
        assertEquals(true, MessageBodies.fromJson(MessageBodies.NotificationPosted.serializer(), copy.body)!!.resync)
        assertEquals("an already forwarded key is not even read", listOf("new", "off", "own"), reads)
        assertEquals(setOf("old", "new"), forwardedKeys.keys)
    }

    @Test
    fun `catch up does not replay what the listener saw and filtered before it was unbound`() = runTest {
        prefs.setForwardingPaused(true)
        val before = forwarder()
        before.onPosted("paused") { snapshot(key = "paused") }
        before.onPosted("later") { snapshot(key = "later") }
        runCurrent()
        before.onRemoved("later") // posted again while unbound: that one is new
        runCurrent()
        assertTrue(fake.sent.isEmpty())

        prefs.setForwardingPaused(false)
        forwarder().catchUp {
            listOf("paused", "later", "missed").map { key -> NotificationForwarder.Active(key, 1) { snapshot(key = key) } }
        }
        runCurrent()
        assertEquals(listOf("later", "missed"), fake.sent.map { it.body["key"]!!.jsonPrimitive.content })
        assertTrue(fake.sent.all { it.body["resync"]!!.jsonPrimitive.content.toBoolean() })
    }

    @Test
    fun `a notification skipped while unlocked stays skipped after a restart`() = runTest {
        prefs.setForwardOnlyWhenLocked(true)
        forwarder().onPosted("k1") { snapshot() }
        runCurrent()

        locked = true
        forwarder().catchUp { listOf(NotificationForwarder.Active("k1", 1) { snapshot() }) }
        runCurrent()
        assertTrue(fake.sent.isEmpty())
    }

    @Test
    fun `a key reused while unbound is caught up as a new notification`() = runTest {
        prefs.setForwardingPaused(true)
        forwarder().onPosted("k1") { snapshot() }
        runCurrent()
        prefs.setForwardingPaused(false)

        forwarder().catchUp { listOf(NotificationForwarder.Active("k1", 2) { snapshot(text = "next").copy(postedAt = 2) }) }
        runCurrent()
        assertEquals("next", postedText(0))
    }

    @Test
    fun `catch up forwards what was posted while unbound although the phone is unlocked by now`() = runTest {
        prefs.setForwardOnlyWhenLocked(true)
        forwarder().catchUp { listOf(NotificationForwarder.Active("k1", 1) { snapshot() }) }
        runCurrent()
        assertEquals("hello", postedText(0))
    }

    @Test
    fun `reconcile forgets filtered keys that are no longer showing`() = runTest {
        filteredKeys.add("gone", 1)
        filteredKeys.add("showing", 1)
        forwarder().reconcile { setOf("showing") }
        runCurrent()
        assertEquals(setOf("showing"), filteredKeys.all().keys)
    }

    @Test
    fun `a catch up copy gives way to a removal or a newer state of its key`() = runTest {
        val f = forwarder()
        f.catchUp {
            listOf(
                NotificationForwarder.Active("gone", 1) { delay(100); snapshot(key = "gone") },
                NotificationForwarder.Active("k1", 1) { delay(100); snapshot(text = "stale") },
            )
        }
        runCurrent()
        f.onRemoved("gone")
        f.onPosted("k1") { snapshot(text = "fresh") }
        advanceTimeBy(200)
        runCurrent()
        assertEquals(1, fake.sent.size)
        assertEquals("fresh", postedText(0))
        assertTrue("resync" !in fake.sent.single().body)
    }

    @Test
    fun `catch up with an unreadable list or a failing read sends what it can`() = runTest {
        val f = forwarder()
        f.catchUp { null }
        f.catchUp {
            listOf(
                NotificationForwarder.Active("bad", 1) { throw IllegalStateException("bad extras") },
                NotificationForwarder.Active("k1", 1) { snapshot() },
            )
        }
        runCurrent()
        assertEquals(1, fake.sent.size)
        assertEquals(listOf("notification_failed IllegalStateException"), logged)
    }

    private fun vaultDown() = VaultUnavailableException(java.io.IOException("keystore"))

    @Test
    fun `a post that hits an unreadable vault is tried again, not dropped`() = runTest {
        val f = forwarder()
        sync.failNextSend = vaultDown()
        f.onPosted("k1") { snapshot(text = "hi") }
        runCurrent()
        assertTrue(fake.sent.isEmpty())
        assertEquals(listOf("notification_failed VaultUnavailableException"), logged)

        advanceTimeBy(NotificationForwarder.VAULT_RETRY_MS)
        runCurrent()
        assertEquals(listOf("hi"), fake.sent.indices.map { postedText(it) })
        assertEquals(setOf("k1"), forwardedKeys.keys)
    }

    @Test
    fun `a vault retry gives way to a newer state or a removal`() = runTest {
        val f = forwarder()
        sync.failNextSend = vaultDown()
        f.onPosted("k1") { snapshot(text = "old") }
        runCurrent()
        sync.failNextSend = vaultDown()
        f.onPosted("k2") { snapshot(key = "k2") }
        runCurrent()
        assertTrue(fake.sent.isEmpty())

        f.onPosted("k1") { snapshot(text = "new") }
        f.onRemoved("k2")
        advanceTimeBy(NotificationForwarder.VAULT_RETRY_MS * 4)
        runCurrent()
        assertEquals(listOf("k1"), fake.sent.map { it.body["key"]!!.jsonPrimitive.content })
        assertEquals("new", postedText(0))
    }

    @Test
    fun `a fetch after a send that hits an unreadable vault does not crash`() = runTest {
        sync.failFetch = vaultDown()
        forwarder().onPosted("k1") { snapshot() }
        runCurrent()
        assertEquals(1, fake.sent.size)
        assertEquals(1, sync.fetches)
        assertEquals(listOf("fetch_failed VaultUnavailableException"), logged)
    }

    @Test
    fun `a fetch after a send that fails with an io error does not crash`() = runTest {
        sync.failFetch = java.io.IOException("disk full")
        forwarder().onPosted("k1") { snapshot() }
        runCurrent()
        assertEquals(1, fake.sent.size)
        assertEquals(listOf("fetch_failed IOException"), logged)
    }

    @Test
    fun `a disconnect during a send still records the key and schedules the flush`() = runTest {
        val connection = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        sync.sendDelayMs = 1_000
        fake.nextSendResult = SendResult.Queued("01a1268a-e800-7000-8000-000000000000")
        forwarder(scope = connection).onPosted("k1") { snapshot() }
        runCurrent()

        connection.cancel()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(setOf("k1"), forwardedKeys.keys)
        assertEquals(1, scheduler.flushes)
    }

    @Test
    fun `a removal that did not go out keeps the key so reconcile sends it again`() = runTest {
        val f = forwarder()
        f.onPosted("k1") { snapshot() }
        runCurrent()

        fake.nextSendResult = SendResult.Dropped("01a1268a-e800-7000-8000-000000000000", "rate_limited")
        f.onRemoved("k1")
        runCurrent()
        assertEquals(setOf("k1"), forwardedKeys.keys)

        sync.failNextSend = java.io.IOException("hub down")
        f.onRemoved("k1")
        runCurrent()
        assertEquals(setOf("k1"), forwardedKeys.keys)

        fake.nextSendResult = SendResult.Sent("01a1268a-e800-7000-8000-000000000001")
        forwarder().reconcile { emptySet() }
        runCurrent()
        assertEquals(MessageTypes.NOTIFICATION_REMOVED, sentTypes.last())
        assertTrue(forwardedKeys.keys.isEmpty())
    }

    @Test
    fun `a key that had no recipients is not removed later`() = runTest {
        val f = forwarder()
        fake.nextSendResult = SendResult.NoRecipients
        f.onPosted("k1") { snapshot() }
        runCurrent()
        f.onRemoved("k1")
        runCurrent()
        assertEquals(listOf(MessageTypes.NOTIFICATION_POSTED), sentTypes)
        assertEquals(0, sync.fetches)
        assertTrue(signal.online.isEmpty())
    }

    @Test
    fun `a queued send schedules the outbox worker`() = runTest {
        val f = forwarder()
        fake.nextSendResult = SendResult.Queued("01a1268a-e800-7000-8000-000000000000")
        f.onPosted("k1") { snapshot() }
        runCurrent()
        assertEquals(1, scheduler.flushes)
        f.onRemoved("k1")
        runCurrent()
        assertEquals(2, scheduler.flushes)
        assertEquals(MessageTypes.NOTIFICATION_REMOVED, sentTypes.last())
        assertTrue("a queued send has no online list yet", signal.online.isEmpty())
    }

    @Test
    fun `the action window is told which devices were online when a notification was accepted`() = runTest {
        val f = forwarder()
        fake.nextSendResult = SendResult.Sent("01a1268a-e800-7000-8000-000000000000", setOf("mac-1"))
        f.onPosted("k1") { snapshot() }
        runCurrent()
        assertEquals(listOf(setOf("mac-1")), signal.online)
    }

    @Test
    fun `too large is retried once with a smaller budget`() = runTest {
        val cjk = "漢".repeat(4000)
        sync.tooLargeFirst = true
        val f = forwarder()
        f.onPosted("k1") {
            snapshot().copy(title = cjk, text = cjk, subText = cjk, rich = RichContent(bigText = cjk, summaryText = cjk))
        }
        runCurrent()
        assertEquals(1, sync.tooLargeBodies.size)
        assertEquals(1, fake.sent.size)
        assertTrue(fake.sent.single().body.toString().toByteArray().size <= NotificationMapper.FALLBACK_BODY_BYTES)
        assertTrue(sync.tooLargeBodies.single().toString().toByteArray().size > NotificationMapper.FALLBACK_BODY_BYTES)
        assertEquals(emptyList<String>(), logged)
    }

    @Test
    fun `piggyback fetches are coalesced`() = runTest {
        val f = forwarder()
        repeat(5) { i -> f.onPosted("k$i") { snapshot(key = "k$i") } }
        runCurrent()
        assertEquals(5, fake.sent.size)
        assertEquals(1, sync.fetches)
        advanceTimeBy(NotificationForwarder.FETCH_INTERVAL_MS)
        f.onPosted("late") { snapshot(key = "late") }
        runCurrent()
        assertEquals(2, sync.fetches)
    }

    @Test
    fun `a failing read does not stop the forwarder`() = runTest {
        val f = forwarder()
        f.onPosted("bad") { throw IllegalStateException("bad extras") }
        f.onPosted("k1") { snapshot() }
        runCurrent()
        assertEquals(1, fake.sent.size)
        assertEquals(listOf("notification_failed IllegalStateException"), logged)
    }

    @Test
    fun `a send that throws a checked exception does not wedge the key`() = runTest {
        val f = forwarder()
        sync.failNextSend = java.io.IOException("hub down")
        f.onPosted("k1") { snapshot(text = "1") }
        runCurrent()
        assertEquals(0, fake.sent.size)
        assertEquals(listOf("notification_failed IOException"), logged)

        advanceTimeBy(2_000)
        f.onPosted("k1") { snapshot(text = "2") }
        runCurrent()
        assertEquals(listOf("2"), fake.sent.indices.map { postedText(it) })
    }

    private class RecordingSignal : ActivitySignal {
        val online = mutableListOf<Set<String>>()
        var activity = 0

        override fun onForwarded(online: Set<String>) {
            this.online += online
        }

        override fun onActivity() {
            activity++
        }
    }

    /** Uploads that take [delayMs] and remember how many ran at once. */
    private class SlowUploader(private val delayMs: Long) : BlobUploader {
        var calls = 0
        var maxActive = 0
        private var active = 0

        override suspend fun upload(images: Map<ImageSlot, EncodedImage>): Map<ImageSlot, MessageBodies.BlobRef> {
            calls++
            active++
            maxActive = maxOf(maxActive, active)
            try {
                delay(delayMs)
            } finally {
                active--
            }
            return emptyMap()
        }
    }

    private class CountingSync(private val inner: FakeCaromSync) : CaromSync by inner {
        var fetches = 0
        var tooLargeFirst = false
        var failNextSend: Exception? = null
        var sendDelayMs = 0L
        var failFetch: Exception? = null
        val tooLargeBodies = mutableListOf<JsonObject>()

        override suspend fun fetchMessages(): FetchResult {
            fetches++
            failFetch?.let { throw it }
            return inner.fetchMessages()
        }

        override suspend fun send(
            type: String,
            body: JsonObject,
            replyTo: String?,
            replyToSender: String?,
            onlyTo: Set<String>?,
            collapse: Boolean,
            ttlS: Long?,
        ): SendResult {
            delay(sendDelayMs)
            failNextSend?.let {
                failNextSend = null
                throw it
            }
            if (tooLargeFirst && type == MessageTypes.NOTIFICATION_POSTED) {
                tooLargeFirst = false
                tooLargeBodies += body
                return SendResult.TooLarge
            }
            return inner.send(type, body, replyTo, replyToSender, onlyTo, collapse, ttlS)
        }
    }
}
