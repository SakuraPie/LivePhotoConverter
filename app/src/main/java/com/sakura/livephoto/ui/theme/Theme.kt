package com.sakura.livephoto.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val LightScheme = lightColorScheme(
    primary = Blue,
    onPrimary = Color.White,
    primaryContainer = BlueSoft,
    onPrimaryContainer = Blue,
    secondary = Coral,
    onSecondary = Color.White,
    secondaryContainer = CoralSoft,
    onSecondaryContainer = Ink,
    tertiary = Mint,
    onTertiary = Ink,
    tertiaryContainer = MintSoft,
    onTertiaryContainer = Ink,
    background = CanvasLight,
    onBackground = Ink,
    surface = SurfaceLight,
    onSurface = Ink,
    surfaceVariant = Color(0xFFF0F2F7),
    onSurfaceVariant = MutedInk,
    outline = Color(0xFFDCE1EC),
    error = ErrorRed
)

private val DarkScheme = darkColorScheme(
    primary = BlueDark,
    onPrimary = Color(0xFF10204F),
    primaryContainer = BlueSoftDark,
    onPrimaryContainer = Color(0xFFDCE3FF),
    secondary = CoralDark,
    onSecondary = Color(0xFF42160F),
    secondaryContainer = CoralSoftDark,
    onSecondaryContainer = Color(0xFFFFDAD3),
    tertiary = MintDark,
    onTertiary = Color(0xFF07372A),
    tertiaryContainer = MintSoftDark,
    onTertiaryContainer = Color(0xFFB8F4E1),
    background = CanvasDark,
    onBackground = InkDark,
    surface = SurfaceDark,
    onSurface = InkDark,
    surfaceVariant = Color(0xFF242936),
    onSurfaceVariant = MutedInkDark,
    outline = Color(0xFF323849),
    error = Color(0xFFFFB4AB)
)

@Composable
fun LivePhotoConverterTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkScheme
        else -> LightScheme
    }
    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
