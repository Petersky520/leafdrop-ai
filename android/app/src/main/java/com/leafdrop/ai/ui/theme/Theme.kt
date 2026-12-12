package com.leafdrop.ai.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val LeafPrimary = Color(0xFF0F766E)
val LeafPrimaryDark = Color(0xFF064E46)
val LeafContainer = Color(0xFFE8F5F1)
val LeafAmber = Color(0xFFB45309)
val LeafAmberBg = Color(0xFFFFF8EC)
val LeafSurface = Color(0xFFF5FAF8)
val LeafInk = Color(0xFF183535)
val LeafMuted = Color(0xFF4E6965)
val LeafDanger = Color(0xFFB91C1C)
val LeafBorder = Color(0xFFC9DDD8)

private val colors = lightColorScheme(
    primary = LeafPrimary,
    onPrimary = Color.White,
    primaryContainer = LeafContainer,
    onPrimaryContainer = LeafPrimaryDark,
    secondary = LeafMuted,
    secondaryContainer = LeafContainer,
    onSecondaryContainer = LeafPrimaryDark,
    background = LeafSurface,
    onBackground = LeafInk,
    surface = Color.White,
    onSurface = LeafInk,
    onSurfaceVariant = LeafMuted,
    surfaceVariant = LeafContainer,
    surfaceContainerLow = LeafSurface,
    surfaceContainer = LeafContainer,
    outline = LeafMuted,
    outlineVariant = LeafBorder,
    error = LeafDanger,
)

private val typography = Typography().let { base ->
    Typography(
        displayLarge = base.displayLarge.copy(fontFeatureSettings = "tnum"),
        displayMedium = base.displayMedium.copy(fontFeatureSettings = "tnum"),
        displaySmall = base.displaySmall.copy(fontFeatureSettings = "tnum"),
        headlineLarge = base.headlineLarge.copy(fontFeatureSettings = "tnum"),
        headlineMedium = base.headlineMedium.copy(fontFeatureSettings = "tnum"),
        headlineSmall = base.headlineSmall.copy(fontFeatureSettings = "tnum"),
        titleLarge = base.titleLarge.copy(fontFeatureSettings = "tnum"),
        titleMedium = base.titleMedium.copy(fontFeatureSettings = "tnum"),
        titleSmall = base.titleSmall.copy(fontFeatureSettings = "tnum"),
        bodyLarge = base.bodyLarge.copy(fontFeatureSettings = "tnum"),
        bodyMedium = base.bodyMedium.copy(fontFeatureSettings = "tnum"),
        bodySmall = base.bodySmall.copy(fontFeatureSettings = "tnum"),
        labelLarge = base.labelLarge.copy(fontFeatureSettings = "tnum"),
        labelMedium = base.labelMedium.copy(fontFeatureSettings = "tnum"),
        labelSmall = base.labelSmall.copy(fontFeatureSettings = "tnum"),
    )
}

@Composable
fun LeafDropTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors, typography = typography, content = content)
}
