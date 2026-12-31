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
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

object OpenDroidColors {
    val Emerald = Color(0xFF10B981)
    val EmeraldBg = Color(0x1F10B981)
    val Amber = Color(0xFFF59E0B)
    val AmberBg = Color(0x1FF59E0B)
    val Crimson = Color(0xFFEF4444)
    val CrimsonBg = Color(0x1FEF4444)
    val Indigo = Color(0xFF5B74FF)
    val IndigoBg = Color(0x1F5B74FF)
    val Cyan = Color(0xFF06B6D4)
    val CyanBg = Color(0x1F06B6D4)
    val Purple = Color(0xFFA855F7)
    val PurpleBg = Color(0x1FA855F7)
}

private val DarkColors = darkColorScheme(
    primary = Color(0xFF758CFF),
    onPrimary = Color(0xFF0A143A),
    primaryContainer = Color(0xFF1E2B5C),
    onPrimaryContainer = Color(0xFFDDE3FF),
    secondary = Color(0xFF4FD1C5),
    onSecondary = Color(0xFF052B28),
    secondaryContainer = Color(0xFF173836),
    onSecondaryContainer = Color(0xFFB5F2EC),
    tertiary = Color(0xFFFBBF24),
    onTertiary = Color(0xFF3A2500),
    tertiaryContainer = Color(0xFF473100),
    onTertiaryContainer = Color(0xFFFFE4A3),
    error = Color(0xFFFF7B7B),
    onError = Color(0xFF4A0A0A),
    errorContainer = Color(0xFF521616),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0C0F14),
    onBackground = Color(0xFFECEFF4),
    surface = Color(0xFF0C0F14),
    onSurface = Color(0xFFECEFF4),
    surfaceVariant = Color(0xFF171C24),
    onSurfaceVariant = Color(0xFF9BA4B5),
    surfaceContainerLowest = Color(0xFF090B0F),
    surfaceContainerLow = Color(0xFF12161D),
    surfaceContainer = Color(0xFF161B23),
    surfaceContainerHigh = Color(0xFF1E2430),
    surfaceContainerHighest = Color(0xFF262E3D),
    outline = Color(0xFF313A4A),
    outlineVariant = Color(0xFF232A37),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF3B5BDB),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE0E7FF),
    onPrimaryContainer = Color(0xFF142159),
    secondary = Color(0xFF0D9488),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCCFBF1),
    onSecondaryContainer = Color(0xFF063D38),
    tertiary = Color(0xFFD97706),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFEF3C7),
    onTertiaryContainer = Color(0xFF451A03),
    error = Color(0xFFDC2626),
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D),
    background = Color(0xFFF4F6FA),
    onBackground = Color(0xFF111827),
    surface = Color(0xFFF4F6FA),
    onSurface = Color(0xFF111827),
    surfaceVariant = Color(0xFFE8ECF4),
    onSurfaceVariant = Color(0xFF4B5563),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFFAFBFD),
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color(0xFFEEF2F8),
    surfaceContainerHighest = Color(0xFFE3E8F2),
    outline = Color(0xFFCBD5E1),
    outlineVariant = Color(0xFFE2E8F0),
)

private val OpenDroidTypography = Typography(
    headlineSmall = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
    titleLarge = TextStyle(fontSize = 19.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium),
)

@Composable
fun OpenDroidTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) DarkColors else LightColors
    SystemBarAppearance(lightIcons = darkTheme)
    MaterialTheme(
        colorScheme = colorScheme,
        typography = OpenDroidTypography,
        content = content,
    )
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
