package com.mtajchert.carom.app.core.data.runtime

import com.mtajchert.carom.app.core.data.sync.CaromSync
import com.mtajchert.carom.app.core.data.sync.FlushResult
import com.mtajchert.carom.app.core.data.sync.SyncLog
import com.mtajchert.carom.app.core.hub.HubSocketEvent
import com.mtajchert.carom.app.core.testing.runtime.FakeHubSocket
import com.mtajchert.carom.app.core.testing.sync.FakeCaromSync
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundRoundTest {
    private val fake = FakeCaromSync()
    private val flushGate = CompletableDeferred<Unit>()
    private val sync = object : CaromSync by fake {
        override suspend fun flushOutbox(): FlushResult {
            flushGate.await()
            return fake.flushOutbox()
        }
    }

    @Test
    fun `the socket opens while the outbox is still being flushed`() = runTest {
        var sessions = 0
        val job = backgroundScope.launch {
            foregroundRound(sync, SyncLog.NONE) {
                sessions++
                awaitCancellation()
            }
        }
        runCurrent()
        assertEquals(1, sessions)
        assertEquals(0, fake.directoryRefreshes)

        flushGate.complete(Unit)
        runCurrent()
        assertEquals(1, fake.flushes)
        assertEquals(1, fake.directoryRefreshes)
        assertTrue(job.isActive)
        job.cancel()
    }

    @Test
    fun `forgetting the hub closes the live socket and pairing again reopens it`() = runTest {
        val state = LiveConnectionState()
        val sockets = mutableListOf<FakeHubSocket>()
        val paired = MutableStateFlow(true)
        backgroundScope.launch {
            whilePaired(paired) {
                ForegroundSocketSession(FakeCaromSync(), state, connect = { FakeHubSocket().also { sockets += it } }).run()
            }
        }
        runCurrent()
        sockets.single().send(HubSocketEvent.Open)
        runCurrent()
        assertTrue(state.connected.value)

        paired.value = false
        runCurrent()
        assertTrue(sockets.single().closed)
        assertFalse(state.connected.value)

        paired.value = true
        runCurrent()
        assertEquals(2, sockets.size)
    }
}
