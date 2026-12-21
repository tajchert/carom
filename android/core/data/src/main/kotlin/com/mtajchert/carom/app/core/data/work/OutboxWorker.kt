package com.mtajchert.carom.app.core.data.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.mtajchert.carom.app.core.data.sync.CaromSync
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Background fallback for sending (docs/CLIENTS.md "Sending"): posts due outbox items with a
 * network constraint and exponential backoff, then fetches (piggyback) when it sent something.
 */
@HiltWorker
class OutboxWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val sync: CaromSync,
    private val pending: PendingSyncWork,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // Before reading the outbox, so a send queued from here on enqueues a round behind this one.
        pending.outbox.started()
        return retryOnError { if (flushOutbox(sync)) Result.retry() else Result.success() }
    }

    companion object {
        const val UNIQUE_NAME = "carom-outbox"
    }
}

/**
 * One outbox round; true when items are still pending, which then ride on WorkManager's backoff.
 * Requests queued while a round runs are appended behind it and often find nothing to send, so
 * only a round that sent something fetches.
 */
internal suspend fun flushOutbox(sync: CaromSync): Boolean {
    val flush = sync.flushOutbox()
    if (flush.sent > 0) sync.fetchMessages()
    return flush.nextAttemptAt != null
}

/** Runs a worker round; an unexpected failure (a store, a bug) retries with backoff instead of failing the chain. */
internal suspend fun retryOnError(round: suspend () -> ListenableWorker.Result): ListenableWorker.Result = try {
    round()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    ListenableWorker.Result.retry()
}

/** A unique-work request that is enqueued and has not started; another request then adds nothing. */
class PendingRequest {
    private val pending = AtomicBoolean(false)

    /** True when no request is waiting, and marks one as waiting. */
    fun claim(): Boolean = pending.compareAndSet(false, true)

    /** The waiting request started running (or was cancelled). */
    fun started() = pending.set(false)
}

/**
 * Sync work requests waiting to start, so an offline device appends at most one round behind a
 * running or backing-off one instead of one per queued send.
 */
@Singleton
class PendingSyncWork @Inject constructor() {
    val outbox = PendingRequest()
    val fetch = PendingRequest()
}

/** Schedules background sync work (docs/CLIENTS.md "Connection policy (phone)"). */
interface SyncWorkScheduler {
    /** Ensures the outbox is flushed once the network is available, after [delayMs]. */
    fun scheduleOutboxFlush(delayMs: Long = 0)

    /** One `GET /v1/messages` round once the network is available (piggyback after a send). */
    fun scheduleFetch()

    /** Cancels every scheduled sync job (wipe). */
    fun cancelAll()
}

/**
 * [SyncWorkScheduler] on WorkManager. WorkManager is resolved on first use, so building the sync
 * graph (e.g. for Home) never initialises it before the app's `Configuration.Provider` is ready.
 */
@Singleton
class WorkManagerSyncScheduler @Inject constructor(
    private val workManagerProvider: Provider<WorkManager>,
    private val pending: PendingSyncWork,
) : SyncWorkScheduler {
    private val workManager: WorkManager get() = workManagerProvider.get()

    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    override fun scheduleOutboxFlush(delayMs: Long) {
        if (!pending.outbox.claim()) return
        val request = OneTimeWorkRequestBuilder<OutboxWorker>()
            .setConstraints(network)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .addTag(TAG)
            .build()
        workManager.enqueueUniqueWork(OutboxWorker.UNIQUE_NAME, OUTBOX_POLICY, request)
    }

    override fun scheduleFetch() {
        if (!pending.fetch.claim()) return
        val request = OneTimeWorkRequestBuilder<FetchWorker>()
            .setConstraints(network)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        // A running fetch may have finished its last page, so a new request is appended behind it.
        workManager.enqueueUniqueWork(FetchWorker.UNIQUE_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    override fun cancelAll() {
        workManager.cancelAllWorkByTag(TAG)
        pending.outbox.started()
        pending.fetch.started()
    }

    internal companion object {
        /**
         * REPLACE cancelled a running flush mid-POST and reset its backoff; KEEP would drop a request
         * made after a running flush read the outbox. Appending behind it can do neither, and
         * [PendingSyncWork] keeps the chain to one waiting round.
         */
        val OUTBOX_POLICY = ExistingWorkPolicy.APPEND_OR_REPLACE

        const val BACKOFF_SECONDS = 30L
        const val TAG = "carom-sync"
    }
}
