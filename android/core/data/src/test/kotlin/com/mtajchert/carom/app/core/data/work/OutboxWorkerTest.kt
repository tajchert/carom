package com.mtajchert.carom.app.core.data.work

import androidx.work.ExistingWorkPolicy
import com.mtajchert.carom.app.core.data.sync.CaromSync
import com.mtajchert.carom.app.core.data.sync.FlushResult
import com.mtajchert.carom.app.core.testing.sync.FakeCaromSync
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutboxWorkerTest {
    private val fake = FakeCaromSync()
    private var next = FlushResult(0, 0, 0, null)
    private val sync = object : CaromSync by fake {
        override suspend fun flushOutbox(): FlushResult = next
    }

    @Test
    fun `a new request never cancels a running flush or resets its backoff`() {
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, WorkManagerSyncScheduler.OUTBOX_POLICY)
    }

    @Test
    fun `a round that sent nothing does not fetch`() = runTest {
        assertFalse(flushOutbox(sync))
        assertEquals(0, fake.fetches)

        next = FlushResult(sent = 2, dropped = 0, remaining = 0, nextAttemptAt = null)
        assertFalse(flushOutbox(sync))
        assertEquals(1, fake.fetches)
    }

    @Test
    fun `pending items ask for a retry`() = runTest {
        next = FlushResult(sent = 0, dropped = 0, remaining = 1, nextAttemptAt = 1L)
        assertTrue(flushOutbox(sync))
    }
}
