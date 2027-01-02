package de.fridgetrack.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.fridgetrack.app.model.ThemeMode

val LocalDarkTheme = staticCompositionLocalOf { false }

/**
 * Warm editorial kitchen palette (light) and warm charcoal palette (dark).
 * Colorblind-safe (red-green weakness): Deep Teal / Warm Amber / Magenta.
 */
object FridgeColors {
    // Light palette
    private val BackgroundWarmLight = Color(0xFFFAF9F6)
    private val CardBorderLight = Color(0xFFE7E5E0)
    private val InkPrimaryLight = Color(0xFF1C1917)
    private val InkSecondaryLight = Color(0xFF57534E)
    private val InkMutedLight = Color(0xFF57534E)

    private val TealFreshLight = Color(0xFF0F766E)
    private val TealFreshContainerLight = Color(0xFFD9F2EE)
    private val TealFreshOnContainerLight = Color(0xFF0B4F49)

    private val AmberSoonLight = Color(0xFFB45309)
    private val AmberSoonContainerLight = Color(0xFFFCEBD6)
    private val AmberSoonOnContainerLight = Color(0xFF78350F)

    private val MagentaExpiredLight = Color(0xFFBE185D)
    private val MagentaExpiredContainerLight = Color(0xFFFBE3EE)
    private val MagentaExpiredOnContainerLight = Color(0xFF831843)

    private val IndigoAccentLight = Color(0xFF4338CA)
    private val SlateNeutralLight = Color(0xFF64748B)

    // Dark palette — warm charcoal with bright colorblind-safe accents
    private val BackgroundWarmDark = Color(0xFF121417)
    private val SurfaceDark = Color(0xFF1B1F24)
    private val CardBorderDark = Color(0xFF2C333C)
    private val InkPrimaryDark = Color(0xFFF3F4F6)
    private val InkSecondaryDark = Color(0xFFCBD5E1)
    private val InkMutedDark = Color(0xFF94A3B8)

    private val TealFreshDark = Color(0xFF2DD4BF)
    private val TealFreshContainerDark = Color(0xFF123C3A)
    private val TealFreshOnContainerDark = Color(0xFF99F6E4)

    private val AmberSoonDark = Color(0xFFFBBF24)
    private val AmberSoonContainerDark = Color(0xFF4A320B)
    private val AmberSoonOnContainerDark = Color(0xFFFDE68A)

    private val MagentaExpiredDark = Color(0xFFF472B6)
    private val MagentaExpiredContainerDark = Color(0xFF4E1735)
    private val MagentaExpiredOnContainerDark = Color(0xFFFBCFE8)

    private val IndigoAccentDark = Color(0xFFA5B4FC)
    private val SlateNeutralDark = Color(0xFF94A3B8)

    @Composable private fun isDark(): Boolean = LocalDarkTheme.current

    @get:Composable val BackgroundWarm: Color get() = if (isDark()) BackgroundWarmDark else BackgroundWarmLight
    @get:Composable val CardBorder: Color get() = if (isDark()) CardBorderDark else CardBorderLight
    @get:Composable val InkPrimary: Color get() = if (isDark()) InkPrimaryDark else InkPrimaryLight
    @get:Composable val InkSecondary: Color get() = if (isDark()) InkSecondaryDark else InkSecondaryLight
    @get:Composable val InkMuted: Color get() = if (isDark()) InkMutedDark else InkMutedLight

    @get:Composable val TealFresh: Color get() = if (isDark()) TealFreshDark else TealFreshLight
    @get:Composable val TealFreshContainer: Color get() = if (isDark()) TealFreshContainerDark else TealFreshContainerLight
    @get:Composable val TealFreshOnContainer: Color get() = if (isDark()) TealFreshOnContainerDark else TealFreshOnContainerLight

    @get:Composable val AmberSoon: Color get() = if (isDark()) AmberSoonDark else AmberSoonLight
    @get:Composable val AmberSoonContainer: Color get() = if (isDark()) AmberSoonContainerDark else AmberSoonContainerLight
    @get:Composable val AmberSoonOnContainer: Color get() = if (isDark()) AmberSoonOnContainerDark else AmberSoonOnContainerLight

    @get:Composable val MagentaExpired: Color get() = if (isDark()) MagentaExpiredDark else MagentaExpiredLight
    @get:Composable val MagentaExpiredContainer: Color get() = if (isDark()) MagentaExpiredContainerDark else MagentaExpiredContainerLight
    @get:Composable val MagentaExpiredOnContainer: Color get() = if (isDark()) MagentaExpiredOnContainerDark else MagentaExpiredOnContainerLight

