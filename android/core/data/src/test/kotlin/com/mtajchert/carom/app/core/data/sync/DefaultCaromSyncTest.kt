package com.mtajchert.carom.app.core.data.sync

import com.mtajchert.carom.app.core.hub.HubClient
import com.mtajchert.carom.app.core.hub.HubErrorCode
import com.mtajchert.carom.app.core.hub.HubException
import com.mtajchert.carom.app.core.hub.HubMessage
import com.mtajchert.carom.app.core.hub.HubSocketEvent
import com.mtajchert.carom.app.core.model.ConnectionStatus
import com.mtajchert.carom.app.core.protocol.DeviceKind
import com.mtajchert.carom.app.core.protocol.Envelopes
import com.mtajchert.carom.app.core.protocol.MessageBodies
import com.mtajchert.carom.app.core.protocol.MessageTypes
import com.mtajchert.carom.app.core.protocol.ReceiveRule
import com.mtajchert.carom.app.core.protocol.parseJsonOrNull
import com.mtajchert.carom.app.core.data.runtime.ForegroundSocketSession
import com.mtajchert.carom.app.core.data.runtime.LiveConnectionState
import com.mtajchert.carom.app.core.testing.hub.FakeHub
import com.mtajchert.carom.app.core.testing.runtime.FakeHubSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class DefaultCaromSyncTest {

    private fun clipboard(text: String): JsonObject =
        MessageBodies.toJson(MessageBodies.ClipboardSet.serializer(), MessageBodies.ClipboardSet(text = text, sensitive = false))

    private fun posted(key: String): JsonObject = MessageBodies.toJson(
        MessageBodies.NotificationPosted.serializer(),
        MessageBodies.NotificationPosted(key = key, app = MessageBodies.App("com.example", "Example"), title = "t", postedAt = 1, redacted = false),
    )

    @Test
    fun `setup and pairing give both devices the same key and a trusted directory`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")

        val phoneKey = phone.vault.load().currentKey!!
        val macKey = mac.vault.load().currentKey!!
        assertEquals(1L, macKey.kv)
        assertTrue(phoneKey.key.contentEquals(macKey.key))
        assertEquals(setOf(phone.id, mac.id), phone.directory.current.filter { it.trusted }.map { it.id }.toSet())
        assertEquals(setOf(phone.id, mac.id), mac.directory.current.filter { it.trusted }.map { it.id }.toSet())
        assertEquals("Mac", phone.directory.current.first { it.id == mac.id }.record!!.name)
        assertEquals(mac.state.enrollment!!.second, mac.id)
    }

    @Test
    fun `a clipboard item is routed, sealed, posted, received once and acknowledged`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")

        val sent = phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("hello"))
        assertTrue(sent is SendResult.Sent)
        assertEquals(OutboxState.SENT, phone.outbox.all.single().state)
        assertEquals(listOf(mac.id), phone.outbox.all.single().recipients)

        assertEquals(FetchResult.Fetched(handled = 1, dropped = 0), mac.sync.fetchMessages())
        val got = mac.received(MessageTypes.CLIPBOARD_SET).single()
        assertEquals("hello", MessageBodies.fromJson(MessageBodies.ClipboardSet.serializer(), got.payload.body)!!.text)
        assertEquals(got.payload.ts, mac.state.lastClipboard)
        assertEquals(0, h.hub.pendingFor(mac.id))

        // Delivering the same envelope again is a replay: dropped, but still acknowledged.
        val again = HubMessage(99, got.envelope.toJson())
        assertEquals(99L, mac.sync.process(listOf(again)))
        assertEquals(1, mac.received(MessageTypes.CLIPBOARD_SET).size)
    }

    @Test
    fun `a handler failing with an io error is not acknowledged and is delivered again`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("before"))
        phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("hello"))
        phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("after"))
        val handler = mac.handlers.getValue(MessageTypes.CLIPBOARD_SET)
        handler.failWith = IOException("disk")

        assertEquals(FetchResult.Failed(retryable = true), mac.sync.fetchMessages())
        // Only the message before the failed one is handled and acknowledged; the later one waits for it.
        assertEquals(2, h.hub.pendingFor(mac.id))
        assertEquals(listOf("before"), mac.received(MessageTypes.NOTIFICATION_POSTED).map { it.payload.body.getValue("key").toString().trim('"') })

        handler.failWith = null
        assertEquals(FetchResult.Fetched(handled = 2, dropped = 0), mac.sync.fetchMessages())
        assertEquals(0, h.hub.pendingFor(mac.id))
        assertEquals(1, handler.received.size)
        assertEquals(2, mac.received(MessageTypes.NOTIFICATION_POSTED).size)
    }

    @Test
    fun `a handler that keeps failing transiently is given up after a few attempts`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("poison"))
        mac.handlers.getValue(MessageTypes.CLIPBOARD_SET).failWith = IOException("disk")

        assertEquals(FetchResult.Failed(retryable = true), mac.sync.fetchMessages())
        assertEquals(FetchResult.Failed(retryable = true), mac.sync.fetchMessages())
        assertEquals(FetchResult.Fetched(handled = 1, dropped = 0), mac.sync.fetchMessages())
        assertEquals(0, h.hub.pendingFor(mac.id))
    }

    @Test
    fun `a handler failing with a programming error is acknowledged at once`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("bad"))
        mac.handlers.getValue(MessageTypes.CLIPBOARD_SET).failWith = IllegalStateException("bug")

        assertEquals(FetchResult.Fetched(handled = 1, dropped = 0), mac.sync.fetchMessages())
        assertEquals(0, h.hub.pendingFor(mac.id))
    }

    @Test
    fun `a live message after one held back is not acknowledged past it`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("held"))
        phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("k"))
        val pending = mac.rawClient().messages(10).messages
        val handler = mac.handlers.getValue(MessageTypes.CLIPBOARD_SET)
        handler.failWith = IOException("disk")

        assertNull(mac.sync.process(listOf(pending[0])))
        // Acking the later seq would also ack the held one, and handling it would reorder them.
        assertNull(mac.sync.process(listOf(pending[1])))
        assertEquals(0, mac.received(MessageTypes.NOTIFICATION_POSTED).size)

        handler.failWith = null
        assertEquals(FetchResult.Fetched(handled = 2, dropped = 0), mac.sync.fetchMessages())
        assertEquals(0, h.hub.pendingFor(mac.id))
        assertEquals(1, handler.received.size)
        assertEquals(1, mac.received(MessageTypes.NOTIFICATION_POSTED).size)
    }

    @Test
    fun `a message held on the live socket recovers without an outside fetch`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("held"))
        phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("k"))
        val pending = mac.rawClient().messages(10).messages
        val handler = mac.handlers.getValue(MessageTypes.CLIPBOARD_SET)
        handler.failWith = IOException("disk")
        val socket = FakeHubSocket()
        val session = ForegroundSocketSession(mac.sync, LiveConnectionState(), connect = { socket.takeUnless { it.closed } }, sleep = { handler.failWith = null })
        val job = backgroundScope.launch { session.run() }
        socket.send(HubSocketEvent.Open)
        pending.forEach { socket.send(HubSocketEvent.Message(it.seq, it.envelope)) }
        runCurrent()

        assertEquals(1, handler.received.size)
        assertEquals(1, mac.received(MessageTypes.NOTIFICATION_POSTED).size)
        assertEquals(0, h.hub.pendingFor(mac.id))
        job.cancel()
    }

    @Test
    fun `an incomplete fetch keeps the last sync time`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        mac.sync.fetchMessages()
        val synced = mac.state.lastSyncAt
        h.clock.advance(120_000)
        phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("held"))
        mac.handlers.getValue(MessageTypes.CLIPBOARD_SET).failWith = IOException("disk")

        assertEquals(FetchResult.Failed(retryable = true), mac.sync.fetchMessages())
        assertEquals(synced, mac.state.lastSyncAt)
        assertEquals(ConnectionStatus.IDLE, mac.sync.status.value)
    }

    @Test
    fun `a batch reads the directory once`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        repeat(5) { phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("n$it")) }

        mac.directoryReads = 0
        assertEquals(FetchResult.Fetched(handled = 5, dropped = 0), mac.sync.fetchMessages())
        assertEquals(1, mac.directoryReads)
    }

    @Test
    fun `live frames write the last sync time at most once a minute`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        repeat(3) { phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("n$it")) }
        val frames = mac.rawClient().messages(10).messages

        mac.sync.process(listOf(frames[0]))
        val first = mac.state.lastSyncAt
        assertNotNull(first)
        h.clock.advance(1_000)
        mac.sync.process(listOf(frames[1]))
        assertEquals(first, mac.state.lastSyncAt)
        h.clock.advance(60_000)
        mac.sync.process(listOf(frames[2]))
        assertEquals(h.clock.now(), mac.state.lastSyncAt)
    }

    @Test
    fun `a sent message reports which recipients are online`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        val laptop = h.join(phone, "Laptop")

        val none = phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("k1")) as SendResult.Sent
        assertEquals(emptySet<String>(), none.online)

        h.hub.onlineDevices += mac.id
        h.hub.onlineDevices += "dev_not_a_recipient"
        val one = phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("k2")) as SendResult.Sent
        assertEquals(setOf(mac.id), one.online)

        h.hub.onlineDevices += laptop.id
        val both = phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("k3")) as SendResult.Sent
        assertEquals(setOf(mac.id, laptop.id), both.online)
    }

    @Test
    fun `a stored receive rule is published and survives republishing`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")

        phone.receive = mapOf(MessageTypes.CLIPBOARD_SET to ReceiveRule.Only(listOf(phone.id)))
        assertTrue(phone.sync.publishOwnRecord())
        mac.sync.refreshDirectory()
        // The Mac is not in the allowed list, so the phone gets nothing from it.
        assertEquals(SendResult.NoRecipients, mac.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("x")))

        assertTrue(phone.sync.publishOwnRecord())
        mac.sync.refreshDirectory()
        assertEquals(SendResult.NoRecipients, mac.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("y")))

        phone.receive = mapOf(MessageTypes.CLIPBOARD_SET to ReceiveRule.Everyone)
        assertTrue(phone.sync.publishOwnRecord())
        mac.sync.refreshDirectory()
        assertTrue(mac.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("z")) is SendResult.Sent)
    }

    @Test
    fun `a phone record without the resync rule gets it added, and a desktop does not`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")

        phone.receive = mapOf(MessageTypes.CLIPBOARD_SET to ReceiveRule.Everyone)
        assertTrue(phone.sync.publishOwnRecord())
        mac.sync.refreshDirectory()
        val published = mac.directory.all().first { it.id == phone.id }.record!!.receive
        assertEquals(ReceiveRule.Everyone, published[MessageTypes.NOTIFICATION_RESYNC])
        assertEquals(ReceiveRule.Everyone, published[MessageTypes.CLIPBOARD_SET])

        assertTrue(mac.sync.publishOwnRecord())
        phone.sync.refreshDirectory()
        assertNull(phone.directory.all().first { it.id == mac.id }.record!!.receive[MessageTypes.NOTIFICATION_RESYNC])
    }

    @Test
    fun `a resync request is collapsed, and a posted copy without collapse keeps a one day ttl`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        phone.sync.refreshDirectory()
        mac.sync.refreshDirectory()

        assertTrue(mac.sync.send(MessageTypes.NOTIFICATION_RESYNC, JsonObject(emptyMap())) is SendResult.Sent)
        assertTrue(mac.sync.send(MessageTypes.NOTIFICATION_RESYNC, JsonObject(emptyMap())) is SendResult.Sent)
        phone.sync.fetchMessages()
        val requests = phone.received(MessageTypes.NOTIFICATION_RESYNC)
        assertEquals(1, requests.size) // the newer request replaced the queued one
        assertEquals(mac.id, requests.single().envelope.from)

        val copy = phone.sync.send(
            MessageTypes.NOTIFICATION_POSTED, posted("k1"),
            onlyTo = setOf(mac.id), collapse = false, ttlS = 86_400L,
        )
        assertTrue(copy is SendResult.Sent)
        val live = phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("k1"))
        assertTrue(live is SendResult.Sent)
        mac.sync.fetchMessages()
        val got = mac.received(MessageTypes.NOTIFICATION_POSTED)
        assertEquals(2, got.size) // the live post did not replace the copy
        assertNull(got[0].envelope.collapse)
        assertEquals(86_400L, got[0].envelope.ttlS)
        assertNotNull(got[1].envelope.collapse)
        assertEquals(2 * 86_400L, got[1].envelope.ttlS)
    }

    @Test
    fun `routing follows the receive rules of each record`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        // A phone receives no notifications, so a desktop has nobody to send them to.
        assertEquals(SendResult.NoRecipients, mac.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("k")))
        assertTrue(phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("k")) is SendResult.Sent)
        assertEquals(SendResult.NoRecipients, phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("x"), onlyTo = setOf("dev_nobody")))
    }

    @Test
    fun `network failures queue the message and a flush sends it later`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        h.join(phone, "Mac")
        h.hub.failures["POST /v1/messages"] = FakeHub.networkFailure()

        val result = phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("later"))
        assertTrue(result is SendResult.Queued)
        assertEquals(ConnectionStatus.OFFLINE, phone.sync.status.value)
        assertEquals(FlushResult(0, 0, 0, phone.outbox.all.single().nextAttemptAt), phone.sync.flushOutbox())

        h.clock.advance(60_000)
        val flush = phone.sync.flushOutbox()
        assertEquals(1, flush.sent)
        assertNull(flush.nextAttemptAt)
        assertEquals(ConnectionStatus.IDLE, phone.sync.status.value)
    }

    @Test
    fun `a flush stops at the first network failure and leaves the rest due`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        h.join(phone, "Mac")
        repeat(3) {
            h.hub.failures["POST /v1/messages"] = FakeHub.networkFailure()
            assertTrue(phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("item $it")) is SendResult.Queued)
        }
        h.clock.advance(60_000)
        h.hub.requests.clear()
        h.hub.failures["POST /v1/messages"] = FakeHub.networkFailure()

        val flush = phone.sync.flushOutbox()
        assertEquals(1, h.hub.requests.count { it == "POST /v1/messages" })
        assertEquals(0, flush.sent)
        assertTrue(flush.nextAttemptAt!! <= h.clock.now())

        // The two that were not tried go now; the failed one waits out its own backoff.
        assertEquals(2, phone.sync.flushOutbox().sent)
        h.clock.advance(60_000)
        assertEquals(1, phone.sync.flushOutbox().sent)
    }

    @Test
    fun `a flush stops at a retryable hub error too`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        h.join(phone, "Mac")
        repeat(3) {
            h.hub.failures["POST /v1/messages"] = FakeHub.networkFailure()
            assertTrue(phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("item $it")) is SendResult.Queued)
        }
        h.clock.advance(60_000)
        h.hub.requests.clear()
        h.hub.failures["POST /v1/messages"] = HubException.Http(503, HubErrorCode.UNAVAILABLE, null, null)

        val flush = phone.sync.flushOutbox()
        assertEquals(1, h.hub.requests.count { it == "POST /v1/messages" })
        assertEquals(0, flush.sent)
    }

    @Test
    fun `a send is stored at once while a flush waits on the network and goes out after it`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        h.hub.failures["POST /v1/messages"] = FakeHub.networkFailure()
        assertTrue(phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("older")) is SendResult.Queued)
        h.clock.advance(60_000)
        h.hub.requests.clear()
        val gate = CompletableDeferred<Unit>().also { phone.postGate = it }

        val flush = async { phone.sync.flushOutbox() }
        runCurrent()
        val send = async { phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("newer")) }
        runCurrent()
        // The flush is stuck in its post (the gate sits in front of the Hub); the new item is stored anyway.
        assertEquals(2, phone.outbox.all.count { it.state == OutboxState.PENDING })
        assertEquals(0, h.hub.requests.count { it == "POST /v1/messages" })

        gate.complete(Unit)
        assertEquals(1, flush.await().sent)
        assertTrue(send.await() is SendResult.Sent)
        assertEquals(2, h.hub.requests.count { it == "POST /v1/messages" })
        mac.sync.fetchMessages()
        assertEquals(listOf("older", "newer"), mac.received(MessageTypes.NOTIFICATION_POSTED).map { it.payload.body["key"].toString().trim('"') })
    }

    @Test
    fun `a send cancelled while another holds the outbox lock still releases its item`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        h.join(phone, "Mac")
        h.hub.failures["POST /v1/messages"] = FakeHub.networkFailure()
        assertTrue(phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("older")) is SendResult.Queued)
        h.clock.advance(60_000)
        val postGate = CompletableDeferred<Unit>().also { phone.postGate = it }
        val flush = async { phone.sync.flushOutbox() }
        runCurrent()
        val first = async { phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("first")) }
        runCurrent()
        // The second send holds the outbox lock while it reads the directory.
        val directoryGate = CompletableDeferred<Unit>().also { phone.directoryGate = it }
        val second = async { phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("second")) }
        runCurrent()

        first.cancel()
        runCurrent()
        phone.directoryGate = null
        directoryGate.complete(Unit)
        postGate.complete(Unit)
        flush.await()
        assertTrue(second.await() is SendResult.Sent)

        // Still claimed, a flush would skip "first" for good.
        assertEquals(1, phone.sync.flushOutbox().sent)
        assertEquals(0, phone.outbox.all.count { it.state == OutboxState.PENDING })
    }

    @Test
    fun `a post in flight during a wipe does not put its item back`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        h.join(phone, "Mac")
        val gate = CompletableDeferred<Unit>().also { phone.postGate = it }
        val send = async { phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("k")) }
        runCurrent()

        phone.sync.onRevoked()
        h.hub.failures["POST /v1/messages"] = FakeHub.networkFailure()
        gate.complete(Unit)
        send.await()
        assertTrue(phone.outbox.all.isEmpty())
    }

    @Test
    fun `server errors are retried and other client errors drop the message`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        h.join(phone, "Mac")
        h.hub.failures["POST /v1/messages"] = HubException.Http(503, HubErrorCode.UNAVAILABLE, null, null)
        assertTrue(phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("a")) is SendResult.Queued)
        h.hub.failures["POST /v1/messages"] = HubException.Http(400, HubErrorCode.BAD_REQUEST, null, null)
        assertEquals("bad_request", (phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("b")) as SendResult.Dropped).code)
    }

    @Test
    fun `409 inactive refreshes the directory and reseals for the rest under the same msg_id`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        val laptop = h.join(phone, "Laptop")
        mac.sync.refreshDirectory()
        // The laptop disappears behind the phone's back (its cache still lists it).
        laptop.sync.revoke(laptop.id)

        val result = phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("n1"))
        assertTrue(result is SendResult.Sent)
        val item = phone.outbox.all.single { it.type == MessageTypes.NOTIFICATION_POSTED }
        assertEquals(listOf(mac.id), item.recipients)
        assertEquals(item.msgId, Envelopes.parse(parseJsonOrNull(item.envelopeJson)).let { (it as com.mtajchert.carom.app.core.protocol.Outcome.Ok).value.msgId })

        mac.sync.fetchMessages()
        assertEquals(1, mac.received(MessageTypes.NOTIFICATION_POSTED).size)
    }

    @Test
    fun `revoking a device rekeys so it cannot read later messages`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        val laptop = h.join(phone, "Laptop")
        mac.sync.refreshDirectory()

        assertEquals(RevokeResult.Revoked, phone.sync.revoke(laptop.id))
        assertEquals(2L, phone.vault.load().currentKey!!.kv)
        assertEquals(setOf(phone.id, mac.id), h.hub.keyringVersions.single().boxes.keys)

        // The mac learns about the new key from the keyring and republishes its record.
        assertEquals(KeyringResult.Updated(listOf(2L)), mac.sync.checkKeyring())
        phone.sync.refreshDirectory()
        assertTrue(phone.directory.current.first { it.id == mac.id }.recordKv == 2L)

        assertTrue(phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("after rekey")) is SendResult.Sent)
        mac.sync.fetchMessages()
        assertEquals(2L, mac.received(MessageTypes.CLIPBOARD_SET).single().envelope.kv)
        // The revoked laptop never got kv 2, and the Hub no longer accepts its token.
        assertEquals(setOf(1L), laptop.vault.load().keysByKv.keys)
        assertEquals(FetchResult.Failed(retryable = false), laptop.sync.fetchMessages())
        assertEquals(ConnectionStatus.REJECTED, laptop.sync.status.value)
    }

    @Test
    fun `revoking this device wipes keys and local state`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        h.join(phone, "Mac")
        assertEquals(RevokeResult.RevokedSelf, phone.sync.revoke(phone.id))
        assertTrue(phone.vault.wiped)
        assertTrue(phone.wipedLocalState)
        assertEquals(ConnectionStatus.NOT_SET_UP, phone.sync.status.value)
        assertEquals(SendResult.NotPaired, phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("x")))
    }

    @Test
    fun `a reply is accepted from a recipient of the original message`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        val original = phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("k1")) as SendResult.Sent
        mac.sync.fetchMessages()

        val dismiss = MessageBodies.toJson(MessageBodies.NotificationDismiss.serializer(), MessageBodies.NotificationDismiss("k1"))
        val reply = mac.sync.send(MessageTypes.NOTIFICATION_DISMISS, dismiss, replyTo = original.msgId, replyToSender = phone.id)
        assertTrue(reply is SendResult.Sent)
        phone.sync.fetchMessages()
        assertEquals(original.msgId, phone.received(MessageTypes.NOTIFICATION_DISMISS).single().payload.replyTo)
    }

    @Test
    fun `a dismiss naming another key than the original notification is dropped`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        val original = phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("k1")) as SendResult.Sent
        phone.sync.send(MessageTypes.NOTIFICATION_POSTED, posted("k2"))
        mac.sync.fetchMessages()

        // SPEC §3.3 rule 7: the reply goes to k1's message but tries to dismiss k2.
        val dismiss = MessageBodies.toJson(MessageBodies.NotificationDismiss.serializer(), MessageBodies.NotificationDismiss("k2"))
        assertTrue(mac.sync.send(MessageTypes.NOTIFICATION_DISMISS, dismiss, replyTo = original.msgId, replyToSender = phone.id) is SendResult.Sent)
        assertEquals(FetchResult.Fetched(handled = 0, dropped = 1), phone.sync.fetchMessages())
        assertTrue(phone.received(MessageTypes.NOTIFICATION_DISMISS).isEmpty())
        assertEquals(0, h.hub.pendingFor(phone.id))
    }

    @Test
    fun `a dismiss replying to a message that was not a posted notification is dropped`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        val clip = phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("x")) as SendResult.Sent
        mac.sync.fetchMessages()

        val dismiss = MessageBodies.toJson(MessageBodies.NotificationDismiss.serializer(), MessageBodies.NotificationDismiss("k1"))
        mac.sync.send(MessageTypes.NOTIFICATION_DISMISS, dismiss, replyTo = clip.msgId, replyToSender = phone.id)
        phone.sync.fetchMessages()
        assertTrue(phone.received(MessageTypes.NOTIFICATION_DISMISS).isEmpty())
    }

    @Test
    fun `a message from a device not yet in the cache triggers one directory refresh`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        val laptop = h.join(mac, "Laptop") // the phone has not refreshed since
        assertTrue(phone.directory.current.none { it.id == laptop.id })

        assertTrue(laptop.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("from laptop")) is SendResult.Sent)
        phone.sync.fetchMessages()
        assertEquals(1, phone.received(MessageTypes.CLIPBOARD_SET).size)
    }

    @Test
    fun `a device that leaves without the user noticing is reported`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        val macId = mac.id
        // An older or buggy client deletes itself without the rekey SPEC §5.4 asks for.
        mac.rawClient().revoke(HubClient.SELF)
        phone.sync.refreshDirectory()
        h.clock.advance(DefaultCaromSync.REMOVAL_GRACE_MS)
        phone.sync.refreshDirectory()
        assertEquals(listOf(NoticeText.DeviceRemovedNoRekey("Mac", macId)), phone.state.notices)
    }

    @Test
    fun `stale clipboard items are dropped but acknowledged`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac", kind = DeviceKind.DESKTOP)
        phone.sync.send(MessageTypes.CLIPBOARD_SET, clipboard("old"))
        mac.state.lastClipboard = h.clock.now() + 1
        assertEquals(FetchResult.Fetched(handled = 0, dropped = 1), mac.sync.fetchMessages())
        assertEquals(0, h.hub.pendingFor(mac.id))
    }

    @Test
    fun `withheld caps are left out of the record and republished when they change`() = runTest {
        val h = SyncHarness(this)
        val phone = h.setUp()
        val mac = h.join(phone, "Mac")
        val actionTypes = setOf(MessageTypes.NOTIFICATION_ACTION, MessageTypes.MEDIA_COMMAND)
        fun phoneRecord() = phone.directory.current.first { it.id == phone.id }.record!!
        fun macSeesPhone() = mac.directory.current.first { it.id == phone.id }.record!!
        val tap = MessageBodies.toJson(
            MessageBodies.NotificationAction.serializer(),
            MessageBodies.NotificationAction("k1", MessageBodies.ActionRef.Answer),
        )

        assertTrue(phoneRecord().caps.containsAll(actionTypes))
        // Nothing changed, so a refresh must not publish again.
        val before = phoneRecord().updated
        phone.sync.refreshDirectory()
        assertEquals(before, phoneRecord().updated)

        // The setting went Off while the record was last published with the action caps; a refresh fixes it.
        phone.withheldCaps = actionTypes
        phone.sync.refreshDirectory()
        mac.sync.refreshDirectory()
        assertTrue(phoneRecord().caps.none { it in actionTypes })
        assertTrue(macSeesPhone().caps.none { it in actionTypes })
        assertEquals(SendResult.NoRecipients, mac.sync.send(MessageTypes.NOTIFICATION_ACTION, tap))

        phone.withheldCaps = emptySet()
        assertTrue(phone.sync.publishOwnRecord())
        mac.sync.refreshDirectory()
        assertTrue(macSeesPhone().caps.containsAll(actionTypes))
    }
}
