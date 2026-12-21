package com.mtajchert.carom.app.core.data.repository

import com.mtajchert.carom.app.core.data.sync.DirectoryStore
import com.mtajchert.carom.app.core.data.sync.RemovalSummary
import com.mtajchert.carom.app.core.datastore.UserPreferencesDataSource
import com.mtajchert.carom.app.core.database.dao.RecentItemDao
import com.mtajchert.carom.app.core.model.DeviceKind
import com.mtajchert.carom.app.core.model.DeviceSummary
import com.mtajchert.carom.app.core.model.RecentItem
import com.mtajchert.carom.app.core.model.RecentItemKind
import com.mtajchert.carom.app.core.model.SessionState
import com.mtajchert.carom.app.core.security.SecretVault
import com.mtajchert.carom.app.core.security.VaultUnavailableException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import java.io.IOException
import javax.inject.Inject
import com.mtajchert.carom.app.core.protocol.DeviceKind as WireDeviceKind

/** Whether this device is paired, derived from the secret vault and the stored Hub URL. */
interface SessionRepository {
    val session: Flow<SessionState>
}

class DefaultSessionRepository @Inject constructor(
    private val vault: SecretVault,
    private val preferences: UserPreferencesDataSource,
) : SessionRepository {
    override val session: Flow<SessionState> = combine(
        vault.contents.filterNotNull().onStart { vault.loadWhenReadable() },
        preferences.userPreferences,
    ) { contents, prefs ->
        val identity = contents.identity
        val key = contents.currentKey
        val hub = if (identity != null && contents.isComplete) repairHubUrl(identity.deviceId, contents.hubUrl, prefs.hubUrl) else prefs.hubUrl
        if (identity == null || key == null || contents.deviceToken == null || hub == null) {
            SessionState.NotPaired
        } else {
            SessionState.Paired(hubUrl = hub, deviceId = identity.deviceId, deviceName = prefs.deviceName, kv = key.kv)
        }
    }

    /**
     * Keeps the Hub URL in both stores for a complete vault: restores the preference after a crash
     * between the vault write and the preference write, and backfills the vault on older installs.
     */
    private suspend fun repairHubUrl(deviceId: String, inVault: String?, inPrefs: String?): String? {
        if (inPrefs == null && inVault != null) preferences.setEnrollment(inVault, deviceId)
        if (inVault == null && inPrefs != null) {
            try {
                vault.update { if (it.identity?.deviceId == deviceId && it.hubUrl == null) it.copy(hubUrl = inPrefs) else it }
            } catch (_: IOException) {
                // Best effort; retried on the next start.
            }
        }
        return inPrefs ?: inVault
    }
}

/**
 * Loads the vault, retrying with capped backoff while the Keystore cannot read it. Nothing new is
 * emitted meanwhile, so the app stays on its loading state instead of crashing or showing "not paired".
 */
internal suspend fun SecretVault.loadWhenReadable() {
    var backoff = VAULT_RETRY_START_MS
    while (true) {
        try {
            load()
            return
        } catch (_: VaultUnavailableException) {
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(VAULT_RETRY_MAX_MS)
        }
    }
}

private const val VAULT_RETRY_START_MS = 1_000L
private const val VAULT_RETRY_MAX_MS = 30_000L

/** The device list (docs/CLIENTS.md "Device settings screen"), from the directory cache. */
interface DeviceRepository {
    val devices: Flow<List<DeviceSummary>>
}

class DefaultDeviceRepository @Inject constructor(
    private val directory: DirectoryStore,
    private val vault: SecretVault,
) : DeviceRepository {
    override val devices: Flow<List<DeviceSummary>> = combine(
        directory.observe(),
        vault.contents.onStart { vault.loadWhenReadable() },
    ) { entries, contents ->
        val selfId = contents?.identity?.deviceId
        entries.map { e ->
            DeviceSummary(
                id = e.id,
                name = e.record?.name,
                kind = e.record?.kind?.toModel(),
                platform = e.record?.platform,
                lastSeen = e.lastSeen,
                isSelf = e.id == selfId,
                trusted = e.trusted,
            )
        }
    }

    private fun WireDeviceKind.toModel(): DeviceKind = when (this) {
        WireDeviceKind.PHONE -> DeviceKind.PHONE
        WireDeviceKind.DESKTOP -> DeviceKind.DESKTOP
        WireDeviceKind.CLI -> DeviceKind.CLI
    }
}

/** Home's activity list. */
interface RecentItemsRepository {
    fun latest(limit: Int = 20): Flow<List<RecentItem>>
}

class DefaultRecentItemsRepository @Inject constructor(
    private val dao: RecentItemDao,
) : RecentItemsRepository {
    override fun latest(limit: Int): Flow<List<RecentItem>> = dao.observeLatest(limit).map { rows ->
        rows.mapNotNull { row ->
            val kind = RecentItemKind.entries.firstOrNull { it.name == row.kind } ?: return@mapNotNull null
            if (kind == RecentItemKind.DEVICE_REMOVED) {
                val (device, revoker) = RemovalSummary.decode(row.summary)
                RecentItem(row.id, kind, device, row.deviceId, row.at, actor = revoker)
            } else {
                RecentItem(row.id, kind, row.summary, row.deviceId, row.at)
            }
        }
    }
}
