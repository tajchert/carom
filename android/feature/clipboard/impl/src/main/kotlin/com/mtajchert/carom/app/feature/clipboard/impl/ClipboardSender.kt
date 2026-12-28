package com.mtajchert.carom.app.feature.clipboard.impl

import com.mtajchert.carom.app.core.domain.ClipboardSendOutcome
import com.mtajchert.carom.app.core.domain.SendClipboardUseCase
import java.io.IOException
import javax.inject.Inject

/**
 * The single entry for every send path (transparent activity, share target, tile): applies echo
 * suppression and the "Send clipboard to" selection, then hands over to [SendClipboardUseCase].
 */
class ClipboardSender @Inject constructor(
    private val sendClipboard: SendClipboardUseCase,
    private val echo: EchoGuard,
    private val targets: ClipboardSendTargets,
) {
    /** Null when [text] just arrived from another device and was not sent back. */
    suspend fun send(text: String, sensitive: Boolean): ClipboardSendOutcome? {
        if (text.isEmpty()) return ClipboardSendOutcome.EMPTY
        if (echo.isEcho(text)) return null
        return try {
            val onlyTo = targets.current()
            if (onlyTo != null && onlyTo.isEmpty()) return ClipboardSendOutcome.NO_RECIPIENTS
            sendClipboard(text = text, sensitive = sensitive, onlyTo = onlyTo)
        } catch (_: IOException) {
            // A briefly unreadable Keystore or a storage error: say so instead of crashing.
            ClipboardSendOutcome.FAILED
        }
    }
}
