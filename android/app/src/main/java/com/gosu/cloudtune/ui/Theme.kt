package com.gosu.cloudtune.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color as AndroidColor
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.gosu.cloudtune.core.AppearanceMode

/** Preserves Material 3 typography metrics (including `lineHeight`) while enabling tabular numerals. */
fun TextStyle.tabularNums(): TextStyle = copy(fontFeatureSettings = "tnum")

@Immutable
data class CloudTuneColors(
    val isDark: Boolean,
    val canvas: Color,
    val surface: Color,
    val surfaceSecondary: Color,
    val surfaceElevated: Color,
    val rowActiveSurface: Color,
    val rowActiveBorder: Color,
    val separator: Color,
    val accent: Color,
    val accentSoft: Color,
    val accentForeground: Color,
    val inkPrimary: Color,
    val inkSecondary: Color,
    val inkTertiary: Color,
    val destructive: Color,
    val noticeBackground: Color,
    val qrSubstrate: Color = Color(0xFFF6F1E8),
    val qrForeground: Color = Color(0xFF13271F)
)

val LightCloudTuneColors = CloudTuneColors(
    isDark = false,
    canvas = Color(0xFFF7F8FA),
    surface = Color(0xFFFFFFFF),
    surfaceSecondary = Color(0xFFF0F2F5),
    surfaceElevated = Color(0xFFFFFFFF),
    rowActiveSurface = Color(0x1A2A6F5B),
    rowActiveBorder = Color(0x472A6F5B),
    separator = Color(0xFFE3E7ED),
    accent = Color(0xFF2A6F5B),
    accentSoft = Color(0x1A2A6F5B),
    accentForeground = Color(0xFFFFFFFF),
    inkPrimary = Color(0xFF16191D),
    inkSecondary = Color(0xFF4E5661),
    inkTertiary = Color(0xFF626B77),
    destructive = Color(0xFFC93B3B),
    noticeBackground = Color(0x142A6F5B)
)

val DarkCloudTuneColors = CloudTuneColors(
    isDark = true,
    canvas = Color(0xFF111315),
    surface = Color(0xFF181B1F),
    surfaceSecondary = Color(0xFF20242A),
    surfaceElevated = Color(0xFF22272E),
    rowActiveSurface = Color(0x2E58A88F),
    rowActiveBorder = Color(0x6B58A88F),
    separator = Color(0x17FFFFFF),
    accent = Color(0xFF58A88F),
    accentSoft = Color(0x2958A88F),
    accentForeground = Color(0xFF0E1D18),
    inkPrimary = Color(0xFFF1F3F5),
    inkSecondary = Color(0xFFAAB2BD),
    inkTertiary = Color(0xFF949DAA),
    destructive = Color(0xFFE56B6F),
    noticeBackground = Color(0x2458A88F)
)

val LocalCloudTuneColors = staticCompositionLocalOf { LightCloudTuneColors }

internal val LightNeutralPineScheme = lightColorScheme(
    primary = Color(0xFF2A6F5B),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD9EDE6),
    onPrimaryContainer = Color(0xFF0E3328),
    secondary = Color(0xFF4A635B),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDEECE7),
    onSecondaryContainer = Color(0xFF1A2E28),
    background = Color(0xFFF7F8FA),
    onBackground = Color(0xFF16191D),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF16191D),
    surfaceVariant = Color(0xFFF0F2F5),
    onSurfaceVariant = Color(0xFF4E5661),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF7F8FA),
    surfaceContainer = Color(0xFFF3F5F8),
    surfaceContainerHigh = Color(0xFFEDF0F4),
    surfaceContainerHighest = Color(0xFFE6EAF0),
    surfaceTint = Color.Transparent,
    outline = Color(0xFFD5DCE4),
    outlineVariant = Color(0xFFE3E7ED),
    error = Color(0xFFC93B3B)
)

internal val DarkNeutralPineScheme = darkColorScheme(
    primary = Color(0xFF58A88F),
    onPrimary = Color(0xFF0A241C),
    primaryContainer = Color(0xFF1E4D3E),
    onPrimaryContainer = Color(0xFFD5F2E8),
    secondary = Color(0xFF9EBAB0),
    onSecondary = Color(0xFF172B24),
    secondaryContainer = Color(0xFF283B34),
    onSecondaryContainer = Color(0xFFD7EAE3),
    background = Color(0xFF111315),
    onBackground = Color(0xFFF1F3F5),
    surface = Color(0xFF181B1F),
    onSurface = Color(0xFFF1F3F5),
    surfaceVariant = Color(0xFF20242A),
    onSurfaceVariant = Color(0xFFAAB2BD),
    surfaceContainerLowest = Color(0xFF0E1012),
    surfaceContainerLow = Color(0xFF15181C),
    surfaceContainer = Color(0xFF181B1F),
    surfaceContainerHigh = Color(0xFF20242A),
    surfaceContainerHighest = Color(0xFF272C34),
    surfaceTint = Color.Transparent,
    outline = Color(0xFF343B45),
    outlineVariant = Color(0xFF262B33),
    error = Color(0xFFE56B6F)
)

