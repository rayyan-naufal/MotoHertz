package com.motohertz.intercom.ui.theme

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/**
 * Geometric continuity radii and ergonomic cockpit spacing tokens.
 */
object MotoRadii {
    val Small = 12.dp
    val Medium = 16.dp
    val Large = 20.dp
    val HeroCard = 22.dp
    val Sheet = 28.dp
    val GloveCard = 24.dp
    val GloveSlab = 26.dp

    val PillShape = CircleShape
    val SheetTopShape = RoundedCornerShape(topStart = Sheet, topEnd = Sheet)
}

object MotoSpacing {
    val Grid = 4.dp
    val Tight = 8.dp
    val CardGap = 12.dp
    val ScreenHorizontal = 16.dp
    val GloveGutter = 16.dp
    val SectionGap = 20.dp
    val MinTouchTarget = 48.dp
    val GloveMinTarget = 96.dp
}

val MotoShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(MotoRadii.Small),
    medium = RoundedCornerShape(MotoRadii.Medium),
    large = RoundedCornerShape(MotoRadii.Large),
    extraLarge = RoundedCornerShape(MotoRadii.Sheet)
)
