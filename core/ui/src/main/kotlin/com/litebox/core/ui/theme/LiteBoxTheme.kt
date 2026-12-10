package com.litebox.core.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import com.litebox.core.model.ColorContrast
import com.litebox.core.model.DayNightMode
import com.litebox.core.model.SandboxPalette

internal val LiteBoxLightColorScheme: ColorScheme = lightColorScheme(
    primary = Color(SandboxPalette.APP_THEME_ACCENT_ARGB),
    onPrimary = Color(ColorContrast.pickHigherContrastForeground(SandboxPalette.APP_THEME_ACCENT_ARGB)),
    primaryContainer = Color(0xFFFFDAD6),
    onPrimaryContainer = Color(0xFF410002),
    secondary = Color(0xFF775652),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFDAD6),
    onSecondaryContainer = Color(0xFF2C1512),
    tertiary = Color(0xFF715B2E),
    onTertiary = Color.White,
    background = Color(0xFFFFFBFF),
    onBackground = Color(0xFF201A19),
    surface = Color(0xFFFFFBFF),
    onSurface = Color(0xFF201A19),
)

internal val LiteBoxDarkColorScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFFFFB4AB),
    onPrimary = Color(0xFF690005),
    primaryContainer = Color(0xFF93000A),
    onPrimaryContainer = Color(0xFFFFDAD6),
    secondary = Color(0xFFE7BDB7),
    onSecondary = Color(0xFF442926),
    secondaryContainer = Color(0xFF5D3F3B),
    onSecondaryContainer = Color(0xFFFFDAD6),
    tertiary = Color(0xFFDFC38C),
    onTertiary = Color(0xFF3F2E04),
    background = Color(0xFF181211),
    onBackground = Color(0xFFEDE0DE),
    surface = Color(0xFF181211),
    onSurface = Color(0xFFEDE0DE),
)

/** Material 3 theme supporting [DayNightMode] and Android 12+ dynamic color with LiteBox accent fallback. */
@Composable
fun LiteBoxTheme(
    dayNightMode: DayNightMode = DayNightMode.SYSTEM,
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (dayNightMode) {
        DayNightMode.DAY -> false
        DayNightMode.NIGHT -> true
        DayNightMode.SYSTEM -> isSystemInDarkTheme()
    }

    val colorScheme = if (dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val context = LocalContext.current
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        if (darkTheme) LiteBoxDarkColorScheme else LiteBoxLightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content,
    )
}

/** Converts an ARGB integer into a Compose [Color]. */
fun Int.toComposeColor(): Color = Color(this)

/** Returns a WCAG higher-contrast ink [Color] (light or dark) for text/icons placed on `this` background. */
fun Color.accessibleContentColor(): Color =
    Color(ColorContrast.pickHigherContrastForeground(this.toArgb()))
