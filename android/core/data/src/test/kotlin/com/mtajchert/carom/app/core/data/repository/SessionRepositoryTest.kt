package com.mtajchert.carom.app.core.data.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.mtajchert.carom.app.core.datastore.UserPreferencesDataSource
import com.mtajchert.carom.app.core.model.SessionState
import com.mtajchert.carom.app.core.protocol.Identity
import com.mtajchert.carom.app.core.security.SecretVault
import com.mtajchert.carom.app.core.security.VaultContents
import com.mtajchert.carom.app.core.security.VaultUnavailableException
import com.mtajchert.carom.app.core.testing.security.InMemorySecretVault
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class SessionRepositoryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val identity = Identity.generate()
    private val paired = VaultContents(identity = identity, deviceToken = "t").withGroupKey(1, ByteArray(32), now = 0)

    private fun TestScope.preferences(): UserPreferencesDataSource =
        UserPreferencesDataSource(PreferenceDataStoreFactory.create(scope = backgroundScope) { File(temp.root, "session.preferences_pb") })

    @Test
    fun `an unreadable vault keeps the session loading and retries until it opens`() = runTest {
        val prefs = preferences()
        prefs.setEnrollment("https://hub.test", identity.deviceId)
        val vault = FlakyVault(InMemorySecretVault(paired), failures = 3)
        val first = async { DefaultSessionRepository(vault, prefs).session.first() }

        advanceTimeBy(5_000)
        assertFalse(first.isCompleted)
        assertEquals(3, vault.attempts)
        assertEquals(SessionState.Paired("https://hub.test", identity.deviceId, null, 1), first.await())
        assertEquals(4, vault.attempts)
    }

    private class FlakyVault(private val inner: SecretVault, private val failures: Int) : SecretVault by inner {
        var attempts = 0

        override suspend fun load(): VaultContents {
            if (attempts++ < failures) throw VaultUnavailableException(IOException("keystore busy"))
            return inner.load()
        }
    }
}
