package com.mtajchert.carom.app.core.ui

import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/**
 * A result message, for [CaromSimpleScreen]'s bottom bar: it stays there, wherever the screen is scrolled,
 * until dismissed, and never covers a control.
 */
@Composable
fun MessageSnackbar(text: String, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    Snackbar(
        modifier = modifier
            .navigationBarsPadding()
            .padding(16.dp)
            .widthIn(max = 600.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        action = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.core_ui_ok), color = MaterialTheme.colorScheme.inversePrimary)
            }
        },
    ) { Text(text) }
}
