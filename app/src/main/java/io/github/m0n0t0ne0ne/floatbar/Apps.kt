package io.github.m0n0t0ne0ne.floatbar

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.util.Log
import android.util.LruCache

/**
 * One launchable activity. [label] is what the launcher shows (the activity label); [appLabel] is
 * the application's own name, which can differ (SoundScream's launcher label is "SNDSCR").
 */
data class AppEntry(
    val component: ComponentName,
    val label: String,
    val appLabel: String,
) {
    fun matches(q: String) =
        label.contains(q, true) || appLabel.contains(q, true) || component.packageName.contains(q, true)
}

object Apps {
    private const val TAG = "Cameo"

    /** Nothing OS pop-up view mode: WindowConfiguration.WINDOWING_MODE_WINDOWFORM on this phone. */
    private const val WINDOWING_MODE_NT_POPUP = 102
    private const val KEY_LAUNCH_WINDOWING_MODE = "android.activity.windowingMode"

    /**
     * Close an app for real and forget its red dot. With Shizuku the task is removed and the app
     * force-stopped (works even while it's on screen); without it only a background process can be ended.
     */
    fun close(context: Context, pkg: String) {
        val svc = Shiz.service
        val tasks = Shiz.tasks()
        if (svc != null && tasks != null) {
            val mine = tasks.filter { it.pkg == pkg }
            try {
                if (mine.isEmpty()) svc.close(0, pkg) else mine.forEach { svc.close(it.id, pkg) }
            } catch (e: Exception) {
                Log.w(TAG, "Shizuku close failed for $pkg", e)
            }
        } else {
            try {
                context.getSystemService(android.app.ActivityManager::class.java).killBackgroundProcesses(pkg)
            } catch (e: Exception) {
                Log.w(TAG, "could not close $pkg", e)
            }
        }
    }

    private val iconCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun clearIconCache() = iconCache.evictAll()

    fun launchable(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            .asSequence()
            .filter { it.activityInfo.packageName != context.packageName }
            .map {
                AppEntry(
                    ComponentName(it.activityInfo.packageName, it.activityInfo.name),
                    it.loadLabel(pm).toString(),
                    it.activityInfo.applicationInfo.loadLabel(pm).toString(),
                )
            }
            .distinctBy { it.component }
            .sortedBy { it.label.lowercase() }
            .toList()
    }

