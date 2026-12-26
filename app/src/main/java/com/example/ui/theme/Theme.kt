package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

private val GhaddDarkScheme = darkColorScheme(
    primary = SilverPrimary,
    onPrimary = AmoledBlack,
    primaryContainer = CharcoalElevated,
    onPrimaryContainer = PureWhite,
    secondary = MutedSlate,
    onSecondary = AmoledBlack,
    secondaryContainer = CharcoalCard,
    onSecondaryContainer = SilverPrimary,
    background = AmoledBlack,
    onBackground = PureWhite,
    surface = CharcoalSurface,
    onSurface = PureWhite,
    surfaceVariant = CharcoalCard,
    onSurfaceVariant = MutedSlate,
    outline = CharcoalBorder,
    outlineVariant = CharcoalBorderStrong,
    error = CharcoalBorderStrong,
    onError = PureWhite
)

private val GhaddShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp)
)

@Composable
fun GhaddAlBasarTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        MaterialTheme(
            colorScheme = GhaddDarkScheme,
            typography = GhaddTypography,
            shapes = GhaddShapes,
            content = content
        )
    }
}
