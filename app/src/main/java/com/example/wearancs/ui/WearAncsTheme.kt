package com.example.wearancs.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.dynamicColorScheme

private val FallbackDarkColorScheme = ColorScheme(
    primary = Color(0xFF8AB4F8),
    onPrimary = Color(0xFF002F65),
    primaryContainer = Color(0xFF1A4375),
    onPrimaryContainer = Color(0xFFD6E3FF),
    secondary = Color(0xFF9CD4B6),
    onSecondary = Color(0xFF003823),
    secondaryContainer = Color(0xFF1F4E3A),
    onSecondaryContainer = Color(0xFFB8F1D1),
    tertiary = Color(0xFFFFB77C),
    onTertiary = Color(0xFF4B2800),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    background = Color(0xFF000000),
    onBackground = Color(0xFFE3E2E6),
    surfaceContainerLow = Color(0xFF141518),
    surfaceContainer = Color(0xFF1B1D21),
    surfaceContainerHigh = Color(0xFF25282E),
    onSurface = Color(0xFFE3E2E6),
    onSurfaceVariant = Color(0xFFC4C6D0),
    outline = Color(0xFF8E9099),
    outlineVariant = Color(0xFF44474F),
)

@Composable
fun WearAncsTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val colorScheme = remember(context) {
        dynamicColorScheme(context) ?: FallbackDarkColorScheme
    }
    MaterialTheme(
        colorScheme = colorScheme,
        content = content,
    )
}