    fun exists(context: Context, c: ComponentName): Boolean = try {
        context.packageManager.getActivityInfo(c, PackageManager.ComponentInfoFlags.of(0L))
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * The app's icon drawn into a circle of [sizePx]: its own icon when one is set for it
     * (Prefs.iconFor), otherwise in the bar's [style].
     */
    fun roundIcon(context: Context, c: ComponentName, sizePx: Int, style: String = Prefs(context).iconStyle): Bitmap? {
        val prefs = Prefs(context)
        val own = prefs.iconFor(c) ?: return iconInStyle(context, c, sizePx, style)
        val look = prefs.lookFor(c) ?: return iconInStyle(context, c, sizePx, own)
        return customIcon(context, c, sizePx, own, look)
    }

    /** The icon [source] stands for (ICONS_ORIGINAL, a pack, a pack icon or a picture); the app's own if it's missing. */
    private fun sourceDrawable(context: Context, c: ComponentName, source: String, appIcon: Drawable?): Drawable? = when {
        source.startsWith(Prefs.ICONS_PACK_PREFIX) ->
            IconPacks.icon(context, source.removePrefix(Prefs.ICONS_PACK_PREFIX), c)
        source.startsWith(Prefs.ICONS_PACK_ICON_PREFIX) -> {
            val rest = source.removePrefix(Prefs.ICONS_PACK_ICON_PREFIX)
            IconPacks.drawable(context, rest.substringBefore(':'), rest.substringAfter(':'))
        }
        source.startsWith(Prefs.ICONS_IMAGE_PREFIX) ->
            android.graphics.BitmapFactory.decodeFile(
                java.io.File(customIconDir(context), source.removePrefix(Prefs.ICONS_IMAGE_PREFIX)).path
            )?.let { android.graphics.drawable.BitmapDrawable(context.resources, it) }
        else -> null
    } ?: appIcon

    /** [source] drawn in [look]: glyph colour, background, plate colour and size. */
    fun customIcon(context: Context, c: ComponentName, sizePx: Int, source: String, look: IconLook): Bitmap? {
        val key = c.flattenToString() + "@" + sizePx + "@" + source + "@" + look.encode()
        iconCache.get(key)?.let { return it }
        val appIcon = try { context.packageManager.getActivityIcon(c) } catch (_: Exception) { null }
        val src = sourceDrawable(context, c, source, appIcon) ?: return null

        // The icon in its own colours, filling the square.
        val colour = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        src.setBounds(0, 0, sizePx, sizePx)
        src.draw(Canvas(colour))

        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val half = sizePx / 2f
        canvas.clipPath(Path().apply { addCircle(half, half, half, Path.Direction.CW) })
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val plate = IconLook.plateColour(context, look.plate)

        when (look.background) {
            IconLook.BG_SOLID -> canvas.drawCircle(half, half, half, Paint(paint).apply { color = plate })
            IconLook.BG_GLASS -> {
                // A see-through plate with a light rim and a soft sheen across the top.
                canvas.drawCircle(half, half, half, Paint(paint).apply { color = (plate and 0x00FFFFFF) or (0x66 shl 24) })
                canvas.drawCircle(half, half, half, Paint(paint).apply {
                    shader = android.graphics.LinearGradient(0f, 0f, 0f, sizePx.toFloat(),
                        0x33FFFFFF, 0x00FFFFFF, android.graphics.Shader.TileMode.CLAMP)
                })
                val rim = sizePx * 0.03f
                canvas.drawCircle(half, half, half - rim / 2, Paint(paint).apply {
                    style = Paint.Style.STROKE; strokeWidth = rim; color = 0x40FFFFFF
                })
            }
            IconLook.BG_BLUR -> {
                // The icon's own colours, blurred (shrunk right down and stretched back) and dimmed a little.
                val tiny = Bitmap.createScaledBitmap(colour, maxOf(4, sizePx / 12), maxOf(4, sizePx / 12), true)
                val soft = Bitmap.createScaledBitmap(tiny, sizePx / 3, sizePx / 3, true)
                val grow = sizePx * 0.2f
                canvas.drawBitmap(soft, null, android.graphics.RectF(-grow, -grow, sizePx + grow, sizePx + grow), paint)
                canvas.drawColor(0x40000000)
            }
        }

        if (look.glyph == IconLook.GLYPH_ORIGINAL) {
            val frac = when (look.size) { IconLook.SIZE_SMALL -> 0.6f; IconLook.SIZE_MEDIUM -> 0.78f; else -> 1f }
            val d = sizePx * frac
            canvas.drawBitmap(colour, null, android.graphics.RectF(half - d / 2, half - d / 2, half + d / 2, half + d / 2), paint)
        } else {
            val fg = if (look.glyph == IconLook.GLYPH_BLACK) Color.parseColor("#111111")
            else context.getColor(android.R.color.system_neutral1_50)
            val frac = when (look.size) { IconLook.SIZE_SMALL -> 0.38f; IconLook.SIZE_MEDIUM -> GLYPH_FRACTION; else -> 0.62f }
            canvas.drawBitmap(normaliseGlyph(glyphOf(src, sizePx, fg), sizePx, frac), 0f, 0f, paint)
        }
        iconCache.put(key, bmp)
        return bmp
    }

    /** Folder holding pictures chosen as app icons. */
    fun customIconDir(context: Context) = java.io.File(context.filesDir, "icons").apply { mkdirs() }

    /** The app's icon in exactly [style] (any value Prefs.iconFor can hold), drawn into a circle of [sizePx]. */
    fun iconInStyle(context: Context, c: ComponentName, sizePx: Int, style: String): Bitmap? {
        val key = c.flattenToString() + "@" + sizePx + "@" + style
        iconCache.get(key)?.let { return it }
        val original = try {
            context.packageManager.getActivityIcon(c)
        } catch (_: Exception) {
            return null
        }
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val half = sizePx / 2f
        canvas.clipPath(Path().apply { addCircle(half, half, half, Path.Direction.CW) })

        val drawn = when {
            style == Prefs.ICONS_THEMED -> drawThemed(context, canvas, original, sizePx)
            style.startsWith(Prefs.ICONS_PACK_PREFIX) ->
                IconPacks.icon(context, style.removePrefix(Prefs.ICONS_PACK_PREFIX), c)?.let {
                    it.setBounds(0, 0, sizePx, sizePx); it.draw(canvas); true
                } ?: false
            style.startsWith(Prefs.ICONS_PACK_ICON_PREFIX) -> {
                val rest = style.removePrefix(Prefs.ICONS_PACK_ICON_PREFIX)
                val pkg = rest.substringBefore(':')
                IconPacks.drawable(context, pkg, rest.substringAfter(':'))?.let {
                    it.setBounds(0, 0, sizePx, sizePx); it.draw(canvas); true
                } ?: false
            }
            style.startsWith(Prefs.ICONS_IMAGE_PREFIX) -> {
                val file = java.io.File(customIconDir(context), style.removePrefix(Prefs.ICONS_IMAGE_PREFIX))
                android.graphics.BitmapFactory.decodeFile(file.path)?.let {
                    canvas.drawBitmap(it, null, android.graphics.RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()),
                        Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
                    true
                } ?: false
            }
            else -> false
        }
        if (!drawn) {
            original.setBounds(0, 0, sizePx, sizePx)
            original.draw(canvas)
        }
        iconCache.put(key, bmp)
        return bmp
    }

    /**
     * Nothing's themed look: the app's monochrome layer in system_neutral1_50 on system_neutral1_900
     * (the colours Nothing Launcher uses for its themed icon pack in dark mode).
     * Returns false when the app has no monochrome layer, so the original icon is used instead.
     */
    private fun drawThemed(context: Context, canvas: Canvas, icon: Drawable, size: Int): Boolean {
        val bg = context.getColor(android.R.color.system_neutral1_900)
        val fg = context.getColor(android.R.color.system_neutral1_50)
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bg })
        // Apps draw their glyphs at very different sizes inside the icon (a calculator's can be half
        // the size of a shield's), so scale every glyph to the same visual size.
        canvas.drawBitmap(normaliseGlyph(glyphOf(icon, size, fg), size), 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        return true
    }

