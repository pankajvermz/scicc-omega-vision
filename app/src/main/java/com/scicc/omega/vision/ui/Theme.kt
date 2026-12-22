package com.scicc.omega.vision.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val NavyBackground = Color(0xFF0B1120)
val NavySurface = Color(0xFF131C31)
val CyanPrimary = Color(0xFF38BDF8)
val IndigoSecondary = Color(0xFF818CF8)

private val OmegaColors = darkColorScheme(
    primary = CyanPrimary,
    onPrimary = NavyBackground,
    primaryContainer = Color(0xFF0C4A6E),
    onPrimaryContainer = Color(0xFFE0F2FE),
    secondary = IndigoSecondary,
    onSecondary = NavyBackground,
    secondaryContainer = Color(0xFF312E81),
    onSecondaryContainer = Color(0xFFE0E7FF),
    background = NavyBackground,
    onBackground = Color(0xFFE2E8F0),
    surface = NavySurface,
    onSurface = Color(0xFFE2E8F0),
    surfaceVariant = Color(0xFF1E293B),
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF334155),
    error = Color(0xFFF87171)
)

@Composable
fun OmegaTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = OmegaColors, content = content)
}
