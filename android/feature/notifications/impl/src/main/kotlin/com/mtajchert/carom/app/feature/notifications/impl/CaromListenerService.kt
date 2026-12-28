package com.mtajchert.carom.app.feature.notifications.impl

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.ComponentName
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.mtajchert.carom.app.feature.notifications.impl.actions.ActiveCallTracker
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import com.mtajchert.carom.app.feature.notifications.impl.codes.ListenerReconnector
import com.mtajchert.carom.app.feature.notifications.impl.codes.RedactionPrompt
import com.mtajchert.carom.app.feature.notifications.impl.media.MediaBridge
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Carom's notification listener (docs/CLIENTS.md "Notifications"). The system binds it while
 * notification access is granted; there is no other long-running service.
 *
 * Callbacks arrive on the main thread and only enqueue into a [NotificationForwarder]; reading
 * the notification, filtering, Room and the network all run on [Dispatchers.Default]/IO in a
 * scope that lives exactly as long as the listener connection.
 */
@AndroidEntryPoint
class CaromListenerService : NotificationListenerService() {

    @Inject lateinit var forwarderFactory: NotificationForwarder.Factory

    @Inject lateinit var extractor: RichExtractor

    @Inject lateinit var bridge: ActiveNotificationsBridge

    @Inject lateinit var mediaBridge: MediaBridge

    @Inject lateinit var redactionPrompt: RedactionPrompt

    @Inject lateinit var callTracker: ActiveCallTracker

    private var scope: CoroutineScope? = null
    private var forwarder: NotificationForwarder? = null
    private val rebind = RebindGate()

    private val control = object : ActiveNotificationsBridge.Listener {
        override fun isActive(key: String): Boolean = try {
            getActiveNotifications(arrayOf(key))?.any { it.key == key } == true
        } catch (_: SecurityException) {
            false // access was revoked between the check and the call
        }

        override fun cancel(key: String) {
            try {
                cancelNotification(key)
            } catch (_: SecurityException) {
                Log.i(TAG, "dismiss_unavailable")
            }
        }

        override fun find(key: String): StatusBarNotification? = try {
            getActiveNotifications(arrayOf(key))?.firstOrNull { it.key == key }
        } catch (_: SecurityException) {
            null // access was revoked between the check and the call
        }

        override fun reconnect() {
            Log.i(TAG, "listener_rebind")
            rebind.onRequested()
            try {
                requestUnbind()
                requestRebind(component())
            } catch (_: RuntimeException) {
                Log.i(TAG, "listener_rebind_failed")
            }
        }

        override fun resync(requester: String) {
            val f = forwarder ?: return
            f.resync(requester) {
                try {
                    val ranking = currentRanking
                    activeNotifications.orEmpty()
                        .filter { it.packageName != packageName }
                        .sortedByDescending { it.postTime }
                        .take(NotificationForwarder.RESYNC_MAX)
                        .map { snapshot(it, ranking) }
                } catch (_: SecurityException) {
                    null // access was revoked
                } catch (_: RuntimeException) {
                    null // the binder went away
                }
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        rebind.onConnected()
        scope?.cancel()
        val onError = listenerBackstop { Log.i(TAG, "listener_failed ${it.javaClass.simpleName}") }
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + onError)
        scope = newScope
        val env = AndroidForwardingEnvironment()
        val f = forwarderFactory.create(newScope, env)
        forwarder = f
        bridge.attach(control)
        mediaBridge.start(newScope, env)
        // Media that is already playing when the listener (re)connects.
        newScope.launch { activeNotificationsOrEmpty().forEach(mediaBridge::onPosted) }
        // A call or player that was already showing before we connected holds the window now.
        activeNotificationsOrEmpty().forEach { if (it.packageName != packageName) callTracker.onPosted(it) }
        // Notifications posted while we were not bound (reboot, app update, process death) reach the Mac now,
        // as silent resync copies.
        f.catchUp {
            try {
                val ranking = currentRanking
                activeNotifications.orEmpty()
                    .filter { it.packageName != packageName }
                    .sortedBy { it.postTime }
                    .map { sbn -> NotificationForwarder.Active(sbn.key, sbn.postTime) { read(sbn, ranking) } }
            } catch (_: SecurityException) {
                null // access was revoked
            } catch (_: RuntimeException) {
                null // the binder went away
            }
        }
        // Removals that happened while we were not bound (reconnect, process death) are sent now.
        f.reconcile {
            try {
                activeNotifications?.mapTo(HashSet()) { it.key }
            } catch (_: SecurityException) {
                null // access was revoked; keep the keys for the next connection
            } catch (_: RuntimeException) {
                null // the binder went away before we read the list
            }
        }
    }

    override fun onListenerDisconnected() {
        stop()
        super.onListenerDisconnected()
        // The system unbinds a listener on its own at times (low memory, an update of the notification
        // service). Asking to be bound again is best effort: the platform only honours requestRebind
        // after a requestUnbind, so after a system unbind it likely does nothing, and the listener
        // returns when the system binds it again. Not asked when access was revoked or one is pending.
        if (rebind.onDisconnected(accessGranted())) {
            Log.i(TAG, "listener_rebind")
            try {
                requestRebind(component())
            } catch (_: RuntimeException) {
                Log.i(TAG, "listener_rebind_failed")
            }
        }
    }

    private fun component() = ComponentName(this, CaromListenerService::class.java)

    private fun accessGranted(): Boolean = try {
        getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(component()) == true
    } catch (_: RuntimeException) {
        false
    }

    override fun onDestroy() {
        stop()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap?) {
        val f = forwarder ?: return
        // Cheapest possible check on the main thread; everything else happens on the consumer.
        if (sbn.packageName == packageName) return
        mediaBridge.onPosted(sbn)
        callTracker.onPosted(sbn)
        f.onPosted(sbn.key) { read(sbn, rankingMap ?: currentRanking) }
    }

    private fun read(sbn: StatusBarNotification, map: RankingMap?): NotificationSnapshot =
        snapshot(sbn, map).also {
            // Android 15+ hid the content: offer code forwarding (spec §5.2). No content is passed on.
            if (it.redacted) redactionPrompt.onRedacted()
        }

    private fun snapshot(sbn: StatusBarNotification, map: RankingMap?): NotificationSnapshot {
        val ranking = Ranking()
        return extractor.extract(sbn, ranking.takeIf { map?.getRanking(sbn.key, it) == true })
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) = onNotificationPosted(sbn, null)

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap?) {
        mediaBridge.onRemoved(sbn)
        callTracker.onRemoved(sbn.key)
        forwarder?.onRemoved(sbn.key)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) = onNotificationRemoved(sbn, null)

