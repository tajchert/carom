package com.mtajchert.carom.app.core.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily

/** The short device fingerprint shown on both screens while pairing (docs/CLIENTS.md). */
@Composable
fun DeviceFingerprint(
    fingerprint: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = fingerprint,
        modifier = modifier,
        style = MaterialTheme.typography.headlineSmall.copy(fontFamily = FontFamily.Monospace),
    )
}
