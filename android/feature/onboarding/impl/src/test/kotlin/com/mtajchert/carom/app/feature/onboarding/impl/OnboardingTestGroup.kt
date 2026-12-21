package com.mtajchert.carom.app.feature.onboarding.impl

import androidx.lifecycle.SavedStateHandle
import com.mtajchert.carom.app.core.data.repository.SessionRepository
import com.mtajchert.carom.app.core.data.sync.CaromSync
import com.mtajchert.carom.app.core.data.sync.Clock
import com.mtajchert.carom.app.core.data.sync.Enrollment
import com.mtajchert.carom.app.core.data.sync.HubProvider
import com.mtajchert.carom.app.core.model.SessionState
import com.mtajchert.carom.app.core.protocol.QrUri
import com.mtajchert.carom.app.core.testing.hub.FakeHub
import com.mtajchert.carom.app.core.testing.repository.FakeUserPreferencesRepository
import com.mtajchert.carom.app.core.testing.security.InMemorySecretVault
import com.mtajchert.carom.app.core.testing.sync.FakeCaromSync
import com.mtajchert.carom.app.core.testing.sync.InMemorySyncState
import com.mtajchert.carom.app.feature.onboarding.api.IncomingLink
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map

/** Counts record publishes on top of [FakeCaromSync]. */
class CountingSync(private val fake: FakeCaromSync = FakeCaromSync()) : CaromSync by fake {
    var published = 0
    override suspend fun publishOwnRecord(): Boolean {
        published++
        return true
    }
}

/** One device on the shared [FakeHub]: a real [Enrollment] over in-memory stores. */
class TestDevice(hub: FakeHub, clock: Clock) {
    val vault = InMemorySecretVault()
    val state = InMemorySyncState()
    val sync = CountingSync()
    val hubProvider = HubProvider { state.enrollment?.let { (url, _, _) -> hub.factory.client(url) { vault.load().deviceToken } } }
    val enrollment = Enrollment(vault, hub.factory, hubProvider, state, sync, clock)
    val preferences = FakeUserPreferencesRepository()
    val codeForwarding = FakeCodeForwardingAccess()
    val incomingLink = IncomingLink()

    /** Paired once the vault is complete, like the real repository. */
    val session = object : SessionRepository {
        override val session: Flow<SessionState> = vault.contents.filterNotNull().map { c ->
            val identity = c.identity
            val key = c.currentKey
            if (c.isComplete && identity != null && key != null) {
                SessionState.Paired(hub.url, identity.deviceId, preferences.current.deviceName, key.kv)
            } else {
                SessionState.NotPaired
            }
        }
    }

    fun onboarding(defaultName: String = "Pixel 9", savedState: SavedStateHandle = SavedStateHandle()) =
        OnboardingViewModel(enrollment, preferences, sync, DeviceNameProvider { defaultName }, codeForwarding, incomingLink, session, savedState)
}

fun FakeHub.setupUri(): String = QrUri.buildSetup(url, setupToken)
