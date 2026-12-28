package com.mtajchert.carom.app.feature.notifications.impl

import com.mtajchert.carom.app.core.data.repository.UserPreferencesRepository
import com.mtajchert.carom.app.core.data.runtime.ActivitySignal
import com.mtajchert.carom.app.core.data.sync.CaromSync
import com.mtajchert.carom.app.core.data.sync.SendResult
import com.mtajchert.carom.app.core.data.work.SyncWorkScheduler
import com.mtajchert.carom.app.core.model.AppForwardingMode
import com.mtajchert.carom.app.core.protocol.MessageBodies
import com.mtajchert.carom.app.core.protocol.MessageTypes
import com.mtajchert.carom.app.core.security.VaultUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/** What the forwarder needs from the platform; [CaromListenerService] supplies the Android one. */
interface ForwardingEnvironment {
    val ownPackage: String

    fun isScreenLocked(): Boolean

    fun now(): Long = System.currentTimeMillis()

    /** Codes and ids only; never content. */
    fun log(event: String, detail: String? = null) = Unit
}

/**
 * The phone side of notification mirroring (V2 spec §5.1).
 *
 * Listener callbacks only enqueue (O(1) on the main thread). One consumer coroutine in [scope]
 * hands each event, still unread, to a per-key worker. Everything stops when [scope] is cancelled
 * (the listener disconnected).
 *
 * **Per-key ordering.** `msg_id` is assigned when a message is sent, so two sends for one key
 * must never overlap: a slow image upload could otherwise let an older state reach the Mac after
 * a newer one. Each key has at most one worker. The worker takes the newest state (earlier ones
 * that were not yet started are discarded without being read), reads it, runs the filters, waits
 * for the throttle window, and only then loads its images (bounded by [IMAGE_LOAD_TIMEOUT_MS]),
 * uploads and sends; then it looks at the next state. A removal replaces whatever is waiting and
 * runs after the send in flight. Different keys run in parallel; uploads are bounded by
 * [BlobUploader].
 *
 * Sending goes through [CaromSync.send], which routes, seals and stores in the outbox; a queued
 * message is left to WorkManager. `removed` is sent only for keys this phone forwarded; they are
 * kept in Room ([ForwardedKeys]) so a removal is still sent after a listener reconnect or a
 * process restart, and [reconcile] catches removals that happened while the listener was gone.
 */
