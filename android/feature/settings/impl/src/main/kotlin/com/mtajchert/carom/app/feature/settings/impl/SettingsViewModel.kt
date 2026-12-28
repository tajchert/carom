package com.mtajchert.carom.app.feature.settings.impl

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mtajchert.carom.app.core.data.repository.SessionRepository
import com.mtajchert.carom.app.core.data.repository.UserPreferencesRepository
import com.mtajchert.carom.app.core.data.sync.AndroidDeviceProfileProvider
import com.mtajchert.carom.app.core.data.sync.CaromSync
import com.mtajchert.carom.app.core.data.sync.LocalDeviceProfileProvider
import com.mtajchert.carom.app.core.domain.RemoveDeviceUseCase
import com.mtajchert.carom.app.core.domain.RemoveOutcome
import com.mtajchert.carom.app.core.domain.RenameOutcome
import com.mtajchert.carom.app.core.domain.RenameThisDeviceUseCase
import com.mtajchert.carom.app.core.domain.SetActionsFromMacUseCase
import com.mtajchert.carom.app.core.model.ActionsFromMac
import com.mtajchert.carom.app.core.model.SessionState
import com.mtajchert.carom.app.feature.notifications.api.CodeForwardingAccess
import com.mtajchert.carom.app.feature.notifications.api.CodeForwardingState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import javax.inject.Inject
import javax.inject.Named

enum class SettingsMessage { RENAMED_OFFLINE, NAME_EMPTY, NAME_TOO_LONG, LEAVE_FAILED, FAILED }

@Immutable
data class SettingsUiState(
    val loading: Boolean = true,
    val paired: Boolean = false,
    val deviceName: String = "",
    val forwardingPaused: Boolean = false,
    val forwardOnlyWhenLocked: Boolean = false,
    val hubUrl: String? = null,
    val deviceId: String? = null,
    val appVersion: String = "",
    val actionsFromMac: ActionsFromMac = ActionsFromMac.AFTER_NOTIFICATION,
    val actionWindowMinutes: Int = ActionsFromMac.DEFAULT_WINDOW_MINUTES,
    /** Hidden while [CodeForwardingState.UNSUPPORTED] (below Android 15). */
    val codeForwarding: CodeForwardingState = CodeForwardingState.UNSUPPORTED,
    val busy: Boolean = false,
    val message: SettingsMessage? = null,
    /** Leaving failed (the Hub may be gone): offer to forget it on this phone only. */
    val canForgetHub: Boolean = false,
    /** This device left its Hub; the screen should close. */
    val left: Boolean = false,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val preferences: UserPreferencesRepository,
    session: SessionRepository,
    profile: LocalDeviceProfileProvider,
    private val renameThisDevice: RenameThisDeviceUseCase,
    private val removeDevice: RemoveDeviceUseCase,
    private val setActionsFromMac: SetActionsFromMacUseCase,
    private val codeForwardingAccess: CodeForwardingAccess,
    private val sync: CaromSync,
    @param:Named(AndroidDeviceProfileProvider.APP_VERSION) private val appVersion: String,
) : ViewModel() {

    private data class Transient(
        val busy: Boolean = false,
        val message: SettingsMessage? = null,
        val left: Boolean = false,
        val canForget: Boolean = false,
    )

    private val transient = MutableStateFlow(Transient())

    // Not observable: re-read whenever the screen resumes (the pairing screen is its own activity).
    private val codeForwarding = MutableStateFlow(codeForwardingAccess.state())

    // The profile resolves the default name (the phone model) when the user never set one.
    private val prefsWithName = preferences.userPreferences.map { it to profile.profile().name }

    val uiState: StateFlow<SettingsUiState> = combine(prefsWithName, session.session, transient, codeForwarding) { (prefs, name), s, t, codes ->
        val paired = s as? SessionState.Paired
        SettingsUiState(
            loading = s == SessionState.Loading,
            paired = paired != null,
            deviceName = name,
            forwardingPaused = prefs.forwardingPaused,
            forwardOnlyWhenLocked = prefs.forwardOnlyWhenLocked,
            actionsFromMac = prefs.actionsFromMac,
            actionWindowMinutes = prefs.actionWindowMinutes,
            codeForwarding = codes,
            hubUrl = paired?.hubUrl,
            deviceId = paired?.deviceId,
            appVersion = appVersion,
            busy = t.busy,
            message = t.message,
            canForgetHub = t.canForget,
            left = t.left,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState(appVersion = appVersion))

    fun refreshCodeForwarding() {
        codeForwarding.value = codeForwardingAccess.state()
    }

    fun codeForwardingIntent(context: Context): Intent = codeForwardingAccess.enableIntent(context)

    fun setForwardingPaused(paused: Boolean) {
        viewModelScope.launch { preferences.setForwardingPaused(paused) }
    }

    fun setForwardOnlyWhenLocked(enabled: Boolean) {
        viewModelScope.launch { preferences.setForwardOnlyWhenLocked(enabled) }
    }

    /** Saves the choice and republishes the record: Off removes the action types from `caps`. */
    fun chooseActionsFromMac(mode: ActionsFromMac) {
        viewModelScope.launch { setActionsFromMac(mode) }
    }

    fun chooseActionWindow(minutes: Int) {
        viewModelScope.launch { preferences.setActionWindowMinutes(minutes) }
    }

    fun rename(name: String) = work {
        when (renameThisDevice(name)) {
            RenameOutcome.RENAMED -> Transient()
            RenameOutcome.SAVED_OFFLINE -> Transient(message = SettingsMessage.RENAMED_OFFLINE)
            RenameOutcome.EMPTY -> Transient(message = SettingsMessage.NAME_EMPTY)
            RenameOutcome.TOO_LONG -> Transient(message = SettingsMessage.NAME_TOO_LONG)
        }
    }

    /** "Leave hub": revoke this device (SPEC §5.4) and wipe; a Hub that already refused us only wipes. */
    fun leaveHub() = work {
        val selfId = uiState.value.deviceId ?: return@work Transient(left = true)
        when (removeDevice(selfId)) {
            RemoveOutcome.LEFT -> Transient(left = true)
            RemoveOutcome.FAILED -> Transient(message = SettingsMessage.LEAVE_FAILED, canForget = true)
            // Not reachable for our own id; treat as done.
            RemoveOutcome.REMOVED, RemoveOutcome.REMOVED_REKEY_PENDING -> Transient(left = true)
        }
    }

    /**
     * "Forget this Hub on this phone", offered after leaving failed: wipes keys and local state
     * like a revocation, without telling the Hub, which still lists this device.
     */
    fun forgetHub() = work {
        sync.onRevoked()
        Transient(left = true)
    }

    fun messageShown() = transient.update { it.copy(message = null) }

    private fun work(block: suspend () -> Transient) {
        if (transient.value.busy) return
        transient.update { it.copy(busy = true, message = null) }
        viewModelScope.launch {
            val result = try {
                block()
            } catch (_: IOException) {
                // The Keystore can be unreadable for a moment (VaultUnavailableException).
                Transient(message = SettingsMessage.FAILED)
            } finally {
                transient.update { it.copy(busy = false) }
            }
            transient.update { result.copy(canForget = result.canForget || it.canForget) }
        }
    }
}
