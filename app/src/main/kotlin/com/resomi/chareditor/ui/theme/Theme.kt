package com.resomi.chareditor.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// Ink and rice-paper inspired Material 3 palette.
private val LightColors =
    lightColorScheme(
        primary = Color(0xFF1F3A4B),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFCDE6F5),
        onPrimaryContainer = Color(0xFF0A2230),
        secondary = Color(0xFF8C2D2D),
        onSecondary = Color(0xFFFFFFFF),
        background = Color(0xFFF9F7F2),
        onBackground = Color(0xFF1A1C1E),
        surface = Color(0xFFF9F7F2),
        onSurface = Color(0xFF1A1C1E),
    )

private val DarkColors =
    darkColorScheme(
        primary = Color(0xFF9ACCE8),
        onPrimary = Color(0xFF062535),
        primaryContainer = Color(0xFF163A4D),
        onPrimaryContainer = Color(0xFFCDE6F5),
        secondary = Color(0xFFE89A96),
        onSecondary = Color(0xFF4D1010),
        background = Color(0xFF121417),
        onBackground = Color(0xFFE4E2DD),
        surface = Color(0xFF121417),
        onSurface = Color(0xFFE4E2DD),
    )

private val CharEditorTypography =
    Typography(
        headlineMedium =
            TextStyle(
                fontFamily = FontFamily.Default,
                fontWeight = FontWeight.SemiBold,
                fontSize = 26.sp,
                lineHeight = 32.sp,
            ),
        bodyLarge =
            TextStyle(
                fontFamily = FontFamily.Default,
                fontWeight = FontWeight.Normal,
                fontSize = 16.sp,
                lineHeight = 24.sp,
                letterSpacing = 0.25.sp,
            ),
    )

@Composable
fun CharEditorTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = CharEditorTypography,
        content = content,
    )
}