    private fun activeNotificationsOrEmpty(): List<StatusBarNotification> = try {
        activeNotifications?.toList().orEmpty()
    } catch (_: SecurityException) {
        emptyList() // access was revoked
    } catch (_: RuntimeException) {
        emptyList() // the binder went away
    }

    private fun stop() {
        bridge.detach(control)
        mediaBridge.stop()
        // No removals arrive while unbound, so holds taken now would never be released.
        callTracker.releaseAll()
        forwarder = null
        scope?.cancel()
        scope = null
    }

    private inner class AndroidForwardingEnvironment : ForwardingEnvironment {
        private val keyguard = getSystemService(KeyguardManager::class.java)

        override val ownPackage: String = packageName

        override fun isScreenLocked(): Boolean = keyguard?.isKeyguardLocked == true

        override fun log(event: String, detail: String?) {
            Log.i(TAG, if (detail == null) event else "$event $detail")
        }
    }

    private companion object {
        const val TAG = "CaromListener"
    }
}

/**
 * Decides whether a listener disconnect asks, best effort, for the system to bind again: not when
 * access was revoked, and not while a rebind is still pending (our own unbind, or one already
 * requested), so disconnects never pile up rebind requests.
 */
internal class RebindGate {
    @Volatile private var pending = false

    fun onConnected() {
        pending = false
    }

    /** We unbind and rebind ourselves; the disconnect that follows must not request another rebind. */
    fun onRequested() {
        pending = true
    }

    /** True when the caller should request a rebind now. */
    fun onDisconnected(accessGranted: Boolean): Boolean {
        if (!accessGranted || pending) return false
        pending = true
        return true
    }
}

/**
 * Lets the `notification.dismiss@1` handler reach the connected listener, if any. The listener
 * attaches itself while the system has it bound.
 */
@javax.inject.Singleton
class ActiveNotificationsBridge @Inject constructor() : ListenerReconnector {
    interface Listener {
        fun isActive(key: String): Boolean
        fun cancel(key: String)

        /** The live notification for [key], or null when it is gone or access was revoked. */
        fun find(key: String): StatusBarNotification? = null

        /** Unbinds and rebinds the listener so Android re-reads its access to codes. */
        fun reconnect() {}

        /** Re-sends what is showing to [requester] (`notification.resync@1`). */
        fun resync(requester: String) = Unit
    }

    @Volatile
    private var listener: Listener? = null

    fun attach(l: Listener) {
        listener = l
    }

    fun detach(l: Listener) {
        if (listener === l) listener = null
    }

    /** Cancels [key] if it is still showing. Returns false when nothing was cancelled. */
    fun dismiss(key: String): Boolean {
        val l = listener ?: return false
        if (!l.isActive(key)) return false
        l.cancel(key)
        return true
    }

    /** Asks the connected listener to answer a resync from [requester]; false when none is connected. */
    fun resync(requester: String): Boolean {
        val l = listener ?: return false
        l.resync(requester)
        return true
    }

    /** The live notification for [key] from the connected listener, or null when none is connected or it is gone. */
    fun find(key: String): StatusBarNotification? = listener?.find(key)

    override fun reconnect(): Boolean {
        val l = listener ?: return false
        l.reconnect()
        return true
    }
}

/**
 * An uncaught exception in one launched job would otherwise end the process. An [Error] is rethrown:
 * after an OOM, a live process with a dead forwarder would be worse than a crash.
 */
internal fun listenerBackstop(log: (Exception) -> Unit) = CoroutineExceptionHandler { _, e ->
    if (e !is Exception) throw e
    log(e)
}
