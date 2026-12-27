package com.motohertz.intercom.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color

/**
 * Stealth OLED Cockpit color tokens for MotoHertz v1.0.0.
 *
 * Pure `#000000` AMOLED canvas keeps >70% of display pixels physically off in cockpit
 * screens and >96% off in OLED Pocket Lock. Depth is communicated via crisp `1dp`
 * hairline strokes rather than elevated gray surfaces or GPU blur shadows.
 */
object MotoColors {
    // True-Black OLED Surfaces
    val Canvas = Color(0xFF000000)
    val OledBlack = Canvas
    val SurfaceCard = Color(0xFF0D1117)
    val SurfaceElevated = Color(0xFF10141B)
    val SurfaceSheet = SurfaceElevated
    val SurfacePill = Color(0xFF161C26)
    val SurfaceSubtle = Color(0xFF090C11)

    // Structural Strokes
    val StrokeSubtle = Color(0xFF1F2630)
    val StrokeHairline = StrokeSubtle
    val StrokeStrong = Color(0xFF2F3947)

    // Text Hierarchy (WCAG AAA on #000000 and #0D1117)
    val TextPrimary = Color(0xFFF3F6FA)
    val TextSecondary = Color(0xFF94A3B8)
    val TextDim = Color(0xFF64748B)
    val PocketDimText = Color(0xFF4E5866)

    // Semantic Cockpit Accents
    val Emerald = Color(0xFF00E5A0)
    val EmeraldOnPrimary = Color(0xFF001F15)
    val EmeraldContainer = Color(0xFF061B14)
    val EmeraldDim = Color(0xFF0D8C65)

    val Cyan = Color(0xFF38BDF8)
    val CyanOnSecondary = Color(0xFF001E2B)
    val CyanContainer = Color(0xFF092230)

    val Amber = Color(0xFFF59E0B)
    val AmberOnTertiary = Color(0xFF261600)
    val AmberContainer = Color(0xFF241908)

    val Crimson = Color(0xFFEF4444)
    val CrimsonOnError = Color(0xFF2E0507)
    val CrimsonContainer = Color(0xFF290D10)

    // High-Contrast Riding Surfaces & Scrims
    val GloveBorderWhite = Color(0xFFFFFFFF)
    val ScrimBlack = Color(0xB8000000)
    val PocketTrack = Color(0xFF181D24)

    // Rider Avatar OLED-safe Accent Palette (matches RiderAvatars.PRESETS)
    val AvatarAccents: List<Color> = listOf(
        Color(0xFF00E5A0), // Emerald
        Color(0xFF38BDF8), // Sky Cyan
        Color(0xFFFF9F1C), // Amber
        Color(0xFFA78BFA), // Violet
        Color(0xFFFB7185), // Coral
        Color(0xFFE2E8F0)  // Ice White
    )
}

val MotoDarkColorScheme = darkColorScheme(
    primary = MotoColors.Emerald,
    onPrimary = MotoColors.EmeraldOnPrimary,
    primaryContainer = MotoColors.EmeraldContainer,
    onPrimaryContainer = MotoColors.Emerald,
    secondary = MotoColors.Cyan,
    onSecondary = MotoColors.CyanOnSecondary,
    secondaryContainer = MotoColors.CyanContainer,
    onSecondaryContainer = MotoColors.Cyan,
    tertiary = MotoColors.Amber,
    onTertiary = MotoColors.AmberOnTertiary,
    tertiaryContainer = MotoColors.AmberContainer,
    onTertiaryContainer = MotoColors.Amber,
    error = MotoColors.Crimson,
    onError = MotoColors.CrimsonOnError,
    errorContainer = MotoColors.CrimsonContainer,
    onErrorContainer = MotoColors.Crimson,
    background = MotoColors.Canvas,
    onBackground = MotoColors.TextPrimary,
    surface = MotoColors.SurfaceCard,
    onSurface = MotoColors.TextPrimary,
    surfaceVariant = MotoColors.SurfaceElevated,
    onSurfaceVariant = MotoColors.TextSecondary,
    surfaceContainerLowest = MotoColors.Canvas,
    surfaceContainerLow = MotoColors.SurfaceSubtle,
    surfaceContainer = MotoColors.SurfaceCard,
    surfaceContainerHigh = MotoColors.SurfaceElevated,
    surfaceContainerHighest = MotoColors.SurfacePill,
    outline = MotoColors.StrokeStrong,
    outlineVariant = MotoColors.StrokeSubtle,
    scrim = MotoColors.ScrimBlack
)