    /** The icon's logo alone, in [fg]: its monochrome layer, or the best guess at one. */
    private fun glyphOf(icon: Drawable, size: Int, fg: Int): Bitmap {
        val adaptive = icon as? AdaptiveIconDrawable
        val mono = adaptive?.monochrome
        return when {
            mono != null -> tintedLayer(mono, size, fg)
            // No monochrome layer: the foreground layer alone is usually the logo, with any
            // artwork (a seasonal pattern, a colour plate) in the background layer. Nothing's
            // launcher themes these icons the same way.
            adaptive != null -> glyphFromForeground(adaptive, size, fg) ?: glyphFromColourIcon(icon, size, fg)
            else -> silhouette(icon, size, fg) ?: glyphFromColourIcon(icon, size, fg)
        }
    }

    /**
     * Icons drawn on a transparent background (icon pack icons, cut-out pictures): every visible
     * pixel in [fg], keeping its opacity, so strokes stay strokes and fills become solid shapes, the
     * way Clear makes its white icons. Null when the icon covers most of its square (a plate or a
     * photo), where only the brightness method can find the logo.
     */
    private fun silhouette(icon: Drawable, size: Int, fg: Int): Bitmap? {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val m = icon.constantState?.newDrawable()?.mutate() ?: icon.mutate()
        m.setBounds(0, 0, size, size)
        m.draw(Canvas(out))
        val px = IntArray(size * size)
        out.getPixels(px, 0, size, 0, 0, size, size)
        val c = size / 2f
        var inside = 0
        var clear = 0
        for (y in 0 until size) for (x in 0 until size) {
            val dx = x + 0.5f - c
            val dy = y + 0.5f - c
            if (dx * dx + dy * dy > c * c) continue
            inside++
            if ((px[y * size + x] ushr 24) < 32) clear++
        }
        if (clear < inside * SILHOUETTE_MIN_CLEAR) return null
        val rgb = fg and 0x00FFFFFF
        for (i in px.indices) px[i] = (px[i] and 0xFF000000.toInt()) or rgb
        out.setPixels(px, 0, size, 0, 0, size, size)
        return out
    }

