package com.mtajchert.carom.app.core.data.sync

import com.mtajchert.carom.app.core.protocol.QrPayload
import com.mtajchert.carom.app.core.protocol.QrUri
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class EnrollmentTest {

    @Test
    fun `a paired device refuses to set up or join again and keeps its identity`() = runTest {
        val harness = SyncHarness(this)
        val phone = harness.setUp()
        val mac = harness.join(phone, "Mac")
        val identity = phone.vault.load().identity!!
        val token = phone.vault.load().deviceToken

        val setup = QrUri.parse(QrUri.buildSetup(harness.hub.url, harness.hub.setupToken)) as QrPayload.Setup
        assertEquals(EnrollmentResult.Failed(EnrollmentError.ALREADY_PAIRED), phone.enrollment.setUpNewHub(setup, "Phone"))

        val (invite, _) = mac.enrollment.createInvite()
        val pair = QrUri.parse(invite!!.uri) as QrPayload.Pair
        assertEquals(EnrollmentResult.Failed(EnrollmentError.ALREADY_PAIRED), phone.enrollment.join(pair, "Phone"))

        assertEquals(identity.deviceId, phone.vault.load().identity!!.deviceId)
        assertEquals(token, phone.vault.load().deviceToken)
        assertEquals(2, harness.hub.activeDeviceIds.size)
    }
}
