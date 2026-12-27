package com.motohertz.intercom.domain

import androidx.compose.runtime.Immutable

/**
 * Vector helmet / rider icon keys for the OLED Cockpit avatar picker.
 * Zero gallery permissions and zero bitmap decoding overhead.
 */
enum class AvatarIcon(val label: String) {
    FULL_FACE("Full-Face"),
    ADV_PEAK("Adventure"),
    OPEN_JET("Open-Face"),
    HEADSET("Headset"),
    BOLT("MotoHertz"),
    COMPASS("Touring")
}

@Immutable
data class RiderAvatar(
    val id: Int,
    val name: String,
    val icon: AvatarIcon,
    val accentColorHex: Long
)

object RiderAvatars {
    const val DEFAULT_ID: Int = 0

    val PRESETS: List<RiderAvatar> = listOf(
        RiderAvatar(id = 0, name = "Emerald Full-Face", icon = AvatarIcon.FULL_FACE, accentColorHex = 0xFF00E5A0),
        RiderAvatar(id = 1, name = "Cyan Adventure", icon = AvatarIcon.ADV_PEAK, accentColorHex = 0xFF38BDF8),
        RiderAvatar(id = 2, name = "Amber Open-Face", icon = AvatarIcon.OPEN_JET, accentColorHex = 0xFFFF9F1C),
        RiderAvatar(id = 3, name = "Violet Headset", icon = AvatarIcon.HEADSET, accentColorHex = 0xFFA78BFA),
        RiderAvatar(id = 4, name = "Coral Bolt", icon = AvatarIcon.BOLT, accentColorHex = 0xFFFB7185),
        RiderAvatar(id = 5, name = "Ice Compass", icon = AvatarIcon.COMPASS, accentColorHex = 0xFFE2E8F0)
    )

    fun byId(id: Int): RiderAvatar {
        return PRESETS.getOrElse(id) { PRESETS[DEFAULT_ID] }
    }

    fun clampId(id: Int): Int = id.coerceIn(0, PRESETS.lastIndex)
}
