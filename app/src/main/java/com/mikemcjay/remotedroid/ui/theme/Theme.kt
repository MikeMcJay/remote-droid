package com.mikemcjay.remotedroid.ui.theme

import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val LightAppColorScheme = lightColorScheme(
    primary = BrandGreen,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD4F2DD),
    onPrimaryContainer = Color(0xFF0A3818),
    secondary = BrandPinkRed,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFD9DF),
    onSecondaryContainer = Color(0xFF3E0010),
    background = AppBackground,
    onBackground = TextPrimary,
    surface = AppBackground,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceWhite,
    onSurfaceVariant = TextSecondary,
    surfaceContainerLowest = SurfaceWhite,
    surfaceContainerLow = SurfaceCard,
    surfaceContainer = SurfaceCard,
    surfaceContainerHigh = Color(0xFFEEEEEE),
    surfaceContainerHighest = SurfaceWhite,
    outline = Color(0xFFB8BCC2),
    outlineVariant = Color(0xFFCFD3D8),
    error = Color(0xFFDC2626),
    onError = Color.White
)

private val DarkAppColorScheme = darkColorScheme(
    primary = Color(0xFF34C765),
    onPrimary = Color(0xFF062911),
    primaryContainer = Color(0xFF124624),
    onPrimaryContainer = Color(0xFFB6F5C9),
    secondary = BrandPinkRed,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF5A1623),
    onSecondaryContainer = Color(0xFFFFD9DF),
    background = DarkAppBackground,
    onBackground = DarkTextPrimary,
    surface = DarkAppBackground,
    onSurface = DarkTextPrimary,
    surfaceVariant = DarkSurfaceCard,
    onSurfaceVariant = DarkTextSecondary,
    surfaceContainerLowest = DarkAppBackground,
    surfaceContainerLow = DarkSurfaceCard,
    surfaceContainer = DarkSurfaceCard,
    surfaceContainerHigh = DarkSurfaceElevated,
    surfaceContainerHighest = DarkSurfaceElevated,
    outline = Color(0xFF3B4654),
    outlineVariant = Color(0xFF28323E),
    error = Color(0xFFF87171),
    onError = Color(0xFF450A0A)
)

@Composable
fun RemoteDroidTheme(
    darkTheme: Boolean = false,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val ctx = LocalContext.current
            if (darkTheme) {
                dynamicDarkColorScheme(ctx).copy(
                    background = DarkAppBackground,
                    surface = DarkAppBackground
                )
            } else {
                dynamicLightColorScheme(ctx).copy(
                    background = AppBackground,
                    surface = AppBackground
                )
            }
        }
        darkTheme -> DarkAppColorScheme
        else -> LightAppColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
