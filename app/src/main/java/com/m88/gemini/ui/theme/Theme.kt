package com.m88.gemini.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF2F6BFF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE6FF),
    onPrimaryContainer = Color(0xFF0A2A66),
    secondary = Color(0xFF4A5A78),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE4E9F4),
    onSecondaryContainer = Color(0xFF1A2437),
    background = Color(0xFFF6F7FB),
    onBackground = Color(0xFF11151C),
    surface = Color.White,
    onSurface = Color(0xFF11151C),
    surfaceVariant = Color(0xFFEDF0F7),
    onSurfaceVariant = Color(0xFF4C5566),
    error = Color(0xFFC62828),
    errorContainer = Color(0xFFFDE3E3),
    onErrorContainer = Color(0xFF6B1414)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8AB4FF),
    onPrimary = Color(0xFF06214D),
    primaryContainer = Color(0xFF17355F),
    onPrimaryContainer = Color(0xFFD6E3FF),
    secondary = Color(0xFFB7C4DA),
    onSecondary = Color(0xFF17202E),
    secondaryContainer = Color(0xFF26303F),
    onSecondaryContainer = Color(0xFFD6E0F0),
    background = Color(0xFF0B0E14),
    onBackground = Color(0xFFEEF1F6),
    surface = Color(0xFF141922),
    onSurface = Color(0xFFEEF1F6),
    surfaceVariant = Color(0xFF1E2530),
    onSurfaceVariant = Color(0xFFB4BDCC),
    error = Color(0xFFFF8A8A),
    errorContainer = Color(0xFF4A1717),
    onErrorContainer = Color(0xFFFFD9D9)
)

@Composable
fun M88GeminiTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content
    )
}
