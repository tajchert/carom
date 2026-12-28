package com.mtajchert.carom.app.feature.notifications.impl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

class ListenerBackstopTest {
    private val logged = mutableListOf<Exception>()
    private val handler = listenerBackstop { logged += it }

    @Test
    fun `an exception is logged and an error is rethrown`() {
        val exception = IllegalStateException()
        handler.handleException(EmptyCoroutineContext, exception)
        assertEquals(listOf<Exception>(exception), logged)

        val error = OutOfMemoryError()
        assertSame(error, assertThrows(OutOfMemoryError::class.java) { handler.handleException(EmptyCoroutineContext, error) })
    }
}
