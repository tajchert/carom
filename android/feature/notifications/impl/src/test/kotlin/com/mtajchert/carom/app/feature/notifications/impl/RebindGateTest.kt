package com.mtajchert.carom.app.feature.notifications.impl

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RebindGateTest {
    @Test
    fun `a disconnect by the system makes one best-effort rebind request until the listener connects again`() {
        val gate = RebindGate()
        assertTrue(gate.onDisconnected(accessGranted = true))
        assertFalse("no second request while one is pending", gate.onDisconnected(accessGranted = true))
        gate.onConnected()
        assertTrue(gate.onDisconnected(accessGranted = true))
    }

    @Test
    fun `no rebind once access was revoked`() {
        assertFalse(RebindGate().onDisconnected(accessGranted = false))
    }

    @Test
    fun `our own unbind does not request a second rebind`() {
        val gate = RebindGate()
        gate.onRequested()
        assertFalse(gate.onDisconnected(accessGranted = true))
    }
}