class NotificationForwarder(
    private val scope: CoroutineScope,
    private val sync: CaromSync,
    private val scheduler: SyncWorkScheduler,
    private val apps: NotificationAppsRepository,
    private val preferences: UserPreferencesRepository,
    private val forwarded: ForwardedKeys,
    private val env: ForwardingEnvironment,
    private val throttle: UpdateThrottle = UpdateThrottle(),
    private val images: ImageLoader = ImageLoader.None,
    private val uploader: BlobUploader = BlobUploader.None,
    private val activity: ActivitySignal,
    private val filtered: FilteredKeys,
) {
    private sealed interface Event {
        class Posted(val key: String, val read: suspend () -> NotificationSnapshot?) : Event
        class Removed(val key: String) : Event
        class Reconcile(val activeKeys: () -> Set<String>?) : Event
        class CatchUp(val active: () -> List<Active>?) : Event
        class Resync(val requester: String, val active: () -> List<NotificationSnapshot>?) : Event
    }

    private sealed interface Work {
        /** [catchUp]: shown before the listener connected; sent as a resync copy, never alerting. */
        class Post(val read: suspend () -> NotificationSnapshot?, val catchUp: Boolean = false, val attempt: Int = 0) : Work

        data object Remove : Work
    }

    /** A post that passed the filters, its images loaded, ready to upload and send. */
    private class Prepared(
        val n: NotificationSnapshot,
        val appName: String,
        val hide: Boolean,
        val images: Map<ImageSlot, EncodedImage>,
        val traits: UpdateThrottle.Traits,
        val hash: String,
    )

    /** The newest waiting [Work] of one key and whether its worker is running. Guarded by [lock]. */
    private class Slot {
        var work: Work? = null
        var running = false

        /** Wakes a worker that waits for the throttle window: a newer state may skip the wait. */
        val wake = Channel<Unit>(Channel.CONFLATED)
    }

    /** A notification that is showing when the listener connects; [read] runs on its key's worker. */
    class Active(val key: String, val read: suspend () -> NotificationSnapshot?)

    private val events = Channel<Event>(Channel.UNLIMITED)

    private val lock = Any()
    private val slots = HashMap<String, Slot>()

    /** Posts waiting to be tried again after [VaultUnavailableException], by key. Guarded by [lock]. */
    private val retries = HashMap<String, Work.Post>()

    /** Image loads that timed out and still hold a thread, by key. Guarded by [lock]. */
    private val stuckLoads = HashMap<String, Job>()

    private val fetchLock = Any()
    private var lastFetchAt = Long.MIN_VALUE / 2
    private var fetchJob: Job? = null

    init {
        scope.launch {
            for (event in events) {
                try {
                    handle(event)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Any failure (an IOException from the hub, a GeneralSecurityException from the keystore) is
                    // logged and the loop goes on: a worker that died here would leave its slot marked running,
                    // and every later state of this key would wait for it forever.
                    env.log("notification_failed", e.javaClass.simpleName)
                }
            }
        }
    }

    /**
     * Called on the listener's thread; [read] runs later on [key]'s worker, off the main thread,
     * and not at all when a newer state of [key] arrives first.
     */
    fun onPosted(key: String, read: suspend () -> NotificationSnapshot?) {
        events.trySend(Event.Posted(key, read))
    }

    fun onRemoved(key: String) {
        events.trySend(Event.Removed(key))
    }

    /**
     * After the listener (re)connects: sends `removed` for every forwarded key that is no longer
     * showing. [activeKeys] runs on the consumer; null means the list could not be read.
     */
    fun reconcile(activeKeys: () -> Set<String>?) {
        events.trySend(Event.Reconcile(activeKeys))
    }

    /**
     * After the listener (re)connects: sends what was posted while it was not bound (a reboot, an
     * app update, process death) as SPEC §4.4 resync copies to every desktop, so the Mac adds them
     * without alerting. Only keys this phone neither forwarded nor saw and filtered; the resync
     * filters apply. [active] runs on the consumer, oldest first; null means the list could not be read.
     */
    fun catchUp(active: () -> List<Active>?) {
        events.trySend(Event.CatchUp(active))
    }

    private suspend fun caughtUp(active: () -> List<Active>?) {
        val list = active() ?: return
        val known = forwarded.all() + filtered.all()
        for (a in list.filter { it.key !in known }.takeLast(RESYNC_MAX)) submit(a.key, Work.Post(a.read, catchUp = true))
    }

    /** Runs on [key]'s worker; a newer state or a removal waiting for the key supersedes the copy. */
    private suspend fun caughtUpOne(slot: Slot, work: Work.Post) {
        val n = work.read() ?: return
        if (synchronized(lock) { slot.work != null }) return
        resyncOne(onlyTo = null, n, requested = false)
    }

    private suspend fun handle(event: Event) {
        when (event) {
            is Event.Posted -> submit(event.key, Work.Post(event.read))
            is Event.Removed -> submit(event.key, Work.Remove)
            is Event.Resync -> resynced(event.requester, event.active)
            is Event.CatchUp -> caughtUp(event.active)
            is Event.Reconcile -> event.activeKeys()?.let { active ->
                filtered.retain(active)
                for (key in forwarded.all() - active) submit(key, Work.Remove)
            }
        }
    }

    /**
     * Answers `notification.resync@1` (SPEC §4.4): sends [requester] a `resync` copy of each
     * active notification that passes the usual filters. Runs beside the live pipeline, since up to
     * [RESYNC_MAX] sends can take a while. [active] runs on the consumer, newest first; null means
     * the list could not be read.
     */
    fun resync(requester: String, active: () -> List<NotificationSnapshot>?) {
        events.trySend(Event.Resync(requester, active))
    }

    private suspend fun resynced(requester: String, active: () -> List<NotificationSnapshot>?) {
        val list = active() ?: return
        scope.launch {
            for (n in list.take(RESYNC_MAX)) {
                try {
                    resyncOne(setOf(requester), n)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    env.log("resync_failed", e.javaClass.simpleName)
                }
            }
        }
    }

    /**
     * Sends a resync copy of [n] to [onlyTo], or to every desktop when null. [requested]: a desktop
     * asked for it, unlike the catch-up, which keeps what it skips out of later catch-ups too.
     */
    private suspend fun resyncOne(onlyTo: Set<String>?, n: NotificationSnapshot, requested: Boolean = true) {
        val admitted = when (val a = admission(n, requested)) {
            is Admission.Admitted -> a
            is Admission.Skipped -> {
                if (!requested) filtered.add(n.key)
                return
            }
        }
        // Only the per-app icons: they come from the convergent cache; message-scoped images are skipped.
        val sources = n.imageSources.filterKeys { it.convergent && (!admitted.hide || it == ImageSlot.AppIcon) }
        val encoded = loadImages(n.key, sources)
        val refs = if (encoded.isEmpty()) emptyMap() else uploader.upload(encoded)
        val work = Prepared(n.copy(imageSources = emptyMap()), admitted.label, admitted.hide, encoded, UpdateThrottle.Traits(), hash = "")
        withContext(NonCancellable) {
            val result = sendBody(work, refs, NotificationMapper.MAX_BODY_BYTES, resync = true, onlyTo)
                .let { if (it == SendResult.TooLarge) sendBody(work, refs, NotificationMapper.FALLBACK_BODY_BYTES, resync = true, onlyTo) else it }
            // The Mac may now show this key, so a later removal must reach it.
            if (result is SendResult.Sent || result is SendResult.Queued) forwarded.add(n.key, env.now())
            after(result)
        }
    }

    private sealed interface Admission {
        class Admitted(val label: String, val hide: Boolean) : Admission
        class Skipped(val reason: SkipReason) : Admission
    }

    /** The filters and per-app mode shared by live posts and resync. */
    private suspend fun admission(n: NotificationSnapshot, requested: Boolean): Admission {
        NotificationFilter.structural(n, env.ownPackage)?.let { return Admission.Skipped(it) }
        val app = apps.recordSeen(n.packageName, n.appLabel, env.now())
        val prefs = preferences.userPreferences.first()
        // A requested resync is explicit, so "only when the screen is locked" does not apply.
        val onlyWhenLocked = prefs.forwardOnlyWhenLocked && !requested
        val skip = NotificationFilter.policy(
            mode = app.mode,
            paused = prefs.forwardingPaused,
            onlyWhenLocked = onlyWhenLocked,
            screenLocked = onlyWhenLocked && env.isScreenLocked(),
        ) ?: NotificationFilter.ongoing(n, app.forwardOngoing)
        if (skip != null) return Admission.Skipped(skip)
        return Admission.Admitted(app.label, hide = app.mode == AppForwardingMode.HIDE_CONTENT)
    }

    /** Reads [work] and runs the filters; null when there is nothing to send. Runs on [key]'s worker. */
    private suspend fun admitted(key: String, work: Work.Post): Pending? {
        val n = work.read() ?: return null
        return when (val a = admission(n, requested = false)) {
            is Admission.Admitted -> {
                filtered.remove(key)
                Pending(n, a.label, a.hide)
            }
            is Admission.Skipped -> {
                filtered.add(key)
                // A key the Mac may show turned into one that is not forwarded (an answered call is now a
                // call in progress): withdraw it; a newer state still waiting was already dropped. Only for
                // ongoing, so pausing or unlocking the phone does not clear what the Mac already shows.
                if (a.reason == SkipReason.ONGOING && forwarded.contains(key)) sendRemoved(key)
                null
            }
        }
    }

    private class Pending(val n: NotificationSnapshot, val appName: String, val hide: Boolean) {
        val traits = UpdateThrottle.Traits(
            progressComplete = n.rich.progress?.complete == true,
            callType = n.rich.call?.type,
        )
    }

    private suspend fun prepare(p: Pending): Prepared {
        // Hide content shows the app icon only: nothing else is loaded, let alone uploaded.
        val sources = if (p.hide) p.n.imageSources.filterKeys { it == ImageSlot.AppIcon } else p.n.imageSources
        val encoded = loadImages(p.n.key, sources)
        val plain = NotificationMapper.posted(p.n, p.appName, p.hide)
        return Prepared(
            n = p.n.copy(imageSources = emptyMap()),
            appName = p.appName,
            hide = p.hide,
            images = encoded,
            traits = p.traits,
            hash = NotificationMapper.contentHash(plain, encoded),
        )
    }

    /**
     * Loads [sources] of [key], giving up after [IMAGE_LOAD_TIMEOUT_MS]: a slow content provider must
     * not hold this key's send, or its later states, forever. A blocked load cannot be interrupted and
     * keeps its thread, so while one of [key] is still stuck, later states go out without images.
     */
    private suspend fun loadImages(key: String, sources: Map<ImageSlot, ImageSource>): Map<ImageSlot, EncodedImage> {
        if (sources.isEmpty()) return emptyMap()
        if (synchronized(lock) { key in stuckLoads }) {
            env.log("notification_images_skipped")
            return emptyMap()
        }
        val load = scope.async { runCatching { images.load(sources) } }
        val result = withTimeoutOrNull(IMAGE_LOAD_TIMEOUT_MS) { load.await() }
        if (result == null) {
            load.cancel()
            synchronized(lock) { stuckLoads[key] = load }
            load.invokeOnCompletion { synchronized(lock) { stuckLoads.remove(key, load) } }
            env.log("notification_images_timeout")
            return emptyMap()
        }
        return result.getOrThrow()
    }

    /** Makes [work] the newest state of [key] and starts the key's worker if none is running. */
    private fun submit(key: String, work: Work) {
        var start = false
        val slot = synchronized(lock) {
            retries.remove(key)
            val s = slots.getOrPut(key) { Slot() }
            // A catch-up copy never replaces a live state already waiting.
            if (work is Work.Post && work.catchUp && s.work != null) return
            s.work = work
            if (!s.running) {
                s.running = true
                start = true
            }
            s
        }
        if (start) launchWorker(key, slot) else slot.wake.trySend(Unit)
    }

    private fun launchWorker(key: String, slot: Slot) {
        scope.launch {
            while (true) {
                val work = synchronized(lock) {
                    slot.work ?: run {
                        slot.running = false
                        slots.remove(key)
                        null
                    }
                } ?: break
                try {
                    if (claim(slot, work)) {
                        when (work) {
                            Work.Remove -> {
                                filtered.remove(key)
                                sendRemoved(key)
                            }
                            is Work.Post -> if (work.catchUp) {
                                caughtUpOne(slot, work)
                            } else {
                                admitted(key, work)?.let { if (throttled(key, slot, it)) sendPosted(prepare(it)) }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: VaultUnavailableException) {
                    // The Keystore was slow or unreadable, which is not "not paired": try this state again.
                    env.log("notification_failed", e.javaClass.simpleName)
                    if (work is Work.Post && work.attempt < VAULT_RETRIES) retryLater(key, work)
                } catch (e: Exception) {
                    // Any failure (an IOException from the hub, a GeneralSecurityException from the keystore) is
                    // logged and the loop goes on: a worker that died here would leave its slot marked running,
                    // and every later state of this key would wait for it forever.
                    env.log("notification_failed", e.javaClass.simpleName)
                }
            }
        }
    }

    /** Submits [work] again after [VAULT_RETRY_MS] unless a newer state or a removal of [key] came first. */
    private fun retryLater(key: String, work: Work.Post) {
        synchronized(lock) { retries[key] = work }
        scope.launch {
            delay(VAULT_RETRY_MS)
            if (synchronized(lock) { retries.remove(key, work) }) {
                submit(key, Work.Post(work.read, work.catchUp, work.attempt + 1))
            }
        }
    }

    /**
     * Waits for [key]'s throttle window. True when [p] is still the newest state when the window
     * ends (trailing edge); false when a newer state arrived meanwhile and replaces it, since that
     * one may be a completed progress bar or a call change that skips the wait. Also false when a
     * removal of [key] is already waiting: the notification is gone, so nothing is loaded or sent.
     */
    private suspend fun throttled(key: String, slot: Slot, p: Pending): Boolean {
        while (true) {
            val wait = synchronized(throttle) { throttle.delayFor(key, env.now(), p.traits) }
            if (wait <= 0) return synchronized(lock) { slot.work !== Work.Remove }
            withTimeoutOrNull(wait) { slot.wake.receive() }
            if (synchronized(lock) { slot.work != null }) return false
        }
    }

    /** Takes [work] out of the slot unless a newer state replaced it meanwhile. */
    private fun claim(slot: Slot, work: Work): Boolean = synchronized(lock) {
        if (slot.work === work) {
            slot.work = null
            true
        } else {
            false
        }
    }

    private suspend fun sendPosted(work: Prepared) {
        val key = work.n.key
        if (synchronized(throttle) { throttle.isDuplicate(key, work.hash) }) return
        val refs = if (work.images.isEmpty()) emptyMap() else uploader.upload(work.images)
        synchronized(throttle) { throttle.markSent(key, env.now(), work.hash, work.traits) }
        // A listener disconnect must not cut the send off from its bookkeeping: the message would wait in
        // the outbox with no flush scheduled, and its removal would never be sent.
        withContext(NonCancellable) {
            val result = try {
                sendBody(work, refs, NotificationMapper.MAX_BODY_BYTES).let {
                    // The 64 KB budget leaves headroom, but JSON escaping can still push a body over; retry with a smaller one.
                    if (it == SendResult.TooLarge) sendBody(work, refs, NotificationMapper.FALLBACK_BODY_BYTES) else it
                }
            } catch (e: VaultUnavailableException) {
                // Not sent: a retry of the same state must not be taken for a duplicate.
                synchronized(throttle) { throttle.forgetContent(key) }
                throw e
            }
            if (result is SendResult.Sent || result is SendResult.Queued) {
                forwarded.add(key, env.now())
            } else {
                synchronized(throttle) { throttle.forgetContent(key) }
            }
            if (result is SendResult.Sent) activity.onForwarded(result.online)
            after(result)
        }
    }

    private suspend fun sendBody(
        work: Prepared,
        refs: Map<ImageSlot, MessageBodies.BlobRef>,
        maxBodyBytes: Int,
        resync: Boolean = false,
        onlyTo: Set<String>? = null,
    ): SendResult {
        var body = NotificationMapper.posted(work.n, work.appName, work.hide, refs, maxBodyBytes = maxBodyBytes)
        if (resync) body = body.copy(resync = true)
        var json = NotificationMapper.postedJson(body)
        if (!MessageTypes.isValidBody(MessageTypes.NOTIFICATION_POSTED, json)) {
            // The Mac would reject the whole message; send what V1 knows instead. A code only, never content.
            env.log("notification_invalid_body")
            json = NotificationMapper.postedJson(NotificationMapper.v1Only(body))
        }
        if (resync) {
            // Not collapsed: the Hub keeps one message per (sender, collapse) whatever the recipients, so a
            // collapse value would replace a queued copy meant for another desktop (SPEC §4.4).
            return sync.send(
                MessageTypes.NOTIFICATION_POSTED, json,
                onlyTo = onlyTo, collapse = false, ttlS = RESYNC_TTL_S,
            )
        }
        return sync.send(MessageTypes.NOTIFICATION_POSTED, json)
    }

    private suspend fun sendRemoved(key: String) {
        synchronized(throttle) { throttle.forget(key) }
        if (!forwarded.contains(key)) return
        val result = sync.send(MessageTypes.NOTIFICATION_REMOVED, NotificationMapper.removedJson(key))
        // Until the removal is out, the key stays known, so the next reconcile sends it again.
        if (result is SendResult.Sent || result is SendResult.Queued) forwarded.remove(key)
        after(result)
    }

    private fun after(result: SendResult) {
        when (result) {
            is SendResult.Queued -> scheduler.scheduleOutboxFlush()
            is SendResult.Sent -> piggybackFetch()
            is SendResult.Dropped -> env.log("notification_dropped", result.code)
            SendResult.TooLarge -> env.log("notification_too_large")
            SendResult.NoRecipients, SendResult.NotPaired -> Unit
        }
    }

    /** "Fetch after each successful send", coalesced so a burst of notifications fetches once. */
    private fun piggybackFetch() {
        val now = env.now()
        synchronized(fetchLock) {
            if (fetchJob?.isActive == true || now - lastFetchAt < FETCH_INTERVAL_MS) return
            lastFetchAt = now
            fetchJob = scope.launch {
                try {
                    sync.fetchMessages()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // An uncaught exception here would end the process; the next send fetches again.
                    env.log("fetch_failed", e.javaClass.simpleName)
                }
            }
        }
    }

    /** Creates a forwarder bound to one listener connection's scope. */
    class Factory @Inject constructor(
        private val sync: CaromSync,
        private val scheduler: SyncWorkScheduler,
        private val apps: NotificationAppsRepository,
        private val preferences: UserPreferencesRepository,
        private val forwarded: ForwardedKeys,
        private val images: ImageLoader,
        private val uploader: BlobUploader,
        private val activity: ActivitySignal,
        private val filtered: FilteredKeys,
    ) {
        fun create(scope: CoroutineScope, env: ForwardingEnvironment) = NotificationForwarder(
            scope = scope,
            sync = sync,
            scheduler = scheduler,
            apps = apps,
            preferences = preferences,
            forwarded = forwarded,
            env = env,
            images = images,
            uploader = uploader,
            activity = activity,
            filtered = filtered,
        )
    }

    companion object {
        const val FETCH_INTERVAL_MS = 15_000L
        const val RESYNC_MAX = 50
        const val IMAGE_LOAD_TIMEOUT_MS = 10_000L
        const val VAULT_RETRY_MS = 5_000L
        const val VAULT_RETRIES = 3
        private const val RESYNC_TTL_S = 86_400L
    }
}
