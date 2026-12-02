package io.github.m0n0t0ne0ne.floatbar

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.Manifest
import android.app.Activity
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** App icons the summary on the main page shows before counting the rest. */
private const val STRIP_ICONS = 10

private const val REQ_ICON_PICTURE = 7

/** Pictures chosen as app icons are kept as squares of this size. */
private const val ICON_PICTURE_PX = 256

/**
 * Settings. Two pages in one activity:
 *
 * Main: a live preview of the bar (drawn by the real [BarView]), then grouped cards for the bar's
 * look, the apps in it, how apps open, and the system services Cameo relies on. Every change
 * applies at once, to the preview and to the bar on screen.
 *
 * Apps: the bar order (drag, arrows, swipe to remove) and the list of installed apps to pick from.
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private val selected = mutableListOf<ComponentName>()
    private var all = emptyList<AppEntry>()
    private var shown = emptyList<AppEntry>()
    private var duplicateLabels = emptySet<String>()

    // Pages
    private lateinit var mainPage: View
    private lateinit var appsPage: View
    private var onAppsPage = false
    private var backCallback: Any? = null

    // Main page
    private lateinit var showSwitch: SysSwitch
    private lateinit var permissionCard: View
    private lateinit var previewBox: FrameLayout
    private lateinit var previewOpen: BarView
    private lateinit var previewClosed: BarView
    private lateinit var shapeControl: Segmented
    private var barColours: ColourPicker? = null
    private var dotColours: ColourPicker? = null
    private var opacitySeek: SeekBar? = null
    private lateinit var outlineSwitch: SysSwitch
    private lateinit var iconControl: Segmented
    private lateinit var appsStrip: LinearLayout
    private lateinit var appsCount: TextView
    private lateinit var openControl: Segmented
    private lateinit var longPressControl: Segmented
    private lateinit var systemCard: LinearLayout

    // Apps page
    private lateinit var appsHeader: View
    private lateinit var counter: TextView
    private lateinit var adapter: AppAdapter
    private lateinit var orderList: LinearLayout
    private lateinit var undoRow: LinearLayout
    private lateinit var undoText: TextView
    private var lastRemoved: Pair<Int, ComponentName>? = null
    private val hideUndo = Runnable { lastRemoved = null; undoRow.visibility = View.GONE }

    private val shizukuListener: () -> Unit = {
        runOnUiThread {
            if (::systemCard.isInitialized) renderSystem()
            // "Remove notifications" was waiting for Shizuku: carry on once it's connected.
            val st = Shiz.state(this)
            if (pendingRemoveNotes && (st == Shiz.State.CONNECTING || st == Shiz.State.CONNECTED)) {
                pendingRemoveNotes = false
                grantAndEnable()
            }
        }
    }
    private var pendingRemoveNotes = false

    private val io = Executors.newSingleThreadExecutor()

    // ---- Palette ----
    // Taken from the phone's own Settings app: true black behind #1B1B1C tiles, black gaps between
    // rows, and switches/sliders in the light and dark wallpaper accent (Material You).
    private val bg = Color.BLACK
    private val surface = Color.parseColor("#1B1B1C")
    private val raised = Color.parseColor("#2A2A2B")
    private val sunken = Color.BLACK
    private val hairline = Color.BLACK
    private val fg = Color.parseColor("#F3F0F1")
    private val red = Color.parseColor("#D71921")
    private val muted = Color.parseColor("#929091")
    private val faint = Color.parseColor("#5E5D5E")
    private val off = Color.parseColor("#3A393A")
    private val good = Color.parseColor("#7FD18B")
    private val accentLight by lazy { getColor(android.R.color.system_accent1_100) }
    private val accentDark by lazy { getColor(android.R.color.system_accent1_900) }
    private val sliderOn by lazy { getColor(android.R.color.system_accent1_200) }
    private val sliderOff by lazy { (sliderOn and 0x00FFFFFF) or (0x4D shl 24) }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        Shiz.init(this)
        Shiz.addListener(shizukuListener)
        Shiz.connectIfAllowed()
        selected.addAll(prefs.apps)
        setContentView(buildUi())
        loadApps()
        askNotificationsOnce()
    }

    override fun onResume() {
        super.onResume()
        val granted = Bar.canShow(this)
        permissionCard.visibility = if (granted) View.GONE else View.VISIBLE
        showSwitch.isChecked = prefs.barEnabled && granted
        if (granted && prefs.barEnabled) Bar.start(this)
        Shiz.connectIfAllowed()
        renderSystem()
        // The wallpaper (and so its colours) may have changed while we were away.
        barColours?.render()
        dotColours?.render()
        refreshPreview()
    }

    override fun onDestroy() {
        Shiz.removeListener(shizukuListener)
        io.shutdown()
        super.onDestroy()
    }

    @Deprecated("Used below Android 13; newer versions use the back callback.")
    override fun onBackPressed() {
        if (onAppsPage) showMain() else super.onBackPressed()
    }

    // ------------------------------------------------------------------ UI

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(bg) }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(dp(16f), bars.top + dp(8f), dp(16f), bars.bottom + dp(12f))
            insets
        }
        mainPage = buildMainPage()
        appsPage = buildAppsPage().apply { visibility = View.GONE }
        root.addView(mainPage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(appsPage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        updateCounter()
        return root
    }

    // ------------------------------------------------------------ main page

    private fun buildMainPage(): View {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(16f))
        }
        page.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(content)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(primaryButton("DONE") { done() }, lp(top = 8f, height = 48f))

        // Title and the master switch.
        val top = row().apply { setPadding(dp(4f), dp(8f), 0, dp(4f)) }
        top.addView(text("CAMEO", 26f, fg, Fonts.dot).apply { letterSpacing = 0.14f },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(text("Show bar", 14f, muted, Fonts.sans), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10f) })
        showSwitch = switch { on ->
            val granted = Bar.canShow(this)
            if (on == (prefs.barEnabled && granted)) return@switch
            prefs.barEnabled = on
            if (on) {
                if (granted) Bar.start(this) else openOverlaySettings()
            } else {
                Bar.stop(this)
            }
        }
        top.addView(showSwitch)
        content.addView(top)

        // Only without the overlay permission.
        permissionCard = card().apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(22f).toFloat()
                setColor(surface)
                setStroke(dp(1f), red)
            }
            addView(item(
                "Let Cameo draw over apps",
                "Needed to show the bar. Or turn on Cameo under Accessibility.",
                smallButton("Allow") { openOverlaySettings() },
            ))
        }
        content.addView(permissionCard, lp(top = 12f))

        content.addView(buildPreview(), lp(top = 14f, height = 216f))

        // ---- Bar ----
        content.addView(sectionTitle("BAR"))
        val barCard = card()
        shapeControl = Segmented(
            options = {
                listOf(
                    Prefs.SHAPE_CLASSIC to "Classic",
                    Prefs.SHAPE_MENISCUS to "Meniscus",
                    Prefs.SHAPE_CAPSULE to "Capsule",
                )
            },
            selected = { prefs.barShape },
            pick = { prefs.barShape = it; applyToBar() },
        )
        barCard.addView(block("Shape", null, shapeControl.view))

        barCard.addView(divider())
        val directionControl = Segmented(
            options = { listOf("column" to "Column", "row" to "Row") },
            selected = { if (prefs.openHorizontal) "row" else "column" },
            pick = { prefs.openHorizontal = it == "row"; applyToBar() },
        )
        barCard.addView(block("Opens as", null, directionControl.view))

        barCard.addView(divider())
        // Slider from MIN_LINE_BREAK to MAX_LINE_BREAK apps, with one more step at the end for never.
        val lineValue = valueText()
        val neverStep = Prefs.MAX_LINE_BREAK - Prefs.MIN_LINE_BREAK + 1
        fun lineAfter(p: Int) = if (p >= neverStep) Prefs.LINE_BREAK_NEVER else Prefs.MIN_LINE_BREAK + p
        fun lineLabel(after: Int) = if (after == Prefs.LINE_BREAK_NEVER) "Never" else "After $after apps"
        val lineStart = prefs.lineBreakAfter.let { if (it == Prefs.LINE_BREAK_NEVER) neverStep else it - Prefs.MIN_LINE_BREAK }
        val lineSeek = slider(neverStep, lineStart, "Second line") { p, fromUser ->
            val after = lineAfter(p)
            lineValue.text = lineLabel(after)
            if (fromUser) { prefs.lineBreakAfter = after; applyToBar() }
        }
        lineValue.text = lineLabel(prefs.lineBreakAfter)
        barCard.addView(block("Second line", lineValue, lineSeek, gap = 6f))

        barCard.addView(divider())
        val barValue = valueText()
        barColours = ColourPicker(
            presets = listOf(
                Prefs.BAR_BLACK to "Black",
                Prefs.BAR_GRAPHITE to "Graphite",
                Prefs.BAR_WHITE to "White",
                Prefs.BAR_RED to "Red",
                Prefs.BAR_WALLPAPER to "Wallpaper",
            ),
            preset = { prefs.barColorPreset },
            setPreset = { key ->
                prefs.barColorPreset = key
                // Graphite is Nothing's solid folder colour; start it fully opaque.
                if (key == Prefs.BAR_GRAPHITE) {
                    prefs.barOpacity = 1f
                    opacitySeek?.progress = 60
                }
            },
            tone = { prefs.wallpaperTone },
            setTone = { prefs.wallpaperTone = it },
            fallbackTone = BarStyle.TONE_PRIMARY,
            what = "bar",
            value = barValue,
        )
        barCard.addView(block("Colour", barValue, barColours!!.view))

        barCard.addView(divider())
        val opacityValue = valueText()
        val seek = slider(60, ((prefs.barOpacity - 0.4f) * 100).roundToInt(), "Bar opacity") { p, fromUser ->
            opacityValue.text = "${40 + p}%"
            if (fromUser) { prefs.barOpacity = (40 + p) / 100f; applyToBar() }
        }.also { opacitySeek = it }
        opacityValue.text = "${40 + seek.progress}%"
        barCard.addView(block("Opacity", opacityValue, seek, gap = 6f))

        barCard.addView(divider())
        outlineSwitch = switch { on -> prefs.barOutline = on; applyToBar() }.apply { isChecked = prefs.barOutline }
        barCard.addView(item("Outline", "A thin light edge around the bar", outlineSwitch))

        barCard.addView(divider())
        val dotValue = valueText()
        dotColours = ColourPicker(
            presets = listOf(
                Prefs.BAR_RED to "Red",
                Prefs.BAR_WHITE to "White",
                Prefs.BAR_BLACK to "Black",
                Prefs.BAR_GRAPHITE to "Graphite",
                Prefs.BAR_WALLPAPER to "Wallpaper",
            ),
            preset = { prefs.dotColorPreset },
            setPreset = { prefs.dotColorPreset = it },
            tone = { prefs.dotWallpaperTone },
            setTone = { prefs.dotWallpaperTone = it },
            fallbackTone = BarStyle.TONE_ACCENT,
            what = "dot",
            value = dotValue,
        )
        barCard.addView(block("Dot", dotValue, dotColours!!.view))
        content.addView(barCard, lp(top = 8f))

        // ---- Apps ----
        content.addView(sectionTitle("APPS"))
        val appsCard = card()
        val appsTop = row().apply {
            setPadding(0, dp(14f), 0, dp(14f))
            background = ripple()
            isClickable = true
            contentDescription = "Choose and order apps"
            setOnClickListener { showApps() }
        }
        val appsText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val appsTitle = row()
        appsTitle.addView(text("In your bar", 16f, fg, Fonts.sans))
        appsCount = text("", 13f, muted, Fonts.sans)
        appsTitle.addView(appsCount, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8f) })
        appsText.addView(appsTitle)
        appsStrip = row()
        appsText.addView(appsStrip, lp(top = 10f))
        appsTop.addView(appsText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        appsTop.addView(chevron())
        appsCard.addView(appsTop)
        appsCard.addView(divider())
        iconControl = Segmented(
            options = {
                val list = mutableListOf(Prefs.ICONS_THEMED to "Nothing themed", Prefs.ICONS_ORIGINAL to "Original")
                IconPacks.installed(this).forEach { list.add(Prefs.ICONS_PACK_PREFIX + it.packageName to it.label) }
                list
            },
            selected = { prefs.iconStyle },
            pick = {
                prefs.iconStyle = it
                adapter.notifyItemRangeChanged(1, shown.size)
                renderAppsStrip()
                renderOrder()
                applyToBar()
            },
        )
        appsCard.addView(block("Icons", null, iconControl.view))
        content.addView(appsCard, lp(top = 8f))

        // ---- Behaviour ----
        content.addView(sectionTitle("BEHAVIOUR"))
        val behaviourCard = card()
        openControl = Segmented(
            options = { listOf("popup" to "Pop-up window", "full" to "Full screen") },
            selected = { if (prefs.openAsPopUp) "popup" else "full" },
            pick = { prefs.openAsPopUp = it == "popup"; longPressControl.render() },
        )
        behaviourCard.addView(block("Tap an app to open it as", null, openControl.view))
        behaviourCard.addView(divider())
        longPressControl = Segmented(
            options = {
                listOf("close" to "Close it", "other" to if (prefs.openAsPopUp) "Open full screen" else "Open as pop-up")
            },
            selected = { if (prefs.longPressOpensOtherWay) "other" else "close" },
            pick = { prefs.longPressOpensOtherWay = it == "other" },
        )
        behaviourCard.addView(block("Long press an app to", null, longPressControl.view))
        content.addView(behaviourCard, lp(top = 8f))

        // ---- System ----
        content.addView(sectionTitle("SYSTEM"))
        systemCard = card()
        content.addView(systemCard, lp(top = 8f))
        renderSystem()

        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) { null }
        content.addView(text("Cameo ${version.orEmpty()}", 12f, faint, Fonts.sans).apply {
            gravity = Gravity.CENTER
        }, lp(top = 24f))

        refreshPreview()
        return page
    }

    // ---- Live preview: the real bar, closed on the left edge and open on the right ----

    /** The open bar is shown smaller than life so several icons fit; the closed pill at full size. */
    private val previewScale = 0.7f

    private fun buildPreview(): View {
        previewBox = FrameLayout(this).apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(22f).toFloat())
                }
            }
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = "Preview of the bar"
        }
        val boxH = dp(216f)
        val viewH = (boxH / previewScale).roundToInt()
        val inset = dp(14f) / previewScale

        previewOpen = BarView(android.view.ContextThemeWrapper(this, R.style.Theme_Cameo)).apply {
            onLeft = false
            progress = 1f
            expandedTop = inset
            collapsedTop = inset
            maxLength = viewH - 2 * inset
            pivotX = dp(110f).toFloat()
            pivotY = 0f
            scaleX = previewScale
            scaleY = previewScale
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        previewBox.addView(previewOpen, FrameLayout.LayoutParams(dp(110f), viewH, Gravity.END or Gravity.TOP))

        previewClosed = BarView(android.view.ContextThemeWrapper(this, R.style.Theme_Cameo)).apply {
            onLeft = true
            progress = 0f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        previewBox.addView(previewClosed, FrameLayout.LayoutParams(dp(40f), boxH, Gravity.START or Gravity.TOP))

        // Labels for the two states, in the empty middle.
        val labels = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        labels.addView(text("LIVE PREVIEW", 11f, Color.parseColor("#B3FFFFFF"), Fonts.dot).apply {
            letterSpacing = 0.14f
            gravity = Gravity.CENTER
        })
        labels.addView(text("Closed on the left, open on the right", 12f, Color.parseColor("#99FFFFFF"), Fonts.sans).apply {
            gravity = Gravity.CENTER
        }, lp(top = 4f))
        previewBox.addView(labels, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            leftMargin = dp(40f); rightMargin = dp(80f)
        })
        return previewBox
    }

    /** Redraw the preview with the current shape, colours and apps. */
    private fun refreshPreview() {
        if (!::previewBox.isInitialized) return
        previewBox.background = wallpaperBackdrop()
        val style = BarStyle.from(this, prefs)
        for (v in listOf(previewOpen, previewClosed)) {
            v.shape = prefs.barShape
            v.style = style
        }
        previewClosed.collapsedTop = (dp(216f) - previewClosed.collapsedH) / 2f
        // The open column stands at the right edge; the open row runs along the bottom from it.
        val viewH = (dp(216f) / previewScale).roundToInt()
        val inset = dp(14f) / previewScale
        val row = prefs.openHorizontal
        val n = selected.size
        previewOpen.horizontal = row
        previewOpen.lineBreakAfter = prefs.lineBreakAfter
        previewOpen.expandedTop = if (row) viewH - inset - previewOpen.rowThickness(n) else inset
        val openW = if (row) viewH else maxOf(dp(110f), (previewOpen.expandedW(n) + previewOpen.pad).roundToInt())
        (previewOpen.layoutParams as FrameLayout.LayoutParams).let { lp ->
            if (lp.width != openW) { lp.width = openW; previewOpen.layoutParams = lp }
        }
        previewOpen.pivotX = openW.toFloat()
        val apps = selected.toList()
        val iconStyle = prefs.iconStyle
        val size = dp(BarView.ICON)
        io.execute {
            val bmps = apps.map { Apps.roundIcon(this, it, size, iconStyle) }
            runOnUiThread { previewOpen.apps = bmps }
        }
    }

    /**
     * Stands in for the wallpaper (Android doesn't let apps read it): a gradient of the colours
     * the wallpaper reports, darkened a little so the bar reads against it as it does at home.
     */
    private fun wallpaperBackdrop(): GradientDrawable {
        val wc = try {
            WallpaperManager.getInstance(this).getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
        } catch (_: Exception) { null }
        val a = wc?.primaryColor?.toArgb() ?: Color.parseColor("#2A3A40")
        val b = wc?.secondaryColor?.toArgb() ?: a
        val c = wc?.tertiaryColor?.toArgb() ?: b
        fun shade(x: Int, f: Float) = Color.rgb(
            (Color.red(x) * f).roundToInt(), (Color.green(x) * f).roundToInt(), (Color.blue(x) * f).roundToInt())
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(shade(a, 0.85f), shade(b, 0.7f), shade(c, 0.55f)),
        ).apply { cornerRadius = dp(22f).toFloat() }
    }

    // ---- Apps summary on the main page ----

    private fun renderAppsStrip() {
        if (!::appsStrip.isInitialized) return
        appsCount.text = appCountLabel()
        appsStrip.removeAllViews()
        if (selected.isEmpty()) {
            appsStrip.addView(text("No apps yet. Tap to add some.", 13f, muted, Fonts.sans))
            return
        }
        val style = prefs.iconStyle
        val size = dp(24f)
        // As many icons as fit on one line; the rest are counted.
        val shownCount = if (selected.size > STRIP_ICONS) STRIP_ICONS - 1 else selected.size
        selected.take(shownCount).forEachIndexed { i, c ->
            val icon = ImageView(this)
            appsStrip.addView(icon, LinearLayout.LayoutParams(size, size).apply { if (i > 0) leftMargin = dp(5f) })
            io.execute {
                val bmp = Apps.roundIcon(this, c, size, style)
                runOnUiThread { icon.setImageBitmap(bmp) }
            }
        }
        if (shownCount < selected.size) {
            appsStrip.addView(text("+${selected.size - shownCount}", 13f, muted, Fonts.sans).apply {
                gravity = Gravity.CENTER_VERTICAL
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, size).apply { leftMargin = dp(8f) })
        }
    }

    private fun appCountLabel() = if (selected.size == 1) "1 app" else "${selected.size} apps"

    // ---- System: accessibility overlay and Shizuku ----

    private fun renderSystem() {
        if (!::systemCard.isInitialized) return
        systemCard.removeAllViews()

        val a11y = Bar.accessibilityEnabled(this)
        systemCard.addView(
            if (a11y) item("Accessibility overlay", "The bar shows without notifications.", status("On", good))
            else stackedItem(
                "Accessibility overlay",
                "Off. The bar uses an overlay instead, which shows a notification.",
                smallButton("Remove notifications") { removeNotifications() },
            )
        )

        systemCard.addView(divider())
        val state = Shiz.state(this)
        val (sub, right) = when (state) {
            Shiz.State.NOT_INSTALLED ->
                "Optional. Lets Cameo switch pop-ups without Nothing's bubbles." to status("Not installed", muted)
            Shiz.State.NOT_RUNNING ->
                "Not running. Start it in the Shizuku app." to smallButton("Open") {
                    packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")?.let { startActivity(it) }
                }
            Shiz.State.NEEDS_PERMISSION ->
                "Running. Allow Cameo to use it." to smallButton("Allow") { Shiz.requestPermission() }
            Shiz.State.CONNECTING -> "Connecting…" to status("Connecting", muted)
            Shiz.State.CONNECTED ->
                "Pop-ups switch cleanly and open without a wallpaper jump. ✕ closes an app, − opens it full screen." to
                    status("Connected", good)
        }
        systemCard.addView(item("Shizuku", sub, right))
    }

    // ------------------------------------------------------------ apps page

    private fun buildAppsPage(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            isClickable = true // don't let touches reach the main page underneath
        }
        appsHeader = buildAppsHeader()
        adapter = AppAdapter()
        page.addView(RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
            itemAnimator = null
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(primaryButton("DONE") { showMain() }, lp(top = 8f, height = 48f))
        return page
    }

    /** Everything above the app list; scrolls with the list. */
    private fun buildAppsHeader(): View {
        val h = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setPadding(0, 0, 0, dp(6f))
        }

        val top = row().apply { setPadding(0, dp(4f), dp(4f), dp(4f)) }
        top.addView(text("‹", 30f, fg, Fonts.sans).apply {
            gravity = Gravity.CENTER
            contentDescription = "Back"
            background = ripple(round = true)
            setOnClickListener { showMain() }
        }, LinearLayout.LayoutParams(dp(44f), dp(44f)))
        top.addView(text("APPS", 26f, fg, Fonts.dot).apply { letterSpacing = 0.14f },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(4f) })
        counter = text("", 15f, accentLight, Fonts.dot).apply { letterSpacing = 0.08f }
        top.addView(counter)
        h.addView(top)

        h.addView(sectionTitle("IN YOUR BAR"))
        h.addView(text("Drag ≡ or use the arrows to reorder. Tap an app to change its icon. Swipe left to remove. The top of the list is the top of the bar.",
            13f, muted, Fonts.sans).apply { setPadding(dp(4f), 0, dp(4f), 0) }, lp(top = 2f))
        orderList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        h.addView(orderList, lp(top = 4f))
        undoRow = row().apply {
            setPadding(dp(16f), 0, dp(6f), 0)
            background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor(raised) }
            visibility = View.GONE
        }
        undoText = text("", 14f, fg, Fonts.sans).apply { isSingleLine = true }
        undoRow.addView(undoText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        undoRow.addView(text("UNDO", 14f, fg, Fonts.dot).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.12f
            setPadding(dp(14f), 0, dp(14f), 0)
            setOnClickListener { undoRemove() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        h.addView(undoRow, lp(top = 8f, height = 46f))

        h.addView(sectionTitle("ADD APPS"))
        val search = EditText(this).apply {
            hint = "Search apps"
            setHintTextColor(faint)
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Fonts.sans
            isSingleLine = true
            setPadding(dp(18f), 0, dp(18f), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(16f).toFloat()
                setColor(surface)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = filter(s?.toString().orEmpty())
            })
        }
        h.addView(search, lp(top = 8f, height = 48f))
        return h
    }

    private fun showApps() {
        if (onAppsPage) return
        onAppsPage = true
        renderOrder()
        appsPage.visibility = View.VISIBLE
        appsPage.alpha = 0f
        appsPage.translationX = dp(40f).toFloat()
        appsPage.animate().alpha(1f).translationX(0f).setDuration(200)
            .setInterpolator(DecelerateInterpolator(2f)).withEndAction { mainPage.visibility = View.INVISIBLE }.start()
        registerBack()
    }

    private fun showMain() {
        if (!onAppsPage) return
        onAppsPage = false
        currentFocus?.let {
            it.clearFocus()
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(it.windowToken, 0)
        }
        mainPage.visibility = View.VISIBLE
        appsPage.animate().alpha(0f).translationX(dp(40f).toFloat()).setDuration(160)
            .withEndAction { appsPage.visibility = View.GONE }.start()
        unregisterBack()
        renderAppsStrip()
        refreshPreview()
    }

    private fun registerBack() {
        if (Build.VERSION.SDK_INT < 33 || backCallback != null) return
        val cb = android.window.OnBackInvokedCallback { showMain() }
        onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
        backCallback = cb
    }

    private fun unregisterBack() {
        if (Build.VERSION.SDK_INT < 33) return
        (backCallback as? android.window.OnBackInvokedCallback)?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        backCallback = null
    }

    // ------------------------------------------------------------ building blocks

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun text(s: String, sp: Float, color: Int, tf: Typeface) = TextView(this).apply {
        text = s
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = tf
    }

    private fun lp(top: Float = 0f, height: Float? = null) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        height?.let { dp(it) } ?: ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(top) }

    /** Small dot-matrix label above a card. */
    private fun sectionTitle(title: String) = text(title, 12f, muted, Fonts.dot).apply {
        letterSpacing = 0.16f
        setPadding(dp(6f), dp(26f), 0, dp(2f))
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16f), dp(2f), dp(16f), dp(2f))
        clipToPadding = false
        background = GradientDrawable().apply { cornerRadius = dp(22f).toFloat(); setColor(surface) }
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(hairline)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)).apply {
            leftMargin = -dp(16f); rightMargin = -dp(16f)
        }
    }

    private fun valueText() = text("", 14f, muted, Fonts.sans)

    /** Like [item], but with a wide button under the explanation instead of beside it. */
    private fun stackedItem(title: String, sub: String, button: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(14f), 0, dp(16f))
        addView(text(title, 16f, fg, Fonts.sans))
        addView(text(sub, 13f, muted, Fonts.sans), lp(top = 3f))
        addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12f)
        })
    }

    /** A row: title (and a line of explanation) on the left, a control or status on the right. */
    private fun item(title: String, sub: String?, right: View?) = row().apply {
        setPadding(0, dp(14f), 0, dp(14f))
        val texts = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(text(title, 16f, fg, Fonts.sans))
        if (sub != null) texts.addView(text(sub, 13f, muted, Fonts.sans), lp(top = 3f))
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(12f) })
        if (right != null) addView(right)
    }

    /**
     * A slider from 0 to [max]: a solid 2dp track and an 18dp thumb, like the system Settings
     * sliders (the stock SeekBar fades its unfilled track). [change] gets the value and whether
     * the user moved it.
     */
    private fun slider(max: Int, value: Int, description: String, change: (Int, Boolean) -> Unit) = SeekBar(this).apply {
        this.max = max
        progress = value
        fun line(c: Int) = GradientDrawable().apply { setColor(c); cornerRadius = dp(1f).toFloat(); setSize(0, dp(2f)) }
        progressDrawable = android.graphics.drawable.LayerDrawable(arrayOf(
            line(sliderOff),
            android.graphics.drawable.ClipDrawable(line(sliderOn), Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL),
        )).apply {
            setId(0, android.R.id.background); setId(1, android.R.id.progress)
            setLayerGravity(0, Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL)
            setLayerGravity(1, Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL)
        }
        thumb = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(sliderOn); setSize(dp(18f), dp(18f)) }
        splitTrack = false
        setPadding(dp(10f), 0, dp(10f), 0)
        contentDescription = description
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) = change(p, fromUser)
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }

    /** A titled block: title and current value on one line, the control full width under it. */
    private fun block(title: String, value: TextView?, control: View, gap: Float = 12f) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(14f), 0, dp(16f))
        val head = row()
        head.addView(text(title, 16f, fg, Fonts.sans), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (value != null) head.addView(value)
        addView(head)
        addView(control, lp(top = gap))
    }

    private fun switch(onChange: (Boolean) -> Unit) = SysSwitch(this, onChange)

    private fun status(label: String, color: Int) = row().apply {
        addView(View(this@MainActivity).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        }, LinearLayout.LayoutParams(dp(7f), dp(7f)).apply { rightMargin = dp(7f) })
        addView(text(label, 14f, color, Fonts.sans))
    }

    private fun smallButton(label: String, onClick: () -> Unit) = text(label, 14f, fg, Fonts.sans).apply {
        gravity = Gravity.CENTER
        setPadding(dp(14f), 0, dp(14f), 0)
        minHeight = dp(36f)
        isSingleLine = true
        background = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#33FFFFFF")),
            GradientDrawable().apply { cornerRadius = dp(18f).toFloat(); setColor(raised) },
            null,
        )
        setOnClickListener { onClick() }
    }

    private fun primaryButton(label: String, onClick: () -> Unit) = text(label, 16f, accentDark, Fonts.dot).apply {
        gravity = Gravity.CENTER
        letterSpacing = 0.14f
        background = RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#33000000")),
            GradientDrawable().apply { cornerRadius = dp(24f).toFloat(); setColor(accentLight) },
            null,
        )
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun chevron() = text("›", 24f, faint, Fonts.sans).apply { setPadding(dp(8f), 0, 0, dp(2f)) }

    private fun ripple(round: Boolean = false) = RippleDrawable(
        ColorStateList.valueOf(Color.parseColor("#1FFFFFFF")),
        null,
        GradientDrawable().apply {
            if (round) shape = GradientDrawable.OVAL else cornerRadius = dp(14f).toFloat()
            setColor(Color.WHITE)
        },
    )

    /**
     * A segmented control: a sunken track with one lit segment. Scrolls sideways when the options
     * don't fit (e.g. with several icon packs installed).
     */
    private inner class Segmented(
        private val options: () -> List<Pair<String, String>>,
        private val selected: () -> String,
        private val pick: (String) -> Unit,
        /** Up to this many options share the width equally; more scroll sideways. */
        private val fitUpTo: Int = 3,
    ) {
        private val track = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3f), dp(3f), dp(3f), dp(3f))
            background = GradientDrawable().apply { cornerRadius = dp(15f).toFloat(); setColor(sunken) }
        }
        private val scroller = HorizontalScrollView(this@MainActivity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFillViewport = true
            addView(track, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val view: View get() = scroller

        init { render() }

        fun render() {
            track.removeAllViews()
            val opts = options()
            val fit = opts.size <= fitUpTo
            opts.forEach { (key, label) ->
                val on = key == selected()
                track.addView(text(label, 14f, if (on) accentDark else fg, Fonts.sans).apply {
                    gravity = Gravity.CENTER
                    isSingleLine = true
                    setPadding(dp(14f), 0, dp(14f), 0)
                    isSelected = on
                    contentDescription = label + if (on) ", selected" else ""
                    background = if (on) GradientDrawable().apply { cornerRadius = dp(12f).toFloat(); setColor(accentLight) }
                    else RippleDrawable(ColorStateList.valueOf(Color.parseColor("#1FFFFFFF")), null,
                        GradientDrawable().apply { cornerRadius = dp(12f).toFloat(); setColor(Color.WHITE) })
                    setOnClickListener {
                        if (key != selected()) { pick(key); render() }
                    }
                }, if (fit) LinearLayout.LayoutParams(0, dp(38f), 1f)
                else LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38f)))
            }
        }
    }

    /**
     * Colour presets and, while Wallpaper is chosen, every colour the wallpaper offers. The chosen
     * colour's name shows in [value]. Used for the bar colour and the dot colour.
     */
    private inner class ColourPicker(
        private val presets: List<Pair<String, String>>,
        private val preset: () -> String,
        private val setPreset: (String) -> Unit,
        private val tone: () -> String,
        private val setTone: (String) -> Unit,
        /** Used when the chosen wallpaper colour isn't on this wallpaper. */
        private val fallbackTone: String,
        /** "bar" or "dot", for accessibility labels. */
        private val what: String,
        private val value: TextView,
    ) {
        private val swatchRow = row()
        private val toneRow = row()
        private val toneBox = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(10f), dp(12f), dp(12f))
            background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor(sunken) }
            addView(text("From your wallpaper", 13f, muted, Fonts.sans))
            addView(HorizontalScrollView(this@MainActivity).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(toneRow)
            }, lp(top = 10f))
        }
        val view = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(swatchRow)
            addView(toneBox, lp(top = 12f))
        }

        init { render() }

        fun render() {
            val current = preset()
            swatchRow.removeAllViews()
            presets.forEach { (key, name) ->
                val on = key == current
                val color = BarStyle.baseColor(this@MainActivity, key, tone())
                swatchRow.addView(FrameLayout(this@MainActivity).apply {
                    contentDescription = "$name $what colour" + if (on) ", selected" else ""
                    background = ripple(round = true)
                    setOnClickListener {
                        setPreset(key)
                        render()
                        applyToBar()
                    }
                    addView(Swatch(this@MainActivity, color, on), FrameLayout.LayoutParams(dp(44f), dp(44f), Gravity.CENTER))
                }, LinearLayout.LayoutParams(0, dp(48f), 1f))
            }

            val onWallpaper = current == Prefs.BAR_WALLPAPER
            val tones = if (onWallpaper) BarStyle.wallpaperTones(this@MainActivity, keep = tone()) else emptyList()
            val chosen = tones.firstOrNull { it.key == tone() }
            value.text = if (onWallpaper) "Wallpaper · ${(chosen ?: tones.firstOrNull { it.key == fallbackTone })?.label ?: "Main"}"
            else presets.firstOrNull { it.first == current }?.second.orEmpty()

            toneRow.removeAllViews()
            toneBox.visibility = if (onWallpaper) View.VISIBLE else View.GONE
            if (!onWallpaper) return
            val chosenKey = chosen?.key ?: fallbackTone
            tones.forEach { t ->
                val on = t.key == chosenKey
                toneRow.addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    contentDescription = "${t.label} wallpaper $what colour" + if (on) ", selected" else ""
                    setOnClickListener {
                        setTone(t.key)
                        render()
                        applyToBar()
                    }
                    addView(Swatch(this@MainActivity, t.color, on), LinearLayout.LayoutParams(dp(38f), dp(38f)))
                    addView(text(t.label, 12f, if (on) fg else muted, Fonts.sans), LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4f) })
                }, LinearLayout.LayoutParams(dp(60f), ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
    }

    // ------------------------------------------------------------ bar order

    private val orderRowH get() = dp(58f)

    /** The chosen apps in bar order, with a drag handle and up/down buttons. */
    private fun renderOrder() {
        if (!::orderList.isInitialized) return
        orderList.removeAllViews()
        if (selected.isEmpty()) {
            orderList.addView(text("No apps yet. Pick some below.", 14f, muted, Fonts.sans).apply {
                setPadding(dp(4f), dp(8f), 0, 0)
            })
            return
        }
        selected.forEachIndexed { i, c ->
            val entry = all.firstOrNull { it.component == c }
            val rowV = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4f), 0, dp(4f), 0)
                background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor(surface) }
            }
            val handle = text("≡", 22f, muted, Fonts.sans).apply {
                gravity = Gravity.CENTER
                contentDescription = "Drag to reorder"
            }
            rowV.addView(handle, LinearLayout.LayoutParams(dp(40f), ViewGroup.LayoutParams.MATCH_PARENT))
            val icon = ImageView(this)
            rowV.addView(icon, LinearLayout.LayoutParams(dp(32f), dp(32f)))
            val style = prefs.iconStyle
            io.execute {
                val bmp = Apps.roundIcon(this, c, dp(32f), style)
                runOnUiThread { icon.setImageBitmap(bmp) }
            }
            rowV.addView(text(entry?.label ?: c.packageName, 16f, fg, Fonts.sans).apply { isSingleLine = true },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(12f) })
            rowV.addView(arrow("▲", "Move up", i > 0) { moveApp(i, i - 1) },
                LinearLayout.LayoutParams(dp(40f), ViewGroup.LayoutParams.MATCH_PARENT))
            rowV.addView(arrow("▼", "Move down", i < selected.size - 1) { moveApp(i, i + 1) },
                LinearLayout.LayoutParams(dp(40f), ViewGroup.LayoutParams.MATCH_PARENT))
            // Behind the row: the red "remove" strip that a left swipe uncovers.
            val cell = FrameLayout(this)
            cell.addView(text("REMOVE", 13f, Color.WHITE, Fonts.dot).apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
                letterSpacing = 0.12f
                setPadding(0, 0, dp(20f), 0)
                background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor(red) }
                alpha = 0f
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            cell.addView(rowV, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            rowV.contentDescription = "${entry?.label ?: c.packageName}. Tap to change its icon. Swipe left to remove."
            rowV.setOnClickListener { showIconPicker(c, entry?.label ?: c.packageName) }
            orderList.addView(cell, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, orderRowH - dp(6f)).apply { topMargin = dp(6f) })
            attachDrag(handle, cell, i)
            attachSwipe(rowV, cell.getChildAt(0), i)
        }
    }

    private fun arrow(glyph: String, desc: String, enabled: Boolean, onClick: () -> Unit) =
        text(glyph, 14f, if (enabled) muted else off, Fonts.sans).apply {
            gravity = Gravity.CENTER
            contentDescription = desc
            isEnabled = enabled
            if (enabled) {
                background = ripple(round = true)
                setOnClickListener { onClick() }
            }
        }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachDrag(handle: View, rowV: View, index: Int) {
        var startY = 0f
        var target = index
        handle.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    v.parent.requestDisallowInterceptTouchEvent(true)
                    startY = e.rawY
                    target = index
                    rowV.elevation = dp(6f).toFloat()
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - startY
                    rowV.translationY = dy
                    target = (index + Math.round(dy / orderRowH)).coerceIn(0, selected.size - 1)
                    // Slide the other rows out of the way.
                    for (k in 0 until orderList.childCount) {
                        if (k == index) continue
                        val other = orderList.getChildAt(k)
                        val shift = when {
                            index < target && k in (index + 1)..target -> -orderRowH.toFloat()
                            index > target && k in target until index -> orderRowH.toFloat()
                            else -> 0f
                        }
                        if (other.translationY != shift) other.animate().translationY(shift).setDuration(120).start()
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    v.parent.requestDisallowInterceptTouchEvent(false)
                    val to = target
                    // Rebuilding the list from inside this touch event removed the very view the
                    // event was being delivered to, which crashed the app. Do it right after instead.
                    orderList.post {
                        for (k in 0 until orderList.childCount) {
                            orderList.getChildAt(k).animate().cancel()
                            orderList.getChildAt(k).translationY = 0f
                        }
                        moveApp(index, to)
                    }
                }
            }
            true
        }
    }

    /** Swipe a bar-order row left: past 40% of its width (or flung) it's removed, otherwise it springs back. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun attachSwipe(rowV: View, behind: View, index: Int) {
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var swiping = false
        var tracker: android.view.VelocityTracker? = null
        fun settle(remove: Boolean) {
            if (remove) {
                rowV.animate().translationX(-rowV.width.toFloat()).setDuration(160)
                    .withEndAction { orderList.post { removeApp(index) } }.start()
            } else {
                rowV.animate().translationX(0f).setDuration(160).start()
                behind.animate().alpha(0f).setDuration(160).start()
            }
        }
        rowV.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; swiping = false
                    tracker?.recycle()
                    tracker = android.view.VelocityTracker.obtain().also { it.addMovement(e) }
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(e)
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!swiping && dx < -slop && Math.abs(dx) > Math.abs(dy)) {
                        swiping = true
                        v.parent.requestDisallowInterceptTouchEvent(true)
                    }
                    if (swiping) {
                        val tx = (dx + slop).coerceAtMost(0f)
                        v.translationX = tx
                        behind.alpha = (-tx / (v.width * 0.4f)).coerceIn(0f, 1f)
                    }
                }
                android.view.MotionEvent.ACTION_UP -> {
                    if (swiping) {
                        tracker?.addMovement(e)
                        tracker?.computeCurrentVelocity(1000)
                        val vx = tracker?.xVelocity ?: 0f
                        settle(v.translationX < -v.width * 0.4f || vx < -dp(1200f))
                    } else if (Math.abs(e.rawX - downX) < slop && Math.abs(e.rawY - downY) < slop) {
                        v.performClick()
                    }
                    tracker?.recycle(); tracker = null
                    v.parent.requestDisallowInterceptTouchEvent(false)
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    if (swiping) settle(false)
                    tracker?.recycle(); tracker = null
                }
            }
            true
        }
    }

    private fun removeApp(index: Int) {
        if (index !in selected.indices) return
        val c = selected.removeAt(index)
        lastRemoved = index to c
        applyApps()
        val label = all.firstOrNull { it.component == c }?.label ?: c.packageName
        undoText.text = "$label removed"
        undoRow.visibility = View.VISIBLE
        undoRow.removeCallbacks(hideUndo)
        undoRow.postDelayed(hideUndo, 6000)
    }

    private fun undoRemove() {
        val (index, c) = lastRemoved ?: return
        undoRow.removeCallbacks(hideUndo)
        hideUndo.run()
        if (c !in selected) selected.add(index.coerceAtMost(selected.size), c)
        applyApps()
    }

    /** Save the chosen apps, refresh the bar, the order list, the counter and the checkmarks. */
    private fun applyApps() {
        prefs.apps = selected.toList()
        if (prefs.barEnabled) Bar.start(this)
        updateCounter()
        renderOrder()
        renderAppsStrip()
        adapter.notifyItemRangeChanged(1, shown.size)
    }

    private fun moveApp(from: Int, to: Int) {
        if (from in selected.indices && to in selected.indices && from != to) {
            val c = selected.removeAt(from)
            selected.add(to, c)
            // Apply straight away so the bar on screen shows the new order.
            prefs.apps = selected.toList()
            if (prefs.barEnabled) Bar.start(this)
        }
        renderOrder()
        renderAppsStrip()
    }

    // ------------------------------------------------------------ per-app icons

    /** The app waiting for a picture from the photo picker. */
    private var pendingIconApp: ComponentName? = null
    private var iconSheet: android.app.Dialog? = null

    /** A sheet at the bottom of the screen holding [content]; [tall] makes it fill most of the screen. */
    private fun sheet(content: View, tall: Boolean = false): android.app.Dialog {
        val d = android.app.Dialog(this)
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val frame = FrameLayout(this).apply {
            setPadding(dp(16f), dp(16f), dp(16f), dp(24f))
            background = GradientDrawable().apply {
                val r = dp(28f).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(surface)
            }
            addView(content)
        }
        d.setContentView(frame)
        d.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            val h = if (tall) (resources.displayMetrics.heightPixels * 0.85f).roundToInt() else ViewGroup.LayoutParams.WRAP_CONTENT
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, h)
        }
        return d
    }

    /** One choice in the icon picker: the icon in that style over a short name, ringed when chosen. */
    private fun iconTile(c: ComponentName, style: String, label: String, on: Boolean, onPick: () -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(8f), 0, dp(8f))
            background = ripple()
            contentDescription = label + if (on) ", selected" else ""
            setOnClickListener { onPick() }
            val ring = FrameLayout(this@MainActivity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    if (on) setStroke(dp(2f), accentLight)
                }
                setPadding(dp(5f), dp(5f), dp(5f), dp(5f))
            }
            val icon = ImageView(this@MainActivity)
            ring.addView(icon, FrameLayout.LayoutParams(dp(48f), dp(48f)))
            addView(ring, LinearLayout.LayoutParams(dp(58f), dp(58f)))
            addView(text(label, 12f, if (on) fg else muted, Fonts.sans).apply {
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4f)
            })
            val size = dp(48f)
            io.execute {
                val bmp = Apps.iconInStyle(this@MainActivity, c, size, style)
                runOnUiThread { icon.setImageBitmap(bmp) }
            }
        }

    /** Lays [tiles] out [perRow] to a line. */
    private fun tileGrid(tiles: List<View>, perRow: Int = 4) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        tiles.chunked(perRow).forEach { line ->
            val r = row().apply { gravity = Gravity.TOP }
            line.forEach { r.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
            repeat(perRow - line.size) { r.addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f)) }
            addView(r)
        }
    }

    /** Re-renders the open icon picker after a change; null while it's closed. */
    private var iconPickerRender: (() -> Unit)? = null

    /**
     * Choose one app's icon (follow the bar's Icons setting, Nothing themed, the app's own, a pack,
     * any pack icon or a picture) and how it's drawn: glyph, background, plate colour and size.
     */
    private fun showIconPicker(c: ComponentName, label: String) {
        val packs = IconPacks.installed(this)
        // "Nothing themed" chosen before styles existed becomes the same thing in the new form.
        if (prefs.iconFor(c) == Prefs.ICONS_THEMED) {
            prefs.setIconFor(c, Prefs.ICONS_ORIGINAL)
            prefs.setLookFor(c, IconLook.THEMED)
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(body)
        }
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(primaryButton("DONE") { iconSheet?.dismiss() }, lp(top = 12f, height = 48f))

        fun render() {
            body.removeAllViews()
            val source = prefs.iconFor(c)
            val look = if (source == null) null else prefs.lookFor(c) ?: IconLook.DEFAULT

            body.addView(text("APP ICON", 18f, fg, Fonts.dot).apply {
                letterSpacing = 0.12f
                setPadding(dp(4f), 0, dp(4f), 0)
            })

            // Preview: the icon as the bar will draw it, over the wallpaper's colours.
            val preview = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = wallpaperBackdrop()
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val big = ImageView(this)
            preview.addView(big, LinearLayout.LayoutParams(dp(64f), dp(64f)))
            preview.addView(text(label, 15f, Color.WHITE, Fonts.sans).apply {
                gravity = Gravity.CENTER
                isSingleLine = true
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10f)
            })
            body.addView(preview, lp(top = 12f, height = 150f))
            val px = dp(64f)
            io.execute {
                val bmp = Apps.roundIcon(this, c, px)
                runOnUiThread { big.setImageBitmap(bmp) }
            }

            // ---- Which icon ----
            body.addView(sectionTitle("ICON").apply { setPadding(dp(4f), dp(20f), 0, dp(2f)) })
            val globalName = when {
                prefs.iconStyle == Prefs.ICONS_THEMED -> "Nothing themed"
                prefs.iconStyle == Prefs.ICONS_ORIGINAL -> "Original"
                else -> packs.firstOrNull { Prefs.ICONS_PACK_PREFIX + it.packageName == prefs.iconStyle }?.label ?: "Icon pack"
            }
            val themed = source == Prefs.ICONS_ORIGINAL && look == IconLook.THEMED
            val tiles = mutableListOf<View>()
            tiles.add(iconTile(c, prefs.iconStyle, "Same as bar\n($globalName)", source == null) { setAppIcon(c, null, null) })
            tiles.add(iconTile(c, Prefs.ICONS_THEMED, "Nothing themed", themed) {
                setAppIcon(c, Prefs.ICONS_ORIGINAL, IconLook.THEMED)
            })
            tiles.add(iconTile(c, Prefs.ICONS_ORIGINAL, "App's own", source == Prefs.ICONS_ORIGINAL && !themed) {
                setAppIcon(c, Prefs.ICONS_ORIGINAL, if (look == null || look == IconLook.THEMED) IconLook.DEFAULT else look)
            })
            packs.forEach { p ->
                val style = Prefs.ICONS_PACK_PREFIX + p.packageName
                tiles.add(iconTile(c, style, p.label, source == style) { setAppIcon(c, style, look ?: IconLook.DEFAULT) })
            }
            // A pack icon or picture chosen earlier stays on offer.
            if (source != null && (source.startsWith(Prefs.ICONS_PACK_ICON_PREFIX) || source.startsWith(Prefs.ICONS_IMAGE_PREFIX))) {
                val what = if (source.startsWith(Prefs.ICONS_IMAGE_PREFIX)) "Your picture" else "Chosen icon"
                tiles.add(iconTile(c, source, what, true) {})
            }
            body.addView(tileGrid(tiles), lp(top = 8f))
            val actions = row().apply { setPadding(dp(4f), 0, 0, 0) }
            packs.forEach { p ->
                actions.addView(smallButton("Browse ${p.label}") { showPackBrowser(c, p) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8f) })
            }
            actions.addView(smallButton("Use a picture") { pickPicture(c) })
            body.addView(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(actions)
            }, lp(top = 8f))

            // ---- How it's drawn (only for an icon of its own) ----
            if (source == null || look == null) return
            fun set(l: IconLook) = setAppIcon(c, source, l)
            body.addView(sectionTitle("STYLE").apply { setPadding(dp(4f), dp(20f), 0, dp(2f)) })

            val glyphCard = card()
            glyphCard.addView(described("Glyph", Segmented(
                options = { listOf(IconLook.GLYPH_WHITE to "White", IconLook.GLYPH_BLACK to "Black", IconLook.GLYPH_ORIGINAL to "Original") },
                selected = { look.glyph },
                pick = { set(look.copy(glyph = it)) },
            ).view, when (look.glyph) {
                IconLook.GLYPH_WHITE -> "Plain white glyph"
                IconLook.GLYPH_BLACK -> "Plain black glyph"
                else -> "The icon in its own colours"
            }))
            body.addView(glyphCard, lp(top = 8f))

            val bgCard = card()
            bgCard.addView(described("Background", Segmented(
                options = {
                    listOf(IconLook.BG_NONE to "None", IconLook.BG_GLASS to "Glass", IconLook.BG_SOLID to "Solid", IconLook.BG_BLUR to "Blur")
                },
                selected = { look.background },
                pick = { set(look.copy(background = it)) },
                fitUpTo = 4,
            ).view, when (look.background) {
                IconLook.BG_GLASS -> "A see-through plate"
                IconLook.BG_SOLID -> "A plain plate, like your stock icons"
                IconLook.BG_BLUR -> "A soft blur of the icon's own colours"
                else -> "Just the icon"
            }))
            if (look.usesPlate) {
                bgCard.addView(divider())
                val swatches = row()
                IconLook.PLATES.forEach { (key, name) ->
                    val on = key == look.plate
                    swatches.addView(FrameLayout(this).apply {
                        contentDescription = "$name plate" + if (on) ", selected" else ""
                        background = ripple(round = true)
                        setOnClickListener { set(look.copy(plate = key)) }
                        addView(Swatch(this@MainActivity, IconLook.plateColour(this@MainActivity, key), on),
                            FrameLayout.LayoutParams(dp(44f), dp(44f), Gravity.CENTER))
                    }, LinearLayout.LayoutParams(dp(56f), dp(48f)))
                }
                bgCard.addView(described("Plate colour", swatches,
                    IconLook.PLATES.firstOrNull { it.first == look.plate }?.second.orEmpty()))
            }
            body.addView(bgCard, lp(top = 8f))

            val sizeCard = card()
            sizeCard.addView(block("Size", null, Segmented(
                options = { listOf(IconLook.SIZE_SMALL to "Small", IconLook.SIZE_MEDIUM to "Medium", IconLook.SIZE_LARGE to "Large") },
                selected = { look.size },
                pick = { set(look.copy(size = it)) },
            ).view))
            body.addView(sizeCard, lp(top = 8f))
        }

        iconSheet?.dismiss()
        iconPickerRender = {
            // Keep the scroll position while the sheet is rebuilt.
            val y = scroll.scrollY
            render()
            scroll.post { scroll.scrollTo(0, y) }
        }
        render()
        iconSheet = sheet(page, tall = true).also {
            it.setOnDismissListener { iconPickerRender = null; iconSheet = null }
            it.show()
        }
    }

    /** Like [block], with a line of explanation under the control. */
    private fun described(title: String, control: View, sub: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(14f), 0, dp(16f))
        addView(text(title, 16f, fg, Fonts.sans))
        addView(control, lp(top = 12f))
        addView(text(sub, 13f, muted, Fonts.sans), lp(top = 10f))
    }

    /** Every icon in [pack], searchable by name; tapping one gives it to [c]. */
    private fun showPackBrowser(c: ComponentName, pack: IconPacks.Pack) {
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(text(pack.label.uppercase(), 18f, fg, Fonts.dot).apply {
            letterSpacing = 0.12f
            isSingleLine = true
            setPadding(dp(4f), 0, dp(4f), 0)
        })
        val count = text("Loading icons…", 13f, muted, Fonts.sans).apply { setPadding(dp(4f), 0, dp(4f), 0) }
        body.addView(count, lp(top = 4f))
        val search = EditText(this).apply {
            hint = "Search icons"
            setHintTextColor(faint)
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Fonts.sans
            isSingleLine = true
            setPadding(dp(18f), 0, dp(18f), 0)
            background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor(sunken) }
        }
        body.addView(search, lp(top = 12f, height = 48f))

        var names = emptyList<String>()
        var shownNames = emptyList<String>()
        val size = dp(48f)
        val dialogRef = arrayOfNulls<android.app.Dialog>(1)
        val grid = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = shownNames.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val v = ImageView(this@MainActivity).apply {
                    setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
                    background = ripple(round = true)
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64f))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                return object : RecyclerView.ViewHolder(v) {}
            }
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val v = holder.itemView as ImageView
                val name = shownNames[position]
                val style = Prefs.ICONS_PACK_ICON_PREFIX + pack.packageName + ":" + name
                v.tag = style
                v.setImageDrawable(null)
                v.contentDescription = name.replace('_', ' ')
                v.setOnClickListener {
                    setAppIcon(c, style, prefs.lookFor(c) ?: IconLook.DEFAULT)
                    dialogRef[0]?.dismiss()
                }
                io.execute {
                    val bmp = Apps.iconInStyle(this@MainActivity, c, size, style)
                    runOnUiThread { if (v.tag == style) v.setImageBitmap(bmp) }
                }
            }
        }
        body.addView(RecyclerView(this).apply {
            layoutManager = androidx.recyclerview.widget.GridLayoutManager(this@MainActivity, 5)
            adapter = grid
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8f) })

        @android.annotation.SuppressLint("NotifyDataSetChanged")
        fun show(q: String) {
            val query = q.trim().replace(' ', '_')
            shownNames = if (query.isEmpty()) names else names.filter { it.contains(query, ignoreCase = true) }
            count.text = if (shownNames.size == 1) "1 icon" else "${shownNames.size} icons"
            grid.notifyDataSetChanged()
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = show(s?.toString().orEmpty())
        })
        io.execute {
            val list = IconPacks.allIcons(this, pack.packageName)
            runOnUiThread { names = list; show(search.text.toString()) }
        }
        dialogRef[0] = sheet(body, tall = true).also {
            it.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            it.show()
        }
    }

    private fun pickPicture(c: ComponentName) {
        pendingIconApp = c
        val intent = if (Build.VERSION.SDK_INT >= 33) Intent(android.provider.MediaStore.ACTION_PICK_IMAGES)
        else Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
        try {
            startActivityForResult(intent, REQ_ICON_PICTURE)
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, "No app to pick a picture with", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Activity result API; fine for this plain Activity.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_ICON_PICTURE) return
        val c = pendingIconApp ?: return
        pendingIconApp = null
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        io.execute {
            val name = try { savePicture(c, uri) } catch (e: Exception) {
                android.util.Log.w("Cameo", "could not use picture for $c", e); null
            }
            runOnUiThread {
                if (name == null) {
                    android.widget.Toast.makeText(this, "Couldn't use that picture", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    setAppIcon(c, Prefs.ICONS_IMAGE_PREFIX + name, prefs.lookFor(c) ?: IconLook.DEFAULT)
                }
            }
        }
    }

    /** Crops the picture to a centred square, saves it at icon size and returns its file name. */
    private fun savePicture(c: ComponentName, uri: Uri): String {
        val src = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(contentResolver, uri)) { dec, info, _ ->
            dec.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > 1024) dec.setTargetSampleSize(longest / 1024)
        }
        val side = minOf(src.width, src.height)
        val out = android.graphics.Bitmap.createBitmap(ICON_PICTURE_PX, ICON_PICTURE_PX, android.graphics.Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(
            src,
            android.graphics.Rect((src.width - side) / 2, (src.height - side) / 2, (src.width + side) / 2, (src.height + side) / 2),
            android.graphics.Rect(0, 0, ICON_PICTURE_PX, ICON_PICTURE_PX),
            Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG),
        )
        val name = c.packageName.replace(Regex("[^A-Za-z0-9._]"), "_") + "_" + System.currentTimeMillis() + ".png"
        java.io.File(Apps.customIconDir(this), name).outputStream().use { out.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        return name
    }

    /**
     * Give [c] its own icon drawn in [look] (null style: follow the bar's Icons setting) and show it
     * everywhere, the open icon picker included.
     */
    private fun setAppIcon(c: ComponentName, style: String?, look: IconLook?) {
        val old = prefs.iconFor(c)
        if (old != style && old != null && old.startsWith(Prefs.ICONS_IMAGE_PREFIX)) {
            java.io.File(Apps.customIconDir(this), old.removePrefix(Prefs.ICONS_IMAGE_PREFIX)).delete()
        }
        prefs.setIconFor(c, style)
        prefs.setLookFor(c, if (style == null) null else look)
        iconPickerRender?.invoke()
        renderOrder()
        renderAppsStrip()
        adapter.notifyItemRangeChanged(1, shown.size)
        applyToBar()
    }

    // ------------------------------------------------------------ system actions

    private fun openOverlaySettings() {
        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
    }

    /**
     * One tap to get rid of Cameo's notifications: switch on its accessibility service. With Shizuku
     * Cameo does it itself; without, it opens Accessibility settings at the right place.
     */
    private fun removeNotifications() {
        pendingRemoveNotes = false
        if (Bar.enableAccessibility(this)) return afterAccessibilityOn()
        when (Shiz.state(this)) {
            Shiz.State.CONNECTED, Shiz.State.CONNECTING -> grantAndEnable()
            Shiz.State.NEEDS_PERMISSION -> {
                // Carries on from shizukuListener once the user allows Cameo in Shizuku's dialog.
                pendingRemoveNotes = true
                Shiz.requestPermission()
            }
            else -> openAccessibilitySettings()
        }
    }

    /** Through Shizuku: grant WRITE_SECURE_SETTINGS, then switch the accessibility service on. */
    private fun grantAndEnable() {
        Shiz.connectIfAllowed()
        io.execute {
            // Right after the app starts or Shizuku is allowed, the shell service takes a moment to bind.
            val until = android.os.SystemClock.uptimeMillis() + 8000
            while (Shiz.service == null && android.os.SystemClock.uptimeMillis() < until) Thread.sleep(150)
            var ok = Shiz.grantSecureSettings() && Bar.enableAccessibility(this)
            if (!ok) {
                // A shell service left over from the previous version can't grant; let it restart.
                Thread.sleep(1500)
                Shiz.connectIfAllowed()
                ok = Shiz.grantSecureSettings() && Bar.enableAccessibility(this)
            }
            android.util.Log.i("Cameo", "remove notifications: service=${Shiz.service != null} ok=$ok")
            runOnUiThread { if (ok) afterAccessibilityOn() else openAccessibilitySettings() }
        }
    }

    private fun afterAccessibilityOn() {
        android.widget.Toast.makeText(this, "Notifications removed", android.widget.Toast.LENGTH_SHORT).show()
        // The service takes over the bar (and stops the overlay) as soon as it connects.
        systemCard.postDelayed({ renderSystem() }, 600)
    }

    private fun openAccessibilitySettings() {
        android.widget.Toast.makeText(this, "Turn on Cameo here to remove its notifications", android.widget.Toast.LENGTH_LONG).show()
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    /** Push a change to the preview and to the bar on screen straight away. */
    private fun applyToBar() {
        if (prefs.barEnabled) Bar.start(this)
        refreshPreview()
    }

    private fun updateCounter() {
        counter.text = "${selected.size}"
        renderAppsStrip()
    }

    // ----------------------------------------------------------------- data

    private fun loadApps() {
        io.execute {
            val list = Apps.launchable(this)
            runOnUiThread {
                all = list
                duplicateLabels = list.groupBy { it.label.lowercase() }.filter { it.value.size > 1 }.keys
                selected.retainAll { c -> list.any { it.component == c } }
                updateCounter()
                renderOrder()
                filter("")
            }
        }
    }

    private fun filter(q: String) {
        val query = q.trim()
        val old = shown.size
        shown = if (query.isEmpty()) all else all.filter { it.matches(query) }
        // Leave the header (and the search box's focus) alone.
        adapter.notifyItemRangeRemoved(1, old)
        adapter.notifyItemRangeInserted(1, shown.size)
    }

    private fun toggle(c: ComponentName) {
        if (c in selected) selected.remove(c)
        else selected.add(c)
        // Saved straight away, like every other change here.
        prefs.apps = selected.toList()
        if (prefs.barEnabled) Bar.start(this)
        updateCounter()
        renderOrder()
        adapter.notifyItemRangeChanged(1, shown.size)
    }

    /** Done: save, close settings and open the bar so you see the result. */
    private fun done() {
        prefs.apps = selected.toList()
        if (prefs.barEnabled) Bar.start(this, expand = true)
        finish()
    }

    private fun askNotificationsOnce() {
        if (prefs.askedNotifications) return
        prefs.askedNotifications = true
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    // -------------------------------------------------------------- adapter

    private class HeaderHolder(v: View) : RecyclerView.ViewHolder(v)

    private class AppHolder(
        val row: LinearLayout,
        val icon: ImageView,
        val label: TextView,
        val detail: TextView,
        val toggle: ToggleDot,
    ) : RecyclerView.ViewHolder(row) {
        var bound: String? = null
    }

    private inner class AppAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = shown.size + 1
        override fun getItemViewType(position: Int) = if (position == 0) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == 0) {
                (appsHeader.parent as? ViewGroup)?.removeView(appsHeader)
                return HeaderHolder(appsHeader)
            }
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56f)
                setPadding(dp(8f), dp(6f), dp(14f), dp(6f))
                background = ripple()
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val icon = ImageView(this@MainActivity)
            row.addView(icon, LinearLayout.LayoutParams(dp(36f), dp(36f)))
            val texts = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            val label = text("", 16f, fg, Fonts.sans).apply { isSingleLine = true }
            val detail = text("", 12f, muted, Fonts.sans).apply { isSingleLine = true }
            texts.addView(label)
            texts.addView(detail)
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(14f); rightMargin = dp(12f)
            })
            val toggle = ToggleDot(this@MainActivity)
            row.addView(toggle, LinearLayout.LayoutParams(dp(20f), dp(20f)))
            return AppHolder(row, icon, label, detail, toggle)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val h = holder as? AppHolder ?: return
            val entry = shown[position - 1]
            val isOn = entry.component in selected
            h.label.text = entry.label
            // Show the real app name when the launcher label differs, and the package when names clash.
            val extra = buildList {
                if (!entry.appLabel.equals(entry.label, ignoreCase = true)) add(entry.appLabel)
                if (entry.label.lowercase() in duplicateLabels) add(entry.component.packageName)
            }.joinToString(" · ")
            h.detail.text = extra
            h.detail.visibility = if (extra.isEmpty()) View.GONE else View.VISIBLE
            h.toggle.on = isOn
            h.row.contentDescription = entry.label + if (isOn) ", in your bar" else ""
            h.row.setOnClickListener { toggle(entry.component) }

            val style = prefs.iconStyle
            val key = entry.component.flattenToString() + style
            h.bound = key
            h.icon.setImageDrawable(null)
            val size = dp(36f)
            io.execute {
                val bmp = Apps.roundIcon(this@MainActivity, entry.component, size, style)
                runOnUiThread { if (h.bound == key) h.icon.setImageBitmap(bmp) }
            }
        }
    }

    /** 16dp circle: solid accent when chosen, thin grey ring when not. */
    private class ToggleDot(context: Context) : View(context) {
        var on = false
            set(value) { field = value; invalidate() }
        private val d = context.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            val r = 8f * d
            val cx = width / 2f
            val cy = height / 2f
            if (on) {
                paint.style = Paint.Style.FILL
                paint.color = context.getColor(android.R.color.system_accent1_100)
                canvas.drawCircle(cx, cy, r, paint)
            } else {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.5f * d
                paint.color = Color.parseColor("#555555")
                canvas.drawCircle(cx, cy, r - paint.strokeWidth / 2f, paint)
            }
        }
    }

    /**
     * An on/off switch drawn like the system Settings one (40×28dp): on is a light accent track with
     * a dark accent thumb on the right; off is a grey track with a card-coloured thumb on the left.
     * Setting [isChecked] calls [onChange] only when the value changes, like a platform Switch.
     */
    class SysSwitch(context: Context, private val onChange: (Boolean) -> Unit) : View(context) {
        private val d = context.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val onTrack = context.getColor(android.R.color.system_accent1_100)
        private val onThumb = context.getColor(android.R.color.system_accent1_900)
        private val offTrack = Color.parseColor("#474647")
        private val offThumb = Color.parseColor("#1B1B1C")
        private var pos = 0f
        private var anim: ValueAnimator? = null

        var isChecked = false
            set(value) {
                if (field == value) return
                field = value
                anim?.cancel()
                anim = ValueAnimator.ofFloat(pos, if (value) 1f else 0f).apply {
                    duration = if (isAttachedToWindow) 160 else 0
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { pos = it.animatedValue as Float; invalidate() }
                    start()
                }
                if (!isAttachedToWindow) { pos = if (value) 1f else 0f }
                onChange(value)
            }

        init {
            isClickable = true
            isFocusable = true
            setPadding((8 * d).toInt(), (8 * d).toInt(), 0, (8 * d).toInt())
            setOnClickListener { isChecked = !isChecked }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension((40 * d).toInt() + paddingLeft + paddingRight, (28 * d).toInt() + paddingTop + paddingBottom)
        }

        override fun onDraw(canvas: Canvas) {
            val l = paddingLeft.toFloat(); val t = paddingTop.toFloat()
            val w = 40 * d; val h = 28 * d
            paint.color = ArgbEvaluator().evaluate(pos, offTrack, onTrack) as Int
            canvas.drawRoundRect(l, t, l + w, t + h, h / 2, h / 2, paint)
            val r = 12 * d
            val cx = l + 2 * d + r + pos * (w - 4 * d - 2 * r)
            paint.color = ArgbEvaluator().evaluate(pos, offThumb, onThumb) as Int
            canvas.drawCircle(cx, t + h / 2, r, paint)
        }

        override fun getAccessibilityClassName(): CharSequence = android.widget.Switch::class.java.name

        override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.isCheckable = true
            info.isChecked = isChecked
        }
    }

    /** Colour swatch: a filled circle, ringed in the system accent when selected. */
    private class Swatch(context: Context, private val color: Int, private val selected: Boolean) : View(context) {
        private val d = context.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(cx, cy)
            if (selected) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2f * d
                paint.color = context.getColor(android.R.color.system_accent1_100)
                canvas.drawCircle(cx, cy, r - d, paint)
            }
            val inner = r - 6f * d
            paint.style = Paint.Style.FILL
            paint.color = color or 0xFF000000.toInt()
            canvas.drawCircle(cx, cy, inner, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f * d
            paint.color = Color.parseColor("#33FFFFFF")
            canvas.drawCircle(cx, cy, inner, paint)
        }
    }
}
