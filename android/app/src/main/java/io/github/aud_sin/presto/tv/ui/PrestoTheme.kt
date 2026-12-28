package io.github.aud_sin.presto.tv.ui

import android.content.res.Configuration
import androidx.activity.compose.LocalActivity
import androidx.core.view.WindowCompat
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Glow
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme
import androidx.tv.material3.lightColorScheme

@Immutable
internal data class PrestoColours(
    val background: Color,
    val surface: Color,
    val control: Color,
    val gradientStart: Color,
    val text: Color,
    val secondaryText: Color,
    val focus: Color,
    val onFocus: Color,
    val focusGlow: Glow,
    val accent: Color,
    val onAccent: Color,
    val success: Color,
    val warning: Color,
    val error: Color,
    val disabledText: Color,
    val selectionDot: Color,
    val scrim: Color,
) {
    fun secondaryControlText(focused: Boolean, enabled: Boolean = true): Color = when {
        !enabled -> disabledText
        focused -> FocusedSecondaryText
        else -> secondaryText
    }

    fun choiceMark(selected: Boolean, focused: Boolean, enabled: Boolean): Color = when {
        !enabled -> disabledText
        selected && focused -> LightColours.accent
        selected -> accent
        focused -> FocusedSelectionDot
        else -> selectionDot
    }
}

private val FocusedSecondaryText = Color(0xFF3A3A3C)
private val FocusedSelectionDot = Color(0xFF8D8D92)

internal val DarkColours = PrestoColours(
    background = Color(0xFF18181A),
    surface = Color(0xFF2C2C2E),
    control = Color(0xFF2C2C2E),
    gradientStart = Color(0xFF252527),
    text = Color(0xFFF5F5F7),
    secondaryText = Color(0xFFAEAEB2),
    focus = Color(0xFFF5F5F7),
    onFocus = Color(0xFF1C1C1E),
    focusGlow = Glow(Color.Black.copy(alpha = 0.33f), 9.dp),
    accent = Color(0xFF0A84FF),
    onAccent = Color(0xFF1C1C1E),
    success = Color(0xFF30D158),
    warning = Color(0xFFFF9F0A),
    error = Color(0xFFFF5C51),
    disabledText = Color(0xFF96969B),
    selectionDot = Color(0xFF76767A),
    scrim = Color(0xF218181A),
)

internal val LightColours = PrestoColours(
    background = Color(0xFFF2F2F7),
    surface = Color(0xFFFFFFFF),
    control = Color(0xFFE2E2E8),
    gradientStart = Color(0xFFFAFAFC),
    text = Color(0xFF1C1C1E),
    secondaryText = Color(0xFF636366),
    focus = Color(0xFFFFFFFF),
    onFocus = Color(0xFF1C1C1E),
    focusGlow = Glow(Color.Black.copy(alpha = 0.2f), 10.dp),
    accent = Color(0xFF0069DF),
    onAccent = Color(0xFFFFFFFF),
    success = Color(0xFF207D39),
    warning = Color(0xFFA15C00),
    error = Color(0xFFD70015),
    disabledText = Color(0xFF646468),
    selectionDot = Color(0xFF7F7F84),
    scrim = Color(0xF2F2F2F7),
)

internal object TvTokens {
    val rowHeight = 64.dp
    val descriptiveChoiceHeight = 72.dp
    val rowSpacing = 12.dp
    val settingsWidth = 600.dp
    val gutter = 20.dp
    val icon = 24.dp
    val railWidth = 100.dp
    val railInset = 12.dp
    val drawerWidth = 324.dp
    val drawerLogo = 45.dp
    val choiceDot = 18.dp
    val denseRowHeight = 54.dp
    val rowShape = RoundedCornerShape(12.dp)
    val cardShape = RoundedCornerShape(16.dp)
    val dialogueShape = RoundedCornerShape(24.dp)
    val pillShape = RoundedCornerShape(percent = 50)
    const val rowFocusScale = 1.025f
    const val cardFocusScale = 1.05f

    private fun type(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = weight,
        fontSize = size.sp,
        lineHeight = line.sp,
        fontFeatureSettings = "tnum",
    )

    internal fun mobileTypography() = Typography(
        displayLarge = type(34, 40, FontWeight.Medium), headlineLarge = type(28, 34, FontWeight.SemiBold),
        headlineMedium = type(24, 30, FontWeight.Medium), titleLarge = type(20, 26, FontWeight.Medium),
        titleMedium = type(16, 22, FontWeight.Medium), bodyLarge = type(16, 22), bodyMedium = type(14, 20),
        bodySmall = type(13, 18), labelLarge = type(15, 20, FontWeight.Medium), labelMedium = type(12, 16, FontWeight.Medium),
    )

    val typography = Typography(
        displayLarge = type(48, 56, FontWeight.Medium),
        headlineLarge = type(38, 46, FontWeight.Medium),
        headlineMedium = type(28, 36, FontWeight.Medium),
        titleLarge = type(24, 32, FontWeight.Medium),
        titleMedium = type(20, 28, FontWeight.Medium),
        bodyLarge = type(16, 24),
        bodyMedium = type(16, 24),
        bodySmall = type(14, 20),
        labelLarge = type(20, 28, FontWeight.Medium),
        labelMedium = type(14, 20, FontWeight.Medium),
    )
}

private val MobileTypography = TvTokens.mobileTypography()

internal val LocalPrestoColours = staticCompositionLocalOf { DarkColours }

@Composable
internal fun PrestoTheme(preferences: UiPreferences, controlsLocked: Boolean, content: @Composable () -> Unit) {
    val systemDark = isSystemInDarkTheme()
    var appliedSystemDark by remember { mutableStateOf(systemDark) }
    SideEffect { if (!controlsLocked) appliedSystemDark = systemDark }
    val dark = preferences.appearance.isDark(if (controlsLocked) appliedSystemDark else systemDark)
    val colours = if (dark) DarkColours else LightColours
    val window = LocalActivity.current?.window
    if (LocalMobileCompatibility.current && window != null) {
        SideEffect {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.isAppearanceLightStatusBars = !dark
            controller.isAppearanceLightNavigationBars = !dark
        }
    }
    val scheme = remember(dark) {
        val base = if (dark) darkColorScheme() else lightColorScheme()
        base.copy(
            primary = colours.accent, onPrimary = colours.onAccent,
            background = colours.background, onBackground = colours.text,
            surface = colours.surface, onSurface = colours.text,
            onSurfaceVariant = colours.secondaryText, error = colours.error,
            inverseSurface = colours.focus, inverseOnSurface = colours.onFocus,
            scrim = colours.scrim,
        )
    }
    val context = LocalContext.current
    val systemConfiguration = LocalConfiguration.current
    val resources = remember(context, systemConfiguration, preferences.language) {
        val configuration = Configuration(systemConfiguration).apply { setLocale(preferences.language.locale) }
        context.createConfigurationContext(configuration).resources
    }
    CompositionLocalProvider(
        LocalResources provides resources,
        LocalPrestoColours provides colours,
        LocalContentColor provides colours.text,
    ) {
        MaterialTheme(colorScheme = scheme, typography = if (LocalMobileCompatibility.current) MobileTypography else TvTokens.typography, content = content)
    }
}
