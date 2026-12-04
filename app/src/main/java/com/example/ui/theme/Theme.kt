package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LumenDarkColorScheme = darkColorScheme(
    primary = LumenIndigo,
    onPrimary = Color.White,
    secondary = LumenViolet,
    onSecondary = Color.White,
    tertiary = LumenMagenta,
    onTertiary = Color.White,
    background = LumenDarkBg,
    onBackground = LumenDarkText,
    surface = LumenDarkSurface,
    onSurface = LumenDarkText,
    surfaceVariant = LumenDarkSurfaceVariant,
    onSurfaceVariant = LumenDarkMuted,
    surfaceContainer = LumenDarkPanel,
    outline = LumenDarkBorder,
    error = LumenCoralRed,
    errorContainer = LumenErrorDarkBg,
    onErrorContainer = LumenErrorDarkText,
)

private val LumenLightColorScheme = lightColorScheme(
    primary = LumenIndigo,
    onPrimary = Color.White,
    secondary = LumenViolet,
    onSecondary = Color.White,
    tertiary = LumenMagenta,
    onTertiary = Color.White,
    background = LumenLightBg,
    onBackground = LumenLightText,
    surface = LumenLightSurface,
    onSurface = LumenLightText,
    surfaceVariant = LumenLightSurfaceVariant,
    onSurfaceVariant = LumenLightMuted,
    surfaceContainer = LumenLightPanel,
    outline = LumenLightBorder,
    error = LumenCoralRed,
    errorContainer = LumenErrorLightBg,
    onErrorContainer = LumenErrorLightText,
)

@Composable
fun LumenTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) LumenDarkColorScheme else LumenLightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        typography = LumenTypography,
        content = content,
    )
}
