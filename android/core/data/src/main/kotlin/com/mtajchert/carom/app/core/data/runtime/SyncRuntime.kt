package com.mtajchert.carom.app.core.data.runtime

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.mtajchert.carom.app.core.data.repository.SessionRepository
import com.mtajchert.carom.app.core.data.sync.CaromSync
import com.mtajchert.carom.app.core.data.sync.HubProvider
import com.mtajchert.carom.app.core.data.sync.SentListener
import com.mtajchert.carom.app.core.data.sync.SyncLog
import com.mtajchert.carom.app.core.data.sync.WipeHook
import com.mtajchert.carom.app.core.data.work.SyncWorkScheduler
import com.mtajchert.carom.app.core.hub.HubClient
import com.mtajchert.carom.app.core.hub.HubClientFactory
import com.mtajchert.carom.app.core.hub.HubSocket
import com.mtajchert.carom.app.core.model.SessionState
import com.mtajchert.carom.app.core.security.SecretVault
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** Work that starts with the app process; bound with `@IntoSet`. */
fun interface SyncStartHook {
    fun onAppStart()
}

/** Whether the notification listener is enabled for this app (docs/CLIENTS.md "Permissions"). */
fun interface NotificationAccess {
    fun isGranted(): Boolean
}

class AndroidNotificationAccess @Inject constructor(
    @ApplicationContext private val context: Context,
) : NotificationAccess {
    override fun isGranted(): Boolean =
        context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)
}

/** Opens a socket for the enrolled Hub, or returns null when this device is not paired. */
@Singleton
class HubSocketOpener @Inject constructor(
    private val vault: SecretVault,
    private val hubProvider: HubProvider,
    private val factory: HubClientFactory,
) {
    suspend fun open(): HubSocket? {
        val token = vault.load().takeIf { it.isComplete }?.deviceToken ?: return null
        val client: HubClient = hubProvider.client() ?: return null
        return factory.socket(client.baseUrl, token)
    }
}

/**
 * Opens the WebSocket while the app is visible and paired, and closes it in the background or on a
 * wipe (docs/CLIENTS.md "Connection policy (phone)"). On every foreground it also sends what is
 * queued and refreshes the directory (which checks the keyring and pending removals).
 */
@Singleton
class ForegroundSync @Inject constructor(
    private val sync: CaromSync,
    private val state: LiveConnectionState,
    private val opener: HubSocketOpener,
    private val session: SessionRepository,
    private val log: SyncLog,
) : DefaultLifecycleObserver {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + loggingHandler(log, "foreground_failed"))
    private var job: Job? = null

    override fun onStart(owner: LifecycleOwner) {
        if (job?.isActive == true) return
        job = scope.launch {
            whilePaired(session.session.map { it is SessionState.Paired }) {
                foregroundRound(sync, log) { ForegroundSocketSession(sync, state, connect = opener::open, log = log).run() }
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        job?.cancel()
        job = null
    }
}

/** Runs [block] while [paired] is true: a wipe (forgetting the Hub) cancels it, pairing again restarts it. */
internal suspend fun whilePaired(paired: Flow<Boolean>, block: suspend () -> Unit) {
    paired.distinctUntilChanged().collectLatest { if (it) block() }
}

/**
 * Opens the live socket ([session]) without waiting for the catch-up: sending what is queued and
 * refreshing the directory. A message that arrives first and needs the refresh is held back and
 * redelivered rather than dropped (`DefaultCaromSync`), so the order does not matter.
 */
internal suspend fun foregroundRound(sync: CaromSync, log: SyncLog, session: suspend () -> Unit) = coroutineScope {
    launch {
        // The socket session retries on its own; a failed catch-up must not stop it.
        try {
            sync.flushOutbox()
            sync.refreshDirectory()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.log("foreground_catch_up_failed", e.javaClass.simpleName)
        }
    }
    session()
}

/** Logs an uncaught exception by class name only, instead of crashing the process. */
internal fun loggingHandler(log: SyncLog, event: String) = CoroutineExceptionHandler { _, e ->
    log.log(event, e.javaClass.simpleName)
}

/** Piggyback fetch after a successful send, unless the live socket already delivers replies. */
class PiggybackFetch @Inject constructor(
    private val scheduler: SyncWorkScheduler,
    private val live: LiveConnectionState,
) : SentListener {
    override fun onSent() {
        if (!live.connected.value) scheduler.scheduleFetch()
    }
}

/** Cancels scheduled sync work when the device leaves its group. */
class CancelWorkOnWipe @Inject constructor(
    private val scheduler: SyncWorkScheduler,
) : WipeHook {
    override suspend fun beforeWipe(client: HubClient?) = scheduler.cancelAll()
}

/** Called once from `Application.onCreate`: foreground socket observer and start hooks. */
@Singleton
class SyncRuntime @Inject constructor(
    private val foreground: ForegroundSync,
    private val startHooks: Set<@JvmSuppressWildcards SyncStartHook>,
) {
    private var started = false

    fun start() {
        if (started) return
        started = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(foreground)
        startHooks.forEach { it.onAppStart() }
    }
}