    /** Share of the icon's circle that must be transparent for it to be drawn as a silhouette. */
    private const val SILHOUETTE_MIN_CLEAR = 0.2f

    /** An adaptive icon layer drawn at [size], in its own colours, or tinted [tint] keeping only its shape. */
    private fun drawLayer(layer: Drawable, size: Int, tint: Int? = null): Bitmap {
        val raw = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val m = layer.constantState?.newDrawable()?.mutate() ?: layer.mutate()
        if (tint != null) m.colorFilter = PorterDuffColorFilter(tint, PorterDuff.Mode.SRC_IN)
        // Adaptive layers are 108 units with the visible 72 in the middle; extend the bounds to match.
        val pad = size / 4
        m.setBounds(-pad, -pad, size + pad, size + pad)
        m.draw(Canvas(raw))
        return raw
    }

    private fun tintedLayer(layer: Drawable, size: Int, fg: Int) = drawLayer(layer, size, fg)

    private fun lum(p: Int) =
        (0.299f * ((p shr 16) and 0xFF) + 0.587f * ((p shr 8) and 0xFF) + 0.114f * (p and 0xFF)) / 255f

    /**
     * The glyph from the foreground layer, or null when that layer is a plate covering most of the
     * icon (then the colour method does better).
     *
     * Each foreground pixel's opacity follows how much it stands out in brightness from the
     * background layer, as it would on the real icon. Parts that contrast strongly are solid (Amazon's
     * black smile on tan, Spectra's bright arcs on near-black); parts close to the background stay
     * faint, as an outline (Spectra's dark track); details painted in the background's own shade
     * become cut-outs (NCalc's keys on its calculator body).
     */
    private fun glyphFromForeground(icon: AdaptiveIconDrawable, size: Int, fg: Int): Bitmap? {
        val foreground = icon.foreground ?: return null
        val src = drawLayer(foreground, size)
        val px = IntArray(size * size)
        src.getPixels(px, 0, size, 0, 0, size, size)
        val c = size / 2f
        var inside = 0
        var covered = 0
        for (y in 0 until size) for (x in 0 until size) {
            val dx = x + 0.5f - c
            val dy = y + 0.5f - c
            if (dx * dx + dy * dy > c * c) continue
            inside++
            if ((px[y * size + x] ushr 24) > 128) covered++
        }
        if (covered == 0 || covered > inside * FOREGROUND_MAX_COVER) return null

        // The background's brightness: its average over the visible circle.
        val bgLum = icon.background?.let { layer ->
            val bpx = IntArray(size * size)
            drawLayer(layer, size).getPixels(bpx, 0, size, 0, 0, size, size)
            var sum = 0f
            var count = 0
            for (y in 0 until size) for (x in 0 until size) {
                val dx = x + 0.5f - c
                val dy = y + 0.5f - c
                val p = bpx[y * size + x]
                if (dx * dx + dy * dy > c * c || (p ushr 24) <= 128) continue
                sum += lum(p); count++
            }
            if (count > 0) sum / count else null
        } ?: 1f - lum(px[(size / 2) * size + size / 2]) // no background: assume it contrasts with the middle

        val fgRgb = fg and 0x00FFFFFF
        for (i in px.indices) {
            val p = px[i]
            val a = (p ushr 24) / 255f
            val stand = (kotlin.math.abs(lum(p) - bgLum) / FOREGROUND_SOLID).coerceIn(0f, 1f)
            px[i] = ((a * stand * 255).toInt() shl 24) or fgRgb
        }
        src.setPixels(px, 0, size, 0, 0, size, size)
        return src
    }

