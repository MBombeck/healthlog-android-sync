package dev.healthlog.sync.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * The palette of HealthLog on the web and on iOS. Monochrome: the accent is
 * the ink itself, not a brand colour. Warning and error only where they mean
 * something.
 */
@Immutable
data class HealthLogColors(
    val ink: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val page: Color,
    val card: Color,
    val sunken: Color,
    val separator: Color,
    val warning: Color,
    val error: Color,
    val isDark: Boolean,
)

val LightColors = HealthLogColors(
    ink = Color(0xFF42403C),
    textPrimary = Color(0xFF42403C),
    textSecondary = Color(0xFF2E2B27).copy(alpha = 0.72f),
    page = Color(0xFFF2F0EB),
    card = Color(0xFFFAF8F5),
    sunken = Color(0xFFE9E6E0),
    separator = Color(0xFF787880).copy(alpha = 0.24f),
    warning = Color(0xFF96460F),
    error = Color(0xFFB23E3B),
    isDark = false,
)

val DarkColors = HealthLogColors(
    ink = Color(0xFFF8F8F2),
    textPrimary = Color(0xFFF8F8F2),
    textSecondary = Color(0xFFEBEBF5).copy(alpha = 0.70f),
    page = Color(0xFF101113),
    card = Color(0xFF1A1B1F),
    sunken = Color(0xFF25262B),
    separator = Color(0xFF787880).copy(alpha = 0.32f),
    warning = Color(0xFFFFB86C),
    error = Color(0xFFFF5555),
    isDark = true,
)

val LocalHealthLogColors = staticCompositionLocalOf { LightColors }

/** How much a status line stands out: neutral, or tinted because it means something. */
enum class Tone { Neutral, Warning, Error }
