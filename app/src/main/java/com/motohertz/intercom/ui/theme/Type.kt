package com.motohertz.intercom.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/**
 * Tabular numeral helper style (`fontFeatureSettings = "tnum"`).
 * Apply to RTT ms, Room PINs, dBFS levels, battery %, temperatures, and countdowns
 * so rapidly changing digits never cause horizontal layout jitter.
 */
val TabularNumeralStyle = TextStyle(
    fontFamily = FontFamily.SansSerif,
    fontFeatureSettings = "tnum"
)

fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = "tnum")

/**
 * Cockpit-specific typography roles aligned with `design_system_spec.md` Section 3.2.
 * Uses Android system SansSerif (0 KB bundled font assets).
 */
object MotoTextStyles {
    val GloveHero = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Black,
        fontSize = 30.sp,
        lineHeight = 34.sp,
        letterSpacing = 0.03.em
    )

    val PinDisplay = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 32.sp,
        lineHeight = 38.sp,
        letterSpacing = 0.20.em,
        fontFeatureSettings = "tnum"
    )

    val ScreenTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.01).em
    )

    val SheetTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 17.sp,
        lineHeight = 22.sp,
        letterSpacing = (-0.015).em
    )

    val CardHeroTitle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 17.sp,
        lineHeight = 22.sp,
        letterSpacing = (-0.01).em
    )

    val VoiceOrbLabel = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 15.5.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.07.em
    )

    val LabelPill = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 11.5.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.04.em,
        fontFeatureSettings = "tnum"
    )

    val MicroCaption = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.01.em,
        fontFeatureSettings = "tnum"
    )

    val SectionOverline = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.10.em
    )
}

val MotoTypography = Typography(
    displayLarge = MotoTextStyles.PinDisplay,
    displayMedium = MotoTextStyles.GloveHero,
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.01).em
    ),
    headlineMedium = MotoTextStyles.ScreenTitle,
    headlineSmall = MotoTextStyles.SheetTitle,
    titleLarge = MotoTextStyles.ScreenTitle,
    titleMedium = MotoTextStyles.CardHeroTitle,
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 14.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.02.em
    ),
    labelMedium = MotoTextStyles.LabelPill,
    labelSmall = MotoTextStyles.MicroCaption
)