private fun deriveDynamicCloudTuneColors(scheme: ColorScheme, isDark: Boolean): CloudTuneColors {
    val base = if (isDark) DarkCloudTuneColors else LightCloudTuneColors
    return base.copy(
        canvas = scheme.background,
        surface = scheme.surface,
        surfaceSecondary = scheme.surfaceVariant,
        surfaceElevated = scheme.surfaceVariant,
        rowActiveSurface = scheme.secondaryContainer.copy(alpha = if (isDark) 0.55f else 0.70f),
        rowActiveBorder = scheme.primary.copy(alpha = 0.45f),
        separator = scheme.outlineVariant,
        accent = scheme.primary,
        accentSoft = scheme.primaryContainer.copy(alpha = if (isDark) 0.55f else 0.75f),
        accentForeground = scheme.onPrimary,
        inkPrimary = scheme.onSurface,
        inkSecondary = scheme.onSurfaceVariant,
        inkTertiary = scheme.onSurfaceVariant.copy(alpha = 0.88f),
        noticeBackground = scheme.secondaryContainer.copy(alpha = if (isDark) 0.45f else 0.65f)
    )
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

internal fun resolveEffectiveSystemBarsDark(
    themeMode: AppearanceMode,
    systemDark: Boolean,
    isInAppVideoVisible: Boolean,
    isInPipMode: Boolean
): Boolean {
    val useDark = when (themeMode) {
        AppearanceMode.LIGHT -> false
        AppearanceMode.DARK -> true
        AppearanceMode.SYSTEM -> systemDark
    }
    return useDark || (isInAppVideoVisible && !isInPipMode)
}

/**
 * Single edge-to-edge configuration source for both Activity and Dialog windows.
 * Configures transparent system bars, display cutout extension, and icon polarity directly via
 * `WindowCompat` without registering `androidx.activity.enableEdgeToEdge`'s immutable
 * `onConfigurationChanged` sentinel view, so configuration changes (such as rotation under a
 * mismatched system `uiMode`) never revert app- or video-driven system bar polarity.
 */
internal fun applyEdgeToEdgeSystemBars(
    window: Window,
    view: View,
    darkBackground: Boolean
) {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    window.isNavigationBarContrastEnforced = false
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        @Suppress("DEPRECATION")
        window.isStatusBarContrastEnforced = false
        @Suppress("DEPRECATION")
        window.statusBarColor = AndroidColor.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = AndroidColor.TRANSPARENT
    }
    if (window.attributes.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS) {
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }
    val controller = WindowCompat.getInsetsController(window, view)
    controller.isAppearanceLightStatusBars = !darkBackground
    controller.isAppearanceLightNavigationBars = !darkBackground
}

/**
 * Synchronizes status bar and navigation bar transparency and icon appearance on an independent
 * Dialog window (e.g. `ModalBottomSheet`, full-screen `Dialog`) without mutating the Activity window.
 */
@Composable
fun SyncDialogSystemBars(darkBackground: Boolean) {
    val view = LocalView.current
    val configuration = LocalConfiguration.current
    if (!view.isInEditMode) {
        DisposableEffect(view, darkBackground, configuration) {
            val window = (view.parent as? DialogWindowProvider)?.window
            if (window != null) {
                applyEdgeToEdgeSystemBars(
                    window = window,
                    view = view,
                    darkBackground = darkBackground
                )
            }
            onDispose {}
        }
    }
}

@Composable
fun CloudTuneTheme(
    darkTheme: Boolean,
    dynamicColor: Boolean = false,
    systemBarsDark: Boolean = darkTheme,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val scheme = if (dynamicColor) {
        if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        if (darkTheme) DarkNeutralPineScheme else LightNeutralPineScheme
    }
    val palette = if (dynamicColor) {
        deriveDynamicCloudTuneColors(scheme, darkTheme)
    } else {
        if (darkTheme) DarkCloudTuneColors else LightCloudTuneColors
    }

    val view = LocalView.current
    val configuration = LocalConfiguration.current
    if (!view.isInEditMode) {
        DisposableEffect(view, systemBarsDark, configuration) {
            val window = (view.parent as? DialogWindowProvider)?.window
                ?: view.context.findActivity()?.window
            if (window != null) {
                applyEdgeToEdgeSystemBars(
                    window = window,
                    view = view,
                    darkBackground = systemBarsDark
                )
            }
            onDispose {}
        }
    }

    CompositionLocalProvider(LocalCloudTuneColors provides palette) {
        MaterialTheme(
            colorScheme = scheme,
            content = content
        )
    }
}
