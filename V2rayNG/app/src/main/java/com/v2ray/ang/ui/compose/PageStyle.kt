package com.v2ray.ang.ui.compose

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Shared spacing and color roles for every top-level tab. */
val AppPageHorizontalPadding = 16.dp

/**
 * The page canvas is slightly tinted; grouped cards sit on the lowest surface token.
 * Both values resolve from the active light/dark/dynamic scheme.
 */
@Composable
fun Modifier.appPageBackground(): Modifier =
    background(MaterialTheme.colorScheme.surfaceContainer)

/** Small, consistent section label used above grouped cards on all tabs. */
@Composable
fun AppSectionLabel(
    title: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(
            start = AppPageHorizontalPadding,
            end = AppPageHorizontalPadding,
            top = 16.dp,
            bottom = 8.dp,
        ),
    )
}

@Composable
fun AppSectionLabel(
    @StringRes titleRes: Int,
    modifier: Modifier = Modifier,
) {
    AppSectionLabel(stringResource(titleRes), modifier)
}

/** Rounded grouped surface matching the More/Settings cards. */
@Composable
fun AppCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerLowest,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    border: BorderStroke? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
        border = border,
        content = content,
    )
}
