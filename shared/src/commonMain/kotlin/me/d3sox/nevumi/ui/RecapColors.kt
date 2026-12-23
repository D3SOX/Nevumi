package me.d3sox.nevumi.ui

import androidx.compose.ui.graphics.Color

/** The recap's own colors. Unlike the app's theme they are the same for everyone, so shared images are recognizable. */
internal object RecapColors {
    val ink = Color(0xFF17121F)
    val lavender = Color(0xFFD8BAFF)
    val violet = Color(0xFF5B2BFF)
    val mint = Color(0xFFB2F7D6)
    val sun = Color(0xFFFFCB2E)
    val tangerine = Color(0xFFFF6A2B)
    val rose = Color(0xFFFF9FD0)
    val forest = Color(0xFF00463C)
    /** Between [forest] and [mint], for lettering that stays in the background. */
    val fern = Color(0xFF0B7A62)
    val paper = Color(0xFFFFF6FB)

    /** Each month's color, from winter blue over spring green and summer yellow to autumn red. */
    val months = listOf(Color(0xFF6E8BFF), Color(0xFF45B8FF), Color(0xFF2CE0D0), Color(0xFF4AE88C), Color(0xFFA9EE42), Color(0xFFFFE03D),
        Color(0xFFFFB224), Color(0xFFFF7D2E), Color(0xFFFF5242), Color(0xFFFF5391), Color(0xFFE66BF0), Color(0xFFA97CFF))
}
