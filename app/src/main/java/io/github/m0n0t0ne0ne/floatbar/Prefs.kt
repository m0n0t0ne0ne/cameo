package io.github.m0n0t0ne0ne.floatbar

import android.content.ComponentName
import android.content.Context

/** Everything the bar remembers between runs. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("floatbar", Context.MODE_PRIVATE)

    var apps: List<ComponentName>
        get() = (sp.getString(KEY_APPS, "") ?: "")
            .split('|')
            .mapNotNull { ComponentName.unflattenFromString(it) }
        set(value) = sp.edit()
            .putString(KEY_APPS, value.joinToString("|") { it.flattenToString() })
            .apply()

    /** true = docked on the left edge, false = right edge. */
    var onLeft: Boolean
        get() = sp.getBoolean(KEY_LEFT, false)
        set(value) = sp.edit().putBoolean(KEY_LEFT, value).apply()

    /** Centre of the collapsed bar as a fraction of screen height. */
    var centerYFraction: Float
        get() = sp.getFloat(KEY_Y, 0.42f)
        set(value) = sp.edit().putFloat(KEY_Y, value.coerceIn(0f, 1f)).apply()

    var barEnabled: Boolean
        get() = sp.getBoolean(KEY_ENABLED, true)
        set(value) = sp.edit().putBoolean(KEY_ENABLED, value).apply()

    /** Open apps in Nothing's pop-up window (true) or normally, full screen (false). */
    var openAsPopUp: Boolean
        get() = sp.getBoolean(KEY_POPUP, true)
        set(value) = sp.edit().putBoolean(KEY_POPUP, value).apply()

    /** Long press on a dock icon: true = open the app the other way (see [openAsPopUp]), false = close it. */
    var longPressOpensOtherWay: Boolean
        get() = sp.getBoolean(KEY_LONG_PRESS_OTHER, false)
        set(value) = sp.edit().putBoolean(KEY_LONG_PRESS_OTHER, value).apply()

    /** Open the dock as a row growing in from the screen edge (true) or as a column (false). */
    var openHorizontal: Boolean
        get() = sp.getBoolean(KEY_HORIZONTAL, false)
        set(value) = sp.edit().putBoolean(KEY_HORIZONTAL, value).apply()

    /** With more apps than this the open dock holds two lines; LINE_BREAK_NEVER keeps it to one. */
    var lineBreakAfter: Int
        get() = sp.getInt(KEY_LINE_BREAK, LINE_BREAK_NEVER).let {
            if (it == LINE_BREAK_NEVER) it else it.coerceIn(MIN_LINE_BREAK, MAX_LINE_BREAK)
        }
        set(value) = sp.edit().putInt(KEY_LINE_BREAK, value).apply()

    /** One of the BAR_* presets. */
    var barColorPreset: String
        get() = sp.getString(KEY_BAR_COLOR, BAR_BLACK) ?: BAR_BLACK
        set(value) = sp.edit().putString(KEY_BAR_COLOR, value).apply()

    /** One of the SHAPE_* bar shapes. */
    var barShape: String
        get() = sp.getString(KEY_BAR_SHAPE, SHAPE_CLASSIC) ?: SHAPE_CLASSIC
        set(value) = sp.edit().putString(KEY_BAR_SHAPE, value).apply()

    /** With the wallpaper preset: which of the wallpaper's colours to use (a BarStyle.TONE_* key). */
    var wallpaperTone: String
        get() = sp.getString(KEY_WALLPAPER_TONE, BarStyle.TONE_PRIMARY) ?: BarStyle.TONE_PRIMARY
        set(value) = sp.edit().putString(KEY_WALLPAPER_TONE, value).apply()

    /** Draw the thin lighter outline around the bar and its handle. */
    var barOutline: Boolean
        get() = sp.getBoolean(KEY_BAR_OUTLINE, true)
        set(value) = sp.edit().putBoolean(KEY_BAR_OUTLINE, value).apply()

    /** Colour of the bar's accent dot (red by default): one of the BAR_* presets. */
    var dotColorPreset: String
        get() = sp.getString(KEY_DOT_COLOR, BAR_RED) ?: BAR_RED
        set(value) = sp.edit().putString(KEY_DOT_COLOR, value).apply()

    /** With the wallpaper dot preset: which wallpaper colour (a BarStyle.TONE_* key). */
    var dotWallpaperTone: String
        get() = sp.getString(KEY_DOT_WALLPAPER_TONE, BarStyle.TONE_ACCENT) ?: BarStyle.TONE_ACCENT
        set(value) = sp.edit().putString(KEY_DOT_WALLPAPER_TONE, value).apply()

    /** Bar opacity, 0.4–1.0. */
    var barOpacity: Float
        get() = sp.getFloat(KEY_BAR_OPACITY, 0.7f)
        set(value) = sp.edit().putFloat(KEY_BAR_OPACITY, value.coerceIn(0.4f, 1f)).apply()

    /** ICONS_THEMED, ICONS_ORIGINAL, or ICONS_PACK_PREFIX + package. */
    var iconStyle: String
        get() = sp.getString(KEY_ICONS, ICONS_THEMED) ?: ICONS_THEMED
        set(value) = sp.edit().putString(KEY_ICONS, value).apply()

    /**
     * One app's own icon, overriding [iconStyle]: ICONS_THEMED, ICONS_ORIGINAL, ICONS_PACK_PREFIX +
     * package (that pack's icon for the app), ICONS_PACK_ICON_PREFIX + package + ":" + drawable
     * (any icon from a pack), or ICONS_IMAGE_PREFIX + file name (a picture in files/icons).
     * Null follows [iconStyle].
     */
    fun iconFor(c: ComponentName): String? = icons.getString(c.flattenToString(), null)

    fun setIconFor(c: ComponentName, style: String?) {
        icons.edit().apply { if (style == null) remove(c.flattenToString()) else putString(c.flattenToString(), style) }.apply()
    }

    /** How the app's own icon is drawn; null draws it as it comes (see [IconLook.DEFAULT]). */
    fun lookFor(c: ComponentName): IconLook? = IconLook.decode(icons.getString("look:" + c.flattenToString(), null))

    fun setLookFor(c: ComponentName, look: IconLook?) {
        val key = "look:" + c.flattenToString()
        icons.edit().apply { if (look == null) remove(key) else putString(key, look.encode()) }.apply()
    }

    private val icons =context.getSharedPreferences("floatbar_icons", Context.MODE_PRIVATE)

    var running: Set<String>
        get() = sp.getStringSet(KEY_RUNNING, emptySet()) ?: emptySet()
        set(value) = sp.edit().putStringSet(KEY_RUNNING, value).apply()

    /** One-time: Graphite now matches Nothing's opaque folder colour, so make it fully opaque once. */
    fun migrateGraphiteOpacity() {
        if (sp.getBoolean("graphite_v2", false)) return
        if (barColorPreset == BAR_GRAPHITE) barOpacity = 1f
        sp.edit().putBoolean("graphite_v2", true).apply()
    }

    var askedNotifications: Boolean
        get() = sp.getBoolean(KEY_ASKED_NOTIF, false)
        set(value) = sp.edit().putBoolean(KEY_ASKED_NOTIF, value).apply()

    companion object {
        /** Choices for when the dock starts a second line: after 2 to 12 apps, or never. */
        const val MIN_LINE_BREAK = 2
        const val MAX_LINE_BREAK = 12
        const val LINE_BREAK_NEVER = 0

        const val BAR_BLACK = "black"
        const val BAR_GRAPHITE = "graphite"
        const val BAR_WHITE = "white"
        const val BAR_RED = "red"
        const val BAR_WALLPAPER = "wallpaper"

        const val SHAPE_CLASSIC = "classic"
        const val SHAPE_MENISCUS = "meniscus"
        const val SHAPE_CAPSULE = "capsule"

        const val ICONS_THEMED = "themed"
        const val ICONS_ORIGINAL = "original"
        const val ICONS_PACK_PREFIX = "pack:"
        const val ICONS_PACK_ICON_PREFIX = "packicon:"
        const val ICONS_IMAGE_PREFIX = "image:"

        private const val KEY_BAR_COLOR = "bar_color"
        private const val KEY_BAR_OPACITY = "bar_opacity"
        private const val KEY_BAR_SHAPE = "bar_shape"
        private const val KEY_HORIZONTAL = "open_horizontal"
        private const val KEY_LINE_BREAK = "line_break_after"
        private const val KEY_WALLPAPER_TONE = "wallpaper_tone"
        private const val KEY_BAR_OUTLINE = "bar_outline"
        private const val KEY_DOT_COLOR = "dot_color"
        private const val KEY_DOT_WALLPAPER_TONE = "dot_wallpaper_tone"
        private const val KEY_ICONS = "icons"
        private const val KEY_RUNNING = "running"
        private const val KEY_APPS = "apps"
        private const val KEY_LEFT = "on_left"
        private const val KEY_Y = "center_y"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_POPUP = "open_as_popup"
        private const val KEY_LONG_PRESS_OTHER = "long_press_other_way"
        private const val KEY_ASKED_NOTIF = "asked_notif"
    }
}
