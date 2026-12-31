package io.opendroid.app.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

enum class ThemeMode(val key: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    LIGHT("light", "浅色"),
    DARK("dark", "深色"),
    ;

    companion object {
        fun fromKey(key: String?): ThemeMode = entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

/**
 * Strictly restrained semantic status tokens (2% of screen area only — never decorative).
 */
@Immutable
data class OpenDroidSemanticColors(
    val running: Color,
    val runningDot: Color,
    val runningContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
    val danger: Color,
    val dangerContainer: Color,
    val tonalSurface: Color,
    val onTonalSurface: Color,
)

private val LightSemanticColors = OpenDroidSemanticColors(
    running = Color(0xFF15803D),
    runningDot = Color(0xFF16A34A),
    runningContainer = Color(0xFFDCFCE7),
    warning = Color(0xFFB45309),
    warningContainer = Color(0xFFFEF3C7),
    onWarningContainer = Color(0xFF78350F),
    danger = Color(0xFFC62828),
    dangerContainer = Color(0xFFFEE2E2),
    tonalSurface = Color(0xFFE4E8F5),
    onTonalSurface = Color(0xFF1F2A4D),
)

private val DarkSemanticColors = OpenDroidSemanticColors(
    running = Color(0xFF86EFAC),
    runningDot = Color(0xFF4ADE80),
    runningContainer = Color(0xFF163322),
    warning = Color(0xFFFBBF24),
    warningContainer = Color(0xFF3B2E0A),
    onWarningContainer = Color(0xFFFDE68A),
    danger = Color(0xFFFCA5A5),
    dangerContainer = Color(0xFF441B1E),
    tonalSurface = Color(0xFF262E40),
    onTonalSurface = Color(0xFFDAE2F8),
)

val LocalOpenDroidSemantics = staticCompositionLocalOf { LightSemanticColors }

object OpenDroidSemantics {
    val current: OpenDroidSemanticColors
        @Composable get() = LocalOpenDroidSemantics.current
}

/**
 * Android 16 / Pixel MD3 Expressive color palette — pure tonal surfaces, zero borders,
 * single restrained Indigo-Blue accent (#3B5BDB light / #829BFF dark).
 */
private val ExpressiveLightColors = lightColorScheme(
    primary = Color(0xFF3B5BDB),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE3FF),
    onPrimaryContainer = Color(0xFF192B75),
    secondary = Color(0xFF4A5878),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE4E8F5),
    onSecondaryContainer = Color(0xFF1F2A4D),
    tertiary = Color(0xFFB45309),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFEF3C7),
    onTertiaryContainer = Color(0xFF78350F),
    error = Color(0xFFC62828),
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D),
    background = Color(0xFFF1F3F9),
    onBackground = Color(0xFF151924),
    surface = Color(0xFFF1F3F9),
    onSurface = Color(0xFF151924),
    surfaceVariant = Color(0xFFE6EAF5),
    onSurfaceVariant = Color(0xFF5B6378),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF7F8FC),
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color(0xFFEAEEF8),
    surfaceContainerHighest = Color(0xFFE1E6F3),
    outline = Color(0xFF767E94),
    outlineVariant = Color(0xFFE0E5F0),
)

private val ExpressiveDarkColors = darkColorScheme(
    primary = Color(0xFF829BFF),
    onPrimary = Color(0xFF0D1A4A),
    primaryContainer = Color(0xFF263566),
    onPrimaryContainer = Color(0xFFDCE4FF),
    secondary = Color(0xFF9BA8C7),
    onSecondary = Color(0xFF162038),
    secondaryContainer = Color(0xFF262E40),
    onSecondaryContainer = Color(0xFFDAE2F8),
    tertiary = Color(0xFFFBBF24),
    onTertiary = Color(0xFF3A2500),
    tertiaryContainer = Color(0xFF3B2E0A),
    onTertiaryContainer = Color(0xFFFDE68A),
    error = Color(0xFFFCA5A5),
    onError = Color(0xFF4D1114),
    errorContainer = Color(0xFF441B1E),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF10131A),
    onBackground = Color(0xFFE9EEF9),
    surface = Color(0xFF10131A),
    onSurface = Color(0xFFE9EEF9),
    surfaceVariant = Color(0xFF232938),
    onSurfaceVariant = Color(0xFF9BA4BA),
    surfaceContainerLowest = Color(0xFF0C0F15),
    surfaceContainerLow = Color(0xFF161A23),
    surfaceContainer = Color(0xFF1B202B),
    surfaceContainerHigh = Color(0xFF232938),
    surfaceContainerHighest = Color(0xFF2B3345),
    outline = Color(0xFF8B94AA),
    outlineVariant = Color(0xFF262D3C),
)

private val OpenDroidTypography = Typography(
    headlineSmall = TextStyle(fontSize = 25.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.4).sp),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.25).sp),
    titleMedium = TextStyle(fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.15).sp),
    titleSmall = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.5.sp, lineHeight = 17.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 13.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold),
    labelSmall = TextStyle(fontSize = 11.5.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun OpenDroidTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val colorScheme = if (darkTheme) ExpressiveDarkColors else ExpressiveLightColors
    val semantics = if (darkTheme) DarkSemanticColors else LightSemanticColors
    SystemBarAppearance(lightIcons = darkTheme)
    CompositionLocalProvider(LocalOpenDroidSemantics provides semantics) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = OpenDroidTypography,
            content = content,
        )
    }
}

@Composable
fun SystemBarAppearance(lightIcons: Boolean) {
    val view = LocalView.current
    if (view.isInEditMode) return
    SideEffect {
        val window = view.context.findActivity()?.window ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = !lightIcons
        controller.isAppearanceLightNavigationBars = !lightIcons
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
