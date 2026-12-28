package com.mtajchert.carom.app.core.designsystem.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.mtajchert.carom.app.core.designsystem.theme.CaromTheme

/**
 * Standard card component for the Carom app.
 *
 * ## Why Wrap Material Card?
 *
 * 1. **Consistent elevation and shape**: All cards look the same
 * 2. **Standard padding**: Content is always properly padded
 * 3. **Easy theming**: Update all cards from one place
 *
 * ## Usage
 *
 * ```kotlin
 * CaromCard(
 *     onClick = { navigateToDetail(task.id) },
 * ) {
 *     Text(task.title)
 *     Text(task.description)
 * }
 * ```
 *
 * @param modifier Modifier for the card
 * @param onClick Optional click handler. If provided, the card becomes clickable.
 * @param content The card content
 */
@Composable
fun CaromCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val cardModifier = modifier.fillMaxWidth()
    val shape = RoundedCornerShape(24.dp)
    val colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    val elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    val body: @Composable ColumnScope.() -> Unit = {
        Column(modifier = Modifier.padding(16.dp), content = content)
    }
    if (onClick != null) {
        Card(onClick = onClick, modifier = cardModifier, shape = shape, colors = colors, elevation = elevation, content = body)
    } else {
        Card(modifier = cardModifier, shape = shape, colors = colors, elevation = elevation, content = body)
    }
}

// =============================================================================
// PREVIEWS
// =============================================================================

@Preview(showBackground = true)
@Composable
private fun CaromCardPreview() {
    CaromTheme {
        CaromCard(
            modifier = Modifier.padding(16.dp),
            onClick = {},
        ) {
            Text(
                text = "Card Title",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = "This is the card content with some description text.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}
