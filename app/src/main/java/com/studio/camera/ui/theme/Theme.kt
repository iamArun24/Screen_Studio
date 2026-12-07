package com.studio.camera.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF99E4D9),
    primaryContainer = Color(0xFF234742),
    onPrimaryContainer = Color(0xFFCBFBF2),
    onPrimary = Color(0xFF041C2C),
    secondary = StudioIndigo,
    onSecondary = Color.White,
    tertiary = StudioEmerald,
    error = StudioCrimson,
    background = DarkBackground,
    onBackground = DarkOnSurface,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkOnSurfaceVariant
)

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF216B61),
    onPrimary = Color.White,
    secondary = StudioIndigo,
    onSecondary = Color.White,
    tertiary = StudioEmerald,
    error = StudioCrimson,
    background = LightBackground,
    onBackground = LightOnSurface,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightOnSurfaceVariant
)

@Composable
fun StudioCameraTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme,
        typography = StudioTypography,
        content = content
    )
}