    /** Brightness difference from the background at which a foreground part is fully solid. */
    private const val FOREGROUND_SOLID = 0.45f

    /** Share of the visible icon a foreground layer may cover and still be used as the glyph. */
    private const val FOREGROUND_MAX_COVER = 0.6f

    /** Re-centres a glyph and scales it so its larger side is [fraction] of the icon. */
    private fun normaliseGlyph(src: Bitmap, size: Int, fraction: Float = GLYPH_FRACTION): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        var l = w; var t = h; var r = -1; var b = -1
        for (y in 0 until h) for (x in 0 until w) {
            if ((px[y * w + x] ushr 24) > 24) {
                if (x < l) l = x; if (x > r) r = x; if (y < t) t = y; if (y > b) b = y
            }
        }
        if (r < l || b < t) return src
        val gw = (r - l + 1).toFloat(); val gh = (b - t + 1).toFloat()
        val scale = size * fraction / maxOf(gw, gh)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val dw = gw * scale; val dh = gh * scale
        val dst = android.graphics.RectF((size - dw) / 2f, (size - dh) / 2f, (size + dw) / 2f, (size + dh) / 2f)
        Canvas(out).drawBitmap(src, Rect(l, t, r + 1, b + 1), dst, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }

    /** Visual size of every themed glyph, as a fraction of the icon circle. */
    private const val GLYPH_FRACTION = 0.5f

    /**
     * Glyphs made from colour icons: brightness differences from the icon's background below
     * [GLYPH_NOISE] are dropped, and the glyph is fully opaque [GLYPH_RAMP] above that.
     */
    private const val GLYPH_NOISE = 0.08f
    private const val GLYPH_RAMP = 0.14f

    /**
     * Apps without a monochrome layer: render the colour icon, then keep only what stands out from
     * its own background (by brightness) as a single-colour glyph, so it matches the themed icons.
     */
    private fun glyphFromColourIcon(icon: Drawable, size: Int, fg: Int): Bitmap {
        val src = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(src)
        val inset = (size * 0.12f).toInt()
        c.clipPath(Path().apply { addCircle(size / 2f, size / 2f, size / 2f - inset, Path.Direction.CW) })
        icon.setBounds(inset, inset, size - inset, size - inset)
        icon.draw(c)

        val px = IntArray(size * size)
        src.getPixels(px, 0, size, 0, 0, size, size)
        fun lum(p: Int) = (0.299f * ((p shr 16) and 0xFF) + 0.587f * ((p shr 8) and 0xFF) + 0.114f * (p and 0xFF)) / 255f

        // The icon's own background: average brightness on a ring just inside the visible circle.
        var sum = 0f
        var n = 0
        val r = size / 2f - inset - 3f
        for (i in 0 until 48) {
            val a = i * Math.PI * 2 / 48
            val x = (size / 2f + r * Math.cos(a)).toInt().coerceIn(0, size - 1)
            val y = (size / 2f + r * Math.sin(a)).toInt().coerceIn(0, size - 1)
            val p = px[y * size + x]
            if ((p ushr 24) > 128) { sum += lum(p); n++ }
        }
        val ref = if (n > 0) sum / n else 0f
        val fgRgb = fg and 0x00FFFFFF
        for (i in px.indices) {
            val p = px[i]
            val a = (p ushr 24) / 255f
            // Ignore small differences (gradients and texture in the icon's background, which
            // otherwise came out as a faint grey disc and kept the glyph from being scaled up), and
            // make anything that clearly stands out solid, so a multi-colour detail such as a
            // striped ribbon reads as one shape.
            val diff = kotlin.math.abs(lum(p) - ref)
            val contrast = ((diff - GLYPH_NOISE) / GLYPH_RAMP).coerceIn(0f, 1f)
            val outA = (a * contrast * 255).toInt()
            px[i] = (outA shl 24) or fgRgb
        }
        src.setPixels(px, 0, size, 0, 0, size, size)
        return src
    }

    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun launch(
        context: Context,
        c: ComponentName,
        asPopUp: Boolean,
        index: Int,
    ) {
        if (Shiz.service == null) {
            startNormally(context, c, asPopUp, index)
            return
        }
        // Task juggling goes through Shizuku binder calls, so keep it off the main thread.
        worker.execute {
            if (!launchWithShizuku(context, c, asPopUp)) main.post { startNormally(context, c, asPopUp, index) }
        }
    }


