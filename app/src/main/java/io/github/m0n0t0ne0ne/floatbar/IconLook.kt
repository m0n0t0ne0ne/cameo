package io.github.m0n0t0ne0ne.floatbar

import android.content.Context
import android.graphics.Color

/**
 * How one app's own icon is drawn: the glyph's colour (or the icon in its own colours), what sits
 * behind it, the plate's colour and how big the glyph is.
 */
data class IconLook(
    val glyph: String = GLYPH_ORIGINAL,
    val background: String = BG_NONE,
    val plate: String = PLATE_GRAPHITE,
    val size: String = SIZE_LARGE,
) {
    fun encode() = "$glyph,$background,$plate,$size"

    /** Whether the plate colour shows (Solid and Glass use it). */
    val usesPlate get() = background == BG_SOLID || background == BG_GLASS

    companion object {
        const val GLYPH_WHITE = "white"
        const val GLYPH_BLACK = "black"
        const val GLYPH_ORIGINAL = "original"

        const val BG_NONE = "none"
        const val BG_GLASS = "glass"
        const val BG_SOLID = "solid"

        const val PLATE_GRAPHITE = "graphite"
        const val PLATE_WHITE = "white"
        const val PLATE_GREY = "grey"
        const val PLATE_DARK = "dark"

        const val SIZE_SMALL = "small"
        const val SIZE_MEDIUM = "medium"
        const val SIZE_LARGE = "large"

        /** The icon as it comes, filling the circle: how app icons looked before looks existed. */
        val DEFAULT = IconLook()

        /** Nothing's themed icon: a light glyph on a graphite plate. */
        val THEMED = IconLook(GLYPH_WHITE, BG_SOLID, PLATE_GRAPHITE, SIZE_MEDIUM)

        val PLATES = listOf(
            PLATE_GRAPHITE to "Nothing graphite",
            PLATE_WHITE to "White",
            PLATE_GREY to "Grey",
            PLATE_DARK to "Dark grey",
        )

        fun decode(s: String?): IconLook? {
            val p = s?.split(',') ?: return null
            if (p.size != 4) return null
            // "blur" was a background once; glass is the closest to it.
            return IconLook(p[0], if (p[1] == "blur") BG_GLASS else p[1], p[2], p[3])
        }

        /** [PLATES], then every colour of the current wallpaper (BarStyle.TONE_* keys). */
        fun plates(context: Context, keep: String? = null) =
            PLATES + BarStyle.wallpaperTones(context, keep).map { it.key to "Wallpaper · ${it.label}" }

        fun plateColour(context: Context, key: String): Int = when (key) {
            PLATE_WHITE -> Color.WHITE
            PLATE_GREY -> Color.parseColor("#8E8E8E")
            PLATE_DARK -> Color.parseColor("#3D4043")
            PLATE_GRAPHITE -> context.getColor(android.R.color.system_neutral1_900)
            else -> BarStyle.tone(context, key) ?: context.getColor(android.R.color.system_neutral1_900)
        }
    }
}
