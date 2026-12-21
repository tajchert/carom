package com.mtajchert.carom.app.core.data.sync

import com.mtajchert.carom.app.core.hub.DeviceCredentials
import com.mtajchert.carom.app.core.hub.HubClient
import com.mtajchert.carom.app.core.hub.HubClientFactory
import com.mtajchert.carom.app.core.hub.HubErrorCode
import com.mtajchert.carom.app.core.hub.HubException
import com.mtajchert.carom.app.core.hub.HubSocket
import com.mtajchert.carom.app.core.hub.HubTokenProvider
import com.mtajchert.carom.app.core.protocol.Identity
import com.mtajchert.carom.app.core.protocol.QrPayload
import com.mtajchert.carom.app.core.protocol.QrUri
import com.mtajchert.carom.app.core.security.SecretVault
import com.mtajchert.carom.app.core.security.VaultContents
import com.mtajchert.carom.app.core.security.VaultUnavailableException
import com.mtajchert.carom.app.core.testing.hub.FakeHub
import com.mtajchert.carom.app.core.testing.security.InMemorySecretVault
import com.mtajchert.carom.app.core.testing.sync.FakeCaromSync
import com.mtajchert.carom.app.core.testing.sync.InMemorySyncState
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class EnrollmentTest {
    private val clock = TestClock()
    private val hub = FakeHub(now = { clock.now() })
    private val repeatableHub = RepeatableSetupHub(hub)
    private val vault = InMemorySecretVault()
    private val state = InMemorySyncState()

    /** A fresh Enrollment over the same stores, as after a process restart. */
    private fun enrollment() = Enrollment(vault, repeatableHub, { null }, state, FakeCaromSync(), clock)

    private fun setupCode(hubUrl: String = hub.url) = QrUri.parse(QrUri.buildSetup(hubUrl, hub.setupToken)) as QrPayload.Setup

    @Test
    fun `a setup whose response was lost is repeated with the same identity`() = runTest {
        repeatableHub.dropNextSetupResponse = true
        assertEquals(EnrollmentResult.Failed(EnrollmentError.UNREACHABLE), enrollment().setUpNewHub(setupCode(), "Phone"))
        val claimedBy = hub.activeDeviceIds.single()
        assertEquals(claimedBy, vault.load().pendingSetup!!.identity.deviceId)
        assertNull(vault.load().identity)

        assertEquals(EnrollmentResult.Enrolled(claimedBy), enrollment().setUpNewHub(setupCode(), "Phone"))
        val contents = vault.load()
        assertEquals(claimedBy, contents.identity!!.deviceId)
        assertTrue(contents.isComplete)
        assertNull(contents.pendingSetup)
        assertEquals(listOf(claimedBy), hub.activeDeviceIds)
    }

    @Test
    fun `a repeated setup matches the pending identity by Hub origin`() = runTest {
        assertTrue(sameHub("https://Hub.Example.com/", "https://hub.example.com"))
        assertTrue(sameHub("HTTPS://hub.example.com:443/carom/", "https://hub.example.com/carom"))
        assertFalse(sameHub("https://hub.example.com", "https://other.example.com"))
        assertFalse(sameHub("https://hub.example.com:8443", "https://hub.example.com"))

        repeatableHub.dropNextSetupResponse = true
        enrollment().setUpNewHub(setupCode(hub.url.uppercase() + "/"), "Phone")
        val claimedBy = hub.activeDeviceIds.single()
        assertEquals(EnrollmentResult.Enrolled(claimedBy), enrollment().setUpNewHub(setupCode(), "Phone"))
    }

    @Test
    fun `a spent setup token is told apart from a Hub that is already set up`() = runTest {
        fun refusing(reason: String?) = object : HubClientFactory by hub.factory {
            override fun client(baseUrl: String, tokenProvider: HubTokenProvider): HubClient {
                val inner = hub.factory.client(baseUrl, tokenProvider)
                return object : HubClient by inner {
                    override suspend fun setup(setupToken: String, signPub: String, kxPub: String): DeviceCredentials =
                        throw HubException.Http(
                            409,
                            HubErrorCode.CONFLICT,
                            "conflict",
                            buildJsonObject {
                                put("error", buildJsonObject { put("code", "conflict") })
                                reason?.let { put("reason", it) }
                            },
                        )
                }
            }
        }
        val spent = Enrollment(vault, refusing("setup_token_spent"), { null }, state, FakeCaromSync(), clock)
        assertEquals(EnrollmentResult.Failed(EnrollmentError.SETUP_TOKEN_SPENT), spent.setUpNewHub(setupCode(), "Phone"))
        val taken = Enrollment(vault, refusing(null), { null }, state, FakeCaromSync(), clock)
        assertEquals(EnrollmentResult.Failed(EnrollmentError.ALREADY_SET_UP), taken.setUpNewHub(setupCode(), "Phone"))
    }

    @Test
    fun `setup stores the Hub URL with the identity`() = runTest {
        enrollment().setUpNewHub(setupCode(), "Phone")
        assertEquals(hub.url, vault.load().hubUrl)
    }

    @Test
    fun `a complete vault that lost its Hub URL is not reported as already paired`() = runTest {
        val dead = Identity.generate()
        vault.update { it.copy(identity = dead, deviceToken = "t").withGroupKey(1, ByteArray(32), 0) }
        val result = enrollment().setUpNewHub(setupCode(), "Phone")
        assertTrue(result.toString(), result is EnrollmentResult.Enrolled)
        assertNotEquals(dead.deviceId, vault.load().identity!!.deviceId)
    }

    @Test
    fun `an unreadable vault fails enrolment as try again instead of throwing`() = runTest {
        val unreadable = object : SecretVault by vault {
            override suspend fun load(): VaultContents = throw VaultUnavailableException(IOException("keystore busy"))
        }
        val enrollment = Enrollment(unreadable, repeatableHub, { null }, state, FakeCaromSync(), clock)
        assertEquals(EnrollmentResult.Failed(EnrollmentError.UNREACHABLE), enrollment.setUpNewHub(setupCode(), "Phone"))
        assertEquals(emptyList<String>(), hub.activeDeviceIds)
    }

    @Test
    fun `setting up a different hub replaces the pending identity`() = runTest {
        repeatableHub.dropNextSetupResponse = true
        enrollment().setUpNewHub(setupCode(), "Phone")
        val first = vault.load().pendingSetup!!

        enrollment().setUpNewHub(setupCode("https://other.test"), "Phone")
        val second = vault.load().pendingSetup!!
        assertEquals("https://other.test", second.hubUrl)
        assertNotEquals(first.identity.deviceId, second.identity.deviceId)
    }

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

    /**
     * [FakeHub] plus the repeat rule of `POST /v1/setup`: the same token and `sign_pub` as the device that claimed the
     * Hub, while it is the only device, succeed again. Can drop a response after the Hub committed.
     */
    private class RepeatableSetupHub(private val hub: FakeHub) : HubClientFactory {
        var dropNextSetupResponse = false
        private var claimed: Pair<String, DeviceCredentials>? = null

        override fun client(baseUrl: String, tokenProvider: HubTokenProvider): HubClient {
            val inner = hub.factory.client(baseUrl, tokenProvider)
            return object : HubClient by inner {
                override suspend fun setup(setupToken: String, signPub: String, kxPub: String): DeviceCredentials {
                    claimed?.let { (pub, credentials) ->
                        if (pub == signPub && setupToken == hub.setupToken && hub.activeDeviceIds == listOf(credentials.deviceId)) return credentials
                    }
                    val credentials = inner.setup(setupToken, signPub, kxPub)
                    claimed = signPub to credentials
                    if (dropNextSetupResponse) {
                        dropNextSetupResponse = false
                        throw FakeHub.networkFailure()
                    }
                    return credentials
                }
            }
        }

        override fun socket(baseUrl: String, token: String): HubSocket = hub.factory.socket(baseUrl, token)
    }
}