    @get:Composable val IndigoAccent: Color get() = if (isDark()) IndigoAccentDark else IndigoAccentLight
    @get:Composable val SlateNeutral: Color get() = if (isDark()) SlateNeutralDark else SlateNeutralLight

    @get:Composable val Surface: Color get() = if (isDark()) SurfaceDark else Color.White

    /** High-contrast ink for text/icons placed on TealFresh / AmberSoon / MagentaExpired fills. */
    @get:Composable val onAccent: Color get() = if (isDark()) Color(0xFF121417) else Color.White

    /** Button colors that stay WCAG-accessible in both light and dark themes. */
    @get:Composable
    val accentButtonColors: androidx.compose.material3.ButtonColors
        get() = androidx.compose.material3.ButtonDefaults.buttonColors(
            containerColor = TealFresh,
            contentColor = onAccent
        )

    // Aliases kept for compatibility with existing call sites
    @get:Composable val CyanFresh: Color get() = TealFresh
    @get:Composable val CyanFreshContainer: Color get() = TealFreshContainer
    @get:Composable val CyanFreshOnContainer: Color get() = TealFreshOnContainer

    val CardShape = RoundedCornerShape(16.dp)
    val ChipShape = RoundedCornerShape(12.dp)

    val ChartPalette: List<Color>
        @Composable get() = listOf(
            TealFresh,
            AmberSoon,
            MagentaExpired,
            IndigoAccent,
            if (isDark()) Color(0xFFC4B5FD) else Color(0xFF6D28D9),
            SlateNeutral
        )
}

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF0F766E),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD9F2EE),
    onPrimaryContainer = Color(0xFF0B4F49),
    secondary = Color(0xFFB45309),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFCEBD6),
    onSecondaryContainer = Color(0xFF78350F),
    tertiary = Color(0xFFBE185D),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFBE3EE),
    onTertiaryContainer = Color(0xFF831843),
    background = Color(0xFFFAF9F6),
    onBackground = Color(0xFF1C1917),
    surface = Color.White,
    onSurface = Color(0xFF1C1917),
    surfaceVariant = Color(0xFFF3F1EC),
    onSurfaceVariant = Color(0xFF57534E),
    outline = Color(0xFFE7E5E0),
    outlineVariant = Color(0xFFE7E5E0),
    error = Color(0xFFBE185D),
    onError = Color.White,
    errorContainer = Color(0xFFFBE3EE),
    onErrorContainer = Color(0xFF831843),
    inverseSurface = Color(0xFF1C1917),
    inverseOnSurface = Color(0xFFFAF9F6)
)

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF2DD4BF),
    onPrimary = Color(0xFF042F2E),
    primaryContainer = Color(0xFF123C3A),
    onPrimaryContainer = Color(0xFF99F6E4),
    secondary = Color(0xFFFBBF24),
    onSecondary = Color(0xFF3B2204),
    secondaryContainer = Color(0xFF4A320B),
    onSecondaryContainer = Color(0xFFFDE68A),
    tertiary = Color(0xFFF472B6),
    onTertiary = Color(0xFF4A0E2B),
    tertiaryContainer = Color(0xFF4E1735),
    onTertiaryContainer = Color(0xFFFBCFE8),
    background = Color(0xFF121417),
    onBackground = Color(0xFFF3F4F6),
    surface = Color(0xFF1B1F24),
    onSurface = Color(0xFFF3F4F6),
    surfaceVariant = Color(0xFF2C333C),
    onSurfaceVariant = Color(0xFFCBD5E1),
    outline = Color(0xFF2C333C),
    outlineVariant = Color(0xFF2C333C),
    error = Color(0xFFF472B6),
    onError = Color(0xFF4A0E2B),
    errorContainer = Color(0xFF4E1735),
    onErrorContainer = Color(0xFFFBCFE8),
    inverseSurface = Color(0xFFF3F4F6),
    inverseOnSurface = Color(0xFF121417)
)

private val FridgeTypography = Typography(
    displaySmall = TextStyle(fontSize = 34.sp, lineHeight = 40.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
    headlineMedium = TextStyle(fontSize = 26.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
    headlineSmall = TextStyle(fontSize = 22.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold),
    labelSmall = TextStyle(fontSize = 11.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold)
)

private val FridgeShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun FridgeTrackTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    CompositionLocalProvider(LocalDarkTheme provides darkTheme) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = FridgeTypography,
            shapes = FridgeShapes,
            content = content
        )
    }
}
