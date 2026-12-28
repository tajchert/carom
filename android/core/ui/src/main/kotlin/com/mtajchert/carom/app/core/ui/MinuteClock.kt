package com.mtajchert.carom.app.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

/** The current time, refreshed every minute while the screen is visible, so "x minutes ago" moves. */
@Composable
fun rememberMinuteClock(clock: () -> Long = System::currentTimeMillis): Long {
    val lifecycleOwner = LocalLifecycleOwner.current
    val now by produceState(clock(), lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = clock()
                delay(60_000)
            }
        }
    }
    return now
}
