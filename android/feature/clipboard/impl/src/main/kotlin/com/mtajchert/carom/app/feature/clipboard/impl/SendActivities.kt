package com.mtajchert.carom.app.feature.clipboard.impl

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import com.mtajchert.carom.app.core.domain.ClipboardSendOutcome
import com.mtajchert.carom.app.feature.clipboard.api.ClipboardSend
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@StringRes
internal fun ClipboardSendOutcome?.messageRes(): Int = when (this) {
    ClipboardSendOutcome.SENT -> R.string.feature_clipboard_sent
    ClipboardSendOutcome.QUEUED -> R.string.feature_clipboard_queued
    ClipboardSendOutcome.TOO_LARGE -> R.string.feature_clipboard_too_large
    ClipboardSendOutcome.EMPTY -> R.string.feature_clipboard_empty
    ClipboardSendOutcome.NO_RECIPIENTS -> R.string.feature_clipboard_no_recipients
    ClipboardSendOutcome.FAILED -> R.string.feature_clipboard_failed
    ClipboardSendOutcome.NOT_PAIRED -> R.string.feature_clipboard_not_paired
    null -> R.string.feature_clipboard_echo
}

/** Holds the send across rotation and other recreations, so it runs once and the new activity finishes. */
@HiltViewModel
class ClipboardSendViewModel @Inject constructor(private val sender: ClipboardSender) : ViewModel() {
    var outcome: Deferred<ClipboardSendOutcome?>? = null
        private set

    fun send(text: String, sensitive: Boolean): Deferred<ClipboardSendOutcome?> = outcome
        // Not cancelled when the activity goes away: a half-done send would wait in the outbox unflushed.
        ?: viewModelScope.async { withContext(NonCancellable) { attempt(text, sensitive) } }.also { outcome = it }

    /** The transparent activities await this: anything thrown here would crash them. */
    private suspend fun attempt(text: String, sensitive: Boolean): ClipboardSendOutcome? = try {
        sender.send(text, sensitive)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.i("Carom", "clipboard_send_failed ${e.javaClass.simpleName}")
        ClipboardSendOutcome.FAILED
    }
}

/**
 * Transparent activity behind the tile, the in-app button and the ongoing notification action.
 * Android blocks background clipboard reads, so it reads once it has window focus, sends,
 * shows a short confirmation and finishes. Not exported: only this app can start it.
 */
@AndroidEntryPoint
class ClipboardSendActivity : ComponentActivity() {
    private val viewModel: ClipboardSendViewModel by viewModels()

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handled = savedInstanceState?.getBoolean(STATE_HANDLED) == true
        if (!handled) return
        // Recreated: wait for the send in flight; after process death there is none left to wait for.
        viewModel.outcome?.let(::finishAfter) ?: finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_HANDLED, handled)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        val clip = ClipboardAccess.read(this)
        if (clip == null) {
            finishWith(ClipboardSendOutcome.EMPTY)
            return
        }
        finishAfter(viewModel.send(clip.text, clip.sensitive))
    }

    private fun finishAfter(outcome: Deferred<ClipboardSendOutcome?>) {
        lifecycleScope.launch { finishWith(outcome.await()) }
    }

    private fun finishWith(status: ClipboardSendOutcome?) {
        Toast.makeText(applicationContext, status.messageRes(), Toast.LENGTH_SHORT).show()
        finish()
    }

    private companion object {
        const val STATE_HANDLED = "handled"
    }
}

/**
 * Share-sheet target "Send to Carom" for plain text. Exported on purpose: the system share sheet
 * starts it. It only accepts `text/plain` and sends the text through the same path as the tile.
 */
@AndroidEntryPoint
class ShareTargetActivity : ComponentActivity() {
    private val viewModel: ClipboardSendViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = if (intent?.action == Intent.ACTION_SEND) intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() else null
        if (text.isNullOrEmpty()) {
            finishWith(ClipboardSendOutcome.EMPTY)
            return
        }
        val running = viewModel.outcome
        // Recreated after process death: the first instance may have sent it already, so never send twice.
        if (running == null && savedInstanceState != null) {
            finish()
            return
        }
        // The shared text is not known to be sensitive; password managers use the clipboard path.
        val outcome = running ?: viewModel.send(text, sensitive = false)
        lifecycleScope.launch { finishWith(outcome.await()) }
    }

    private fun finishWith(status: ClipboardSendOutcome?) {
        Toast.makeText(applicationContext, status.messageRes(), Toast.LENGTH_SHORT).show()
        finish()
    }
}

/** Quick Settings tile "Send clipboard": opens the transparent activity and collapses the shade. */
class ClipboardTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            updateTile()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        val intent = ClipboardSend.intent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION") // only reached below API 34
            startActivityAndCollapse(intent)
        }
    }
}
