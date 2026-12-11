package com.flop.airdrop.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Palet hijau fintech modern
private val GreenPrimary = Color(0xFF16A34A)
private val GreenDark = Color(0xFF4ADE80)
private val DarkSurface = Color(0xFF0E1A13)
private val DarkSurfaceVariant = Color(0xFF17251C)
private val LightSurface = Color(0xFFFAFAF7)
private val LightSurfaceVariant = Color(0xFFEFF3EE)
private val AmberWarn = Color(0xFFF59E0B)
private val RedFail = Color(0xFFDC2626)

private val LightColors = lightColorScheme(
    primary = Color(0xFF0F7A38),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCF5E3),
    onPrimaryContainer = Color(0xFF052D12),
    secondary = Color(0xFF3F6C50),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE0F0E2),
    tertiary = AmberWarn,
    error = RedFail,
    background = LightSurface,
    surface = LightSurface,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = Color(0xFF48544C),
    outline = Color(0xFF7A877E),
)

private val DarkColors = darkColorScheme(
    primary = GreenDark,
    onPrimary = Color(0xFF062610),
    primaryContainer = Color(0xFF14532D),
    onPrimaryContainer = Color(0xFFD7FBE4),
    secondary = Color(0xFF9BCCA6),
    onSecondary = Color(0xFF0B2413),
    secondaryContainer = DarkSurfaceVariant,
    tertiary = AmberWarn,
    error = Color(0xFFF87171),
    background = DarkSurface,
    surface = DarkSurface,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = Color(0xFFB4C4B9),
    outline = Color(0xFF5D6E63),
)

@Composable
fun FlopTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