    private fun startNormally(context: Context, c: ComponentName, asPopUp: Boolean, index: Int) {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(c)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        // Apps started from outside Nothing's launcher are created full screen and then shrunk into
        // the pop-up; skipping the open animation makes the window appear straight in its pop-up
        // spot (a custom transition is overridden by Nothing and brings the slide-up back).
        if (asPopUp) intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        val options = if (asPopUp) popUpOptions(context, index) else null
        try {
            context.startActivity(intent, options)
        } catch (e: Exception) {
            Log.w(TAG, "pop-up launch failed for $c, retrying normally", e)
            context.startActivity(intent)
        }
    }

    /**
     * With Shizuku (worker thread):
     *  - an app already showing as a pop-up is left as it is;
     *  - any other pop-up is sent to the background first, and we wait until it has settled, so
     *    Nothing neither bubbles it nor plays its exit animation over the new window (that collision
     *    left new pop-ups invisible with only their drag handle showing);
     *  - an app waiting in the background (closed with ✕) is brought back where it left off;
     *  - an app that is open full screen is turned into a pop-up.
     * Returns false when the app should be started normally.
     */
    private fun launchWithShizuku(context: Context, c: ComponentName, asPopUp: Boolean): Boolean {
        val svc = Shiz.service ?: return false
        val tasks = Shiz.tasks() ?: return false
        return try {
            val existing = tasks.filter { it.pkg == c.packageName }
            if (asPopUp && existing.any { it.mode == WINDOWING_MODE_NT_POPUP && it.visible }) return true

            val others = if (asPopUp) tasks.filter { it.mode == WINDOWING_MODE_NT_POPUP && it.pkg != c.packageName } else emptyList()
            others.forEach { svc.moveToBack(it.id) }

            // Prefer the app's open task; otherwise the one waiting in the background (closed with ✕).
            val reuse = existing.firstOrNull { it.visible && it.mode != WINDOWING_MODE_NT_POPUP }
                ?: existing.firstOrNull()

            // Wait (up to ~1.2 s) until the old pop-ups have settled in the background.
            val othersIds = others.map { it.id }.toSet()
            if (othersIds.isNotEmpty()) {
                for (i in 0 until 12) {
                    val now = Shiz.tasks() ?: break
                    if (now.none { it.id in othersIds && (it.mode == WINDOWING_MODE_NT_POPUP || it.visible) }) break
                    Thread.sleep(100)
                }
                Thread.sleep(200) // let the exit transition finish drawing
            }

            if (reuse != null) {
                // Brings it back where it left off; Nothing plays its own pop-up entrance for this.
                return svc.restore(reuse.id, if (asPopUp) WINDOWING_MODE_NT_POPUP else 1) >= 0
            }
            false // start fresh
        } catch (e: Exception) {
            Log.w(TAG, "Shizuku launch failed for $c", e)
            false
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun popUpOptions(context: Context, index: Int): Bundle {
        // No launch bounds: Nothing sizes and places pop-up windows itself.
        return ActivityOptions.makeBasic().toBundle().apply { putInt(KEY_LAUNCH_WINDOWING_MODE, WINDOWING_MODE_NT_POPUP) }
    }

}
