package io.github.m0n0t0ne0ne.floatbar

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences

/**
 * Everything the bar remembers between runs. With [draft], a separate copy the settings screen edits
 * and previews; nothing in it reaches the bar until Apply copies it over ([copyFrom]).
 */
class Prefs(context: Context, draft: Boolean = false) {
    private val sp = context.getSharedPreferences(if (draft) "floatbar_draft" else "floatbar", Context.MODE_PRIVATE)

    /** Calls [listener] on every change, until [unlisten]. The caller must hold on to it. */
    fun listen(listener: SharedPreferences.OnSharedPreferenceChangeListener) = sp.registerOnSharedPreferenceChangeListener(listener)

    fun unlisten(listener: SharedPreferences.OnSharedPreferenceChangeListener) = sp.unregisterOnSharedPreferenceChangeListener(listener)

    /** Take over [other]'s values for [keys] (LOOK_KEYS, APP_KEYS). */
    fun copyFrom(other: Prefs, keys: List<String>) {
        val from = other.sp.all
        sp.edit().apply {
            for (k in keys) when (val v = from[k]) {
                null -> remove(k)
                is Boolean -> putBoolean(k, v)
                is Float -> putFloat(k, v)
                is Int -> putInt(k, v)
                is String -> putString(k, v)
                is Set<*> -> putStringSet(k, v.filterIsInstance<String>().toSet())
                else -> error("unexpected value for $k")
            }
        }.apply()
    }

    fun differsFrom(other: Prefs, keys: List<String>): Boolean {
        val a = sp.all
        val b = other.sp.all
        return keys.any { a[it] != b[it] }
    }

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

    /** [centerYFraction] counts from the top of the screen; it used to count from below the status bar. */
    var measuredFromTop: Boolean
        get() = sp.getBoolean(KEY_FROM_TOP, false)
        set(value) = sp.edit().putBoolean(KEY_FROM_TOP, value).apply()

    /** The bar can't be dragged to another place. */
    var positionLocked: Boolean
        get() = sp.getBoolean(KEY_LOCKED, false)
        set(value) = sp.edit().putBoolean(KEY_LOCKED, value).apply()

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

    /** The open dock holds two lines of icons: the apps in [secondRow] on the second, the rest on the first. */
    var twoRows: Boolean
        get() = sp.getBoolean(KEY_TWO_ROWS, false)
        set(value) = sp.edit().putBoolean(KEY_TWO_ROWS, value).apply()

    var secondRow: Set<ComponentName>
        get() = (sp.getStringSet(KEY_SECOND_ROW, emptySet()) ?: emptySet())
            .mapNotNull { ComponentName.unflattenFromString(it) }.toSet()
        set(value) = sp.edit().putStringSet(KEY_SECOND_ROW, value.map { it.flattenToString() }.toSet()).apply()

    /** [apps] as the dock's first and second line, each starting next to the settings button. */
    fun rows(): Pair<List<ComponentName>, List<ComponentName>> {
        if (!twoRows) return apps to emptyList()
        val second = secondRow
        return apps.partition { it !in second }
    }

    /**
     * One-time: the second line used to start by itself after a number of apps, filled in pairs
     * across the dock. Keep every app where it was.
     */
    fun migrateRows() {
        if (sp.contains(KEY_TWO_ROWS)) return
        val after = sp.getInt("line_break_after", 0)
        val list = apps
        val two = after != 0 && list.size > after
        if (two) {
            val (first, second) = list.withIndex().partition { it.index % 2 == 0 }
            apps = (first + second).map { it.value }
            secondRow = second.map { it.value }.toSet()
        }
        twoRows = two
    }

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

    private val icons = context.getSharedPreferences("floatbar_icons", Context.MODE_PRIVATE)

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
        private const val KEY_TWO_ROWS = "two_rows"
        private const val KEY_SECOND_ROW = "second_row"
        private const val KEY_FROM_TOP = "center_y_from_top"
        private const val KEY_LOCKED = "position_locked"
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

        /** What the settings page's Apply brings to the bar, and what the apps page's does. */
        val LOOK_KEYS = listOf(
            KEY_BAR_COLOR, KEY_BAR_OPACITY, KEY_BAR_SHAPE, KEY_HORIZONTAL, KEY_WALLPAPER_TONE, KEY_BAR_OUTLINE,
            KEY_DOT_COLOR, KEY_DOT_WALLPAPER_TONE, KEY_ICONS, KEY_POPUP, KEY_LONG_PRESS_OTHER,
        )
        val APP_KEYS = listOf(KEY_APPS, KEY_TWO_ROWS, KEY_SECOND_ROW)
    }
}
