package io.github.m0n0t0ne0ne.floatbar

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Color
import kotlin.math.abs

/** Colours for the bar, derived from the user's colour preset and opacity. */
data class BarStyle(
    val fill: Int,
    val dot: Int,
    val accent: Int,
    val outline: Int,
) {
    /** One colour picked up from the wallpaper, offered under the Wallpaper preset. */
    data class Tone(val key: String, val label: String, val color: Int)

    companion object {
        private val RED = Color.parseColor("#D71921")

        // Wallpaper colours: the three the wallpaper reports itself, then the Material You palette
        // Android builds from it (it follows your wallpaper unless you picked a theme colour).
        const val TONE_PRIMARY = "wp_primary"
        const val TONE_SECONDARY = "wp_secondary"
        const val TONE_TERTIARY = "wp_tertiary"
        const val TONE_ACCENT = "accent1"
        const val TONE_ACCENT2 = "accent2"
        const val TONE_ACCENT3 = "accent3"
        const val TONE_DEEP = "accent1_deep"
        const val TONE_LIGHT = "accent1_light"
        const val TONE_MUTED = "neutral2"

        private val TONES = listOf(
            TONE_PRIMARY to "Main",
            TONE_SECONDARY to "Second",
            TONE_TERTIARY to "Third",
            TONE_ACCENT to "Accent",
            TONE_ACCENT2 to "Soft",
            TONE_ACCENT3 to "Contrast",
            TONE_DEEP to "Deep",
            TONE_LIGHT to "Light",
            TONE_MUTED to "Muted",
        )

        private fun wallpaperColors(context: Context) = try {
            WallpaperManager.getInstance(context).getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
        } catch (_: Exception) {
            null
        }

        /** The colour for wallpaper tone [key], or null if this wallpaper doesn't have one. */
        fun tone(context: Context, key: String): Int? {
            val wc by lazy { wallpaperColors(context) }
            return when (key) {
                TONE_PRIMARY -> wc?.primaryColor?.toArgb()
                TONE_SECONDARY -> wc?.secondaryColor?.toArgb()
                TONE_TERTIARY -> wc?.tertiaryColor?.toArgb()
                TONE_ACCENT -> context.getColor(android.R.color.system_accent1_500)
                TONE_ACCENT2 -> context.getColor(android.R.color.system_accent2_500)
                TONE_ACCENT3 -> context.getColor(android.R.color.system_accent3_500)
                TONE_DEEP -> context.getColor(android.R.color.system_accent1_800)
                TONE_LIGHT -> context.getColor(android.R.color.system_accent1_100)
                TONE_MUTED -> context.getColor(android.R.color.system_neutral2_700)
                else -> null
            }
        }

        /**
         * Every colour the current wallpaper offers, in a fixed order. Colours that look the same
         * as an earlier one are left out, except [keep] (the one currently chosen).
         */
        fun wallpaperTones(context: Context, keep: String? = null): List<Tone> {
            val out = mutableListOf<Tone>()
            for ((key, label) in TONES) {
                val c = tone(context, key) ?: continue
                if (key != keep && out.any { close(it.color, c) }) continue
                out += Tone(key, label, c)
            }
            return out
        }

        private fun close(a: Int, b: Int) =
            abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) +
                abs(Color.blue(a) - Color.blue(b)) < 30

        fun baseColor(context: Context, preset: String, wallpaperTone: String = TONE_PRIMARY): Int = when (preset) {
            // The same colour Nothing uses for folders, widgets and themed icon backgrounds
            // (system_neutral1_900: #181C1E with your current wallpaper), so it follows theme changes.
            Prefs.BAR_GRAPHITE -> context.getColor(android.R.color.system_neutral1_900)
            Prefs.BAR_WHITE -> Color.parseColor("#F2F2F2")
            Prefs.BAR_RED -> RED
            Prefs.BAR_WALLPAPER -> tone(context, wallpaperTone) ?: tone(context, TONE_PRIMARY) ?: Color.BLACK
            else -> Color.BLACK
        }

        fun from(context: Context, prefs: Prefs = Prefs(context)): BarStyle {
            val base = baseColor(context, prefs.barColorPreset, prefs.wallpaperTone)
            val alpha = (prefs.barOpacity * 255).toInt().coerceIn(0, 255)
            val fill = (base and 0x00FFFFFF) or (alpha shl 24)
            val light = Color.luminance(base) > 0.5f
            val accent = if (prefs.dotColorPreset == Prefs.BAR_RED) {
                // Keep the default red dot readable: on a red-ish bar (the Red preset, or a red
                // wallpaper colour) it turns white. A colour picked on purpose is used as it is.
                val reddish = prefs.barColorPreset == Prefs.BAR_RED || isReddish(base)
                if (reddish) (if (light) Color.parseColor("#1A1A1A") else Color.WHITE) else RED
            } else {
                baseColor(context, prefs.dotColorPreset, prefs.dotWallpaperTone) or 0xFF000000.toInt()
            }
            return BarStyle(
                fill = fill,
                dot = if (light) Color.parseColor("#1A1A1A") else Color.parseColor("#E8E8E8"),
                accent = accent,
                outline = when {
                    !prefs.barOutline -> Color.TRANSPARENT
                    light -> Color.parseColor("#26000000")
                    else -> Color.parseColor("#26FFFFFF")
                },
            )
        }

        private fun isReddish(c: Int): Boolean {
            val hsv = FloatArray(3)
            Color.colorToHSV(c, hsv)
            return (hsv[0] < 20f || hsv[0] > 340f) && hsv[1] > 0.45f && hsv[2] > 0.35f
        }
    }
}
