package dev.healthlog.sync.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * HealthLog's own theme. No Material You: the colours stay the same on every
 * phone, so the app looks like HealthLog on the web and on iOS.
 */
@Composable
fun HealthLogTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val c = if (darkTheme) DarkColors else LightColors
    val scheme = if (darkTheme) darkColorScheme(
        primary = c.ink, onPrimary = c.page, primaryContainer = c.sunken, onPrimaryContainer = c.textPrimary,
        secondary = c.ink, onSecondary = c.page, secondaryContainer = c.sunken, onSecondaryContainer = c.textPrimary,
        tertiary = c.ink, onTertiary = c.page,
        background = c.page, onBackground = c.textPrimary,
        surface = c.card, onSurface = c.textPrimary, surfaceVariant = c.sunken, onSurfaceVariant = c.textSecondary,
        surfaceTint = Color.Transparent,
        surfaceContainerLowest = c.card, surfaceContainerLow = c.card, surfaceContainer = c.card,
        surfaceContainerHigh = c.card, surfaceContainerHighest = c.sunken,
        outline = c.separator, outlineVariant = c.separator,
        error = c.error, onError = c.page,
    ) else lightColorScheme(
        primary = c.ink, onPrimary = c.page, primaryContainer = c.sunken, onPrimaryContainer = c.textPrimary,
        secondary = c.ink, onSecondary = c.page, secondaryContainer = c.sunken, onSecondaryContainer = c.textPrimary,
        tertiary = c.ink, onTertiary = c.page,
        background = c.page, onBackground = c.textPrimary,
        surface = c.card, onSurface = c.textPrimary, surfaceVariant = c.sunken, onSurfaceVariant = c.textSecondary,
        surfaceTint = Color.Transparent,
        surfaceContainerLowest = c.card, surfaceContainerLow = c.card, surfaceContainer = c.card,
        surfaceContainerHigh = c.card, surfaceContainerHighest = c.sunken,
        outline = c.separator, outlineVariant = c.separator,
        error = c.error, onError = c.page,
    )
    CompositionLocalProvider(LocalHealthLogColors provides c) {
        MaterialTheme(colorScheme = scheme, typography = Type, content = content)
    }
}

/** The palette of the current theme. */
object HL {
    val colors: HealthLogColors
        @Composable get() = LocalHealthLogColors.current
}

/**
 * Few sizes on purpose: the screen title, a card title, body text and the
 * button label. Colour carries the second level (primary or secondary).
 */
private val Type = Typography(
    headlineSmall = TextStyle(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
)
