package io.github.m0n0t0ne0ne.floatbar

import android.Manifest
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Height of the live preview (dp), and how much of its width the closed bar on the left keeps. */
private const val PREVIEW_H = 176f
private const val PREVIEW_CLOSED_W = 40f

/** App icons the summary on the main page shows before counting the rest. */
private const val STRIP_ICONS = 10

private const val REQ_ICON_PICTURE = 7

/** Pictures chosen as app icons are kept as squares of this size. */
private const val ICON_PICTURE_PX = 256

/**
 * Settings. Two pages in one activity:
 *
 * Main: a live preview of the bar (drawn by the real [BarView]), then grouped cards for the bar's
 * look, the apps in it, how apps open, and the system services Cameo relies on.
 *
 * Apps: the bar order (drag, arrows, swipe to remove) and the list of installed apps to pick from.
 *
 * Changes show in the previews only. Each page's (and sheet's) Apply brings what was changed there
 * to the bar and leaves the settings open; going back drops it.
 */
class MainActivity : UiActivity() {

    /** The settings the bar uses. */
    private lateinit var live: Prefs
    /** The settings as edited here, until Apply. */
    private lateinit var prefs: Prefs
    /** The chosen apps, first row then second. */
    private val selected = mutableListOf<ComponentName>()
    private val secondRow = mutableSetOf<ComponentName>()
    private var all = emptyList<AppEntry>()
    private var shown = emptyList<AppEntry>()
    private var duplicateLabels = emptySet<String>()

    // Pages
    private lateinit var mainPage: View
    private lateinit var appsPage: View
    private var onAppsPage = false

    // Main page
    private lateinit var showSwitch: SysSwitch
    private lateinit var permissionCard: View
    private lateinit var previewBox: FrameLayout
    private lateinit var previewOpen: BarView
    private lateinit var previewClosed: BarView
    private var barColours: ColourPicker? = null
    private var dotColours: ColourPicker? = null
    private var opacitySeek: SeekBar? = null
    private lateinit var positionValue: TextView
    private lateinit var appsStrip: LinearLayout
    private lateinit var appsCount: TextView
    private lateinit var longPressControl: Segmented
    private lateinit var systemCard: LinearLayout

    // Apps page
    private lateinit var appsHeader: View
    private lateinit var counter: TextView
    private lateinit var adapter: AppAdapter
    private lateinit var rowsControl: Segmented
    private lateinit var firstRowTitle: TextView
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

    /** One background thread; work handed over after the screen closed is dropped instead of crashing. */
    private val io = ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        live = Prefs(this)
        live.migrateGraphiteOpacity()
        live.migrateRows()
        prefs = Prefs(this, draft = true)
        // A rotation keeps what was being edited.
        if (savedInstanceState == null) prefs.copyFrom(live, Prefs.LOOK_KEYS + Prefs.APP_KEYS)
        Shiz.init(this)
        Shiz.addListener(shizukuListener)
        Shiz.connectIfAllowed()
        readApps()
        setContentView(buildUi())
        registerBack()
        loadApps()
        askNotificationsOnce()
    }

    override fun onResume() {
        super.onResume()
        val granted = Bar.canShow(this)
        permissionCard.visibility = if (granted) View.GONE else View.VISIBLE
        showSwitch.isChecked = live.barEnabled && granted
        if (granted && live.barEnabled) Bar.start(this)
        Shiz.connectIfAllowed()
        renderSystem()
        renderPosition()
        // The wallpaper (and so its colours) may have changed while we were away.
        barColours?.render()
        dotColours?.render()
        refreshPreview()
    }

    override fun onDestroy() {
        Shiz.removeListener(shizukuListener)
        iconSheet?.dismiss()
        io.shutdown()
        super.onDestroy()
    }

    @Deprecated("Used below Android 13; newer versions use the back callback.")
    override fun onBackPressed() {
        goBack()
    }

    /** Back drops what was changed on this page since its last Apply. */
    private fun goBack() {
        val keys = if (onAppsPage) Prefs.APP_KEYS else Prefs.LOOK_KEYS + Prefs.APP_KEYS
        if (prefs.differsFrom(live, keys)) notApplied()
        prefs.copyFrom(live, keys)
        if (onAppsPage) {
            readApps()
            showMain()
        } else {
            finish()
        }
    }

    private fun notApplied() = toast("Changes not applied. Tap Apply to keep them.")

    private fun registerBack() {
        if (Build.VERSION.SDK_INT < 33) return
        onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { goBack() }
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
        // The preview stays in view above the settings, except on a screen too short for both.
        val pinned = resources.configuration.screenHeightDp >= 600
        val head = if (pinned) page else content

        // Title and the master switch.
        val top = row().apply { setPadding(dp(4f), dp(8f), 0, dp(4f)) }
        top.addView(text("CAMEO", 26f, fg, Fonts.dot).apply { letterSpacing = 0.14f },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(text("Show bar", 14f, muted, Fonts.sans), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10f) })
        showSwitch = switch { on ->
            val granted = Bar.canShow(this)
            if (on == (live.barEnabled && granted)) return@switch
            live.barEnabled = on
            if (on) {
                if (granted) Bar.start(this) else openOverlaySettings()
            } else {
                Bar.stop(this)
            }
        }
        top.addView(showSwitch)
        head.addView(top)
        head.addView(buildPreview(), lp(top = 8f, height = PREVIEW_H))
        page.addView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(content)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8f) })
        page.addView(primaryButton("APPLY") { applySettings() }, lp(top = 8f, height = 48f))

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

        // ---- Apps ----
        content.addView(sectionTitle("APPS"))
        val appsCard = card()
        val appsTop = row().apply {
            setPadding(0, dp(12f), 0, dp(12f))
            background = ripple()
            isClickable = true
            contentDescription = "Choose and order apps, and change their icons"
            setOnClickListener { showApps() }
        }
        val appsText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val appsTitle = row()
        appsTitle.addView(text("Apps and icons", 16f, fg, Fonts.sans))
        appsCount = text("", 13f, muted, Fonts.sans)
        appsTitle.addView(appsCount, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8f) })
        appsText.addView(appsTitle)
        appsStrip = row()
        appsText.addView(appsStrip, lp(top = 8f))
        appsTop.addView(appsText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        appsTop.addView(chevron())
        appsCard.addView(appsTop)
        appsCard.addView(divider())
        // Under its title: there's one option per icon pack.
        appsCard.addView(text("Icon style", 16f, fg, Fonts.sans), lp(top = 12f))
        appsCard.addView(Segmented(
            options = {
                val list = mutableListOf(Prefs.ICONS_THEMED to "Themed", Prefs.ICONS_ORIGINAL to "Original")
                IconPacks.installed(this).forEach { list.add(Prefs.ICONS_PACK_PREFIX + it.packageName to it.label) }
                list
            },
            selected = { prefs.iconStyle },
            pick = {
                prefs.iconStyle = it
                adapter.notifyItemRangeChanged(1, shown.size)
                renderAppsStrip()
                renderOrder()
                refreshPreview()
            },
            fitUpTo = 4,
        ).view, lp(top = 8f).apply { bottomMargin = dp(12f) })
        content.addView(appsCard, lp(top = 8f))

        // ---- Bar ----
        content.addView(sectionTitle("BAR"))
        val barCard = card()
        barCard.addView(line("Shape", Segmented(
            options = {
                listOf(
                    Prefs.SHAPE_CLASSIC to "Classic",
                    Prefs.SHAPE_MENISCUS to "Meniscus",
                    Prefs.SHAPE_CAPSULE to "Capsule",
                )
            },
            selected = { prefs.barShape },
            pick = { prefs.barShape = it; refreshPreview() },
        ).view))
        barCard.addView(divider())
        barCard.addView(line("Opens as", Segmented(
            options = { listOf("column" to "Column", "row" to "Row") },
            selected = { if (prefs.openHorizontal) "row" else "column" },
            pick = { prefs.openHorizontal = it == "row"; refreshPreview() },
        ).view))
        barCard.addView(divider())
        barColours = ColourPicker(
            title = "Colour",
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
        )
        barCard.addView(barColours!!.view)
        barCard.addView(divider())
        dotColours = ColourPicker(
            title = "Dot",
            presets = listOf(
                Prefs.BAR_BLACK to "Black",
                Prefs.BAR_GRAPHITE to "Graphite",
                Prefs.BAR_WHITE to "White",
                Prefs.BAR_RED to "Red",
                Prefs.BAR_WALLPAPER to "Wallpaper",
            ),
            preset = { prefs.dotColorPreset },
            setPreset = { prefs.dotColorPreset = it },
            tone = { prefs.dotWallpaperTone },
            setTone = { prefs.dotWallpaperTone = it },
            fallbackTone = BarStyle.TONE_ACCENT,
            what = "dot",
        )
        barCard.addView(dotColours!!.view)
        barCard.addView(divider())
        val opacityValue = text("", 14f, muted, Fonts.sans).apply { gravity = Gravity.END }
        val seek = slider(60, ((prefs.barOpacity - 0.4f) * 100).roundToInt(), "Bar opacity") { p, fromUser ->
            opacityValue.text = "${40 + p}%"
            if (fromUser) { prefs.barOpacity = (40 + p) / 100f; refreshPreview() }
        }.also { opacitySeek = it }
        opacityValue.text = "${40 + seek.progress}%"
        barCard.addView(line("Opacity", row().apply {
            addView(seek, LinearLayout.LayoutParams(0, dp(40f), 1f))
            addView(opacityValue, LinearLayout.LayoutParams(dp(48f), ViewGroup.LayoutParams.WRAP_CONTENT))
        }))
        barCard.addView(divider())
        barCard.addView(line("Outline", rightAligned(
            switch { on -> prefs.barOutline = on; refreshPreview() }.apply { isChecked = prefs.barOutline })))
        barCard.addView(divider())
        positionValue = text("", 14f, muted, Fonts.sans)
        barCard.addView(line("Position", rightAligned(row().apply {
            addView(positionValue)
            addView(chevron())
        })).apply {
            background = ripple()
            setOnClickListener { PositionActivity.open(this@MainActivity) }
        })
        content.addView(barCard, lp(top = 8f))

        // ---- Behaviour ----
        content.addView(sectionTitle("OPENING APPS"))
        val behaviourCard = card()
        behaviourCard.addView(line("Tap", Segmented(
            options = { listOf("popup" to "Pop-up", "full" to "Full screen") },
            selected = { if (prefs.openAsPopUp) "popup" else "full" },
            pick = { prefs.openAsPopUp = it == "popup"; longPressControl.render() },
        ).view))
        behaviourCard.addView(divider())
        longPressControl = Segmented(
            options = { listOf("close" to "Close app", "other" to if (prefs.openAsPopUp) "Full screen" else "Pop-up") },
            selected = { if (prefs.longPressOpensOtherWay) "other" else "close" },
            pick = { prefs.longPressOpensOtherWay = it == "other" },
        )
        behaviourCard.addView(line("Long press", longPressControl.view))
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
        val boxH = dp(PREVIEW_H)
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
        previewBox.addView(previewClosed, FrameLayout.LayoutParams(dp(PREVIEW_CLOSED_W), boxH, Gravity.START or Gravity.TOP))

        previewBox.addView(text("PREVIEW", 11f, Color.parseColor("#B3FFFFFF"), Fonts.dot).apply {
            letterSpacing = 0.14f
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(14f) })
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
        previewClosed.collapsedTop = (dp(PREVIEW_H) - previewClosed.collapsedH) / 2f
        // The open column stands at the right edge; the open row runs along the bottom from it.
        val viewH = (dp(PREVIEW_H) / previewScale).roundToInt()
        val inset = dp(14f) / previewScale
        val row = prefs.openHorizontal
        val n = selected.size
        previewOpen.horizontal = row
        previewOpen.firstLine = rows().first.size
        previewOpen.expandedTop = if (row) viewH - inset - previewOpen.rowThickness(n) else inset
        // The row may take the whole width the closed bar leaves.
        val rowW = ((resources.displayMetrics.widthPixels - dp(32f + PREVIEW_CLOSED_W)) / previewScale).roundToInt()
        previewOpen.maxLength = if (row) rowW - inset else viewH - 2 * inset
        val openW = if (row) rowW else maxOf(dp(110f), (previewOpen.expandedW(n) + previewOpen.pad).roundToInt())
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
            if (a11y) item("Accessibility overlay", null, status("On", good))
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
                null to status("Connected", good)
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
        page.addView(primaryButton("APPLY") { applyApps() }, lp(top = 8f, height = 48f))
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
            setOnClickListener { goBack() }
        }, LinearLayout.LayoutParams(dp(44f), dp(44f)))
        top.addView(text("APPS", 26f, fg, Fonts.dot).apply { letterSpacing = 0.14f },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(4f) })
        counter = text("", 15f, accentLight, Fonts.dot).apply { letterSpacing = 0.08f }
        top.addView(counter)
        h.addView(top)

        rowsControl = Segmented(
            options = {
                if (prefs.openHorizontal) listOf("1" to "One row", "2" to "Two rows")
                else listOf("1" to "One column", "2" to "Two columns")
            },
            selected = { if (prefs.twoRows) "2" else "1" },
            pick = { useTwoRows(it == "2") },
            trackColour = surface,
        )
        h.addView(rowsControl.view, lp(top = 4f))
        h.addView(text("1 is next to the settings button. Tap an app to change its icon, swipe left to remove it.",
            13f, muted, Fonts.sans).apply { setPadding(dp(4f), 0, dp(4f), 0) }, lp(top = 12f))
        firstRowTitle = sectionTitle("").apply { setPadding(dp(6f), dp(16f), 0, 0) }
        h.addView(firstRowTitle)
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
        rowsControl.render()
        renderOrder()
        adapter.notifyItemRangeChanged(1, shown.size)
        appsPage.visibility = View.VISIBLE
        appsPage.alpha = 0f
        appsPage.translationX = dp(40f).toFloat()
        appsPage.animate().alpha(1f).translationX(0f).setDuration(200)
            .setInterpolator(DecelerateInterpolator(2f)).withEndAction { mainPage.visibility = View.INVISIBLE }.start()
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
        hideUndo.run()
        updateCounter()
        refreshPreview()
    }

    /**
     * Colour presets and, while Wallpaper is chosen, every colour the wallpaper offers. Used for the
     * bar colour and the dot colour.
     */
    private inner class ColourPicker(
        title: String,
        private val presets: List<Pair<String, String>>,
        private val preset: () -> String,
        private val setPreset: (String) -> Unit,
        private val tone: () -> String,
        private val setTone: (String) -> Unit,
        /** Used when the chosen wallpaper colour isn't on this wallpaper. */
        private val fallbackTone: String,
        /** "bar" or "dot", for accessibility labels. */
        private val what: String,
    ) {
        private val swatchRow = row()
        private val toneRow = row()
        private val toneBox = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(10f), dp(12f), dp(12f))
            background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor(sunken) }
            addView(HorizontalScrollView(this@MainActivity).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(toneRow)
            })
        }
        val view = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(line(title, swatchRow))
            addView(toneBox, lp().apply { bottomMargin = dp(12f) })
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
                        refreshPreview()
                    }
                    addView(Swatch(this@MainActivity, color, on), FrameLayout.LayoutParams(dp(44f), dp(44f), Gravity.CENTER))
                }, LinearLayout.LayoutParams(0, dp(48f), 1f))
            }

            val onWallpaper = current == Prefs.BAR_WALLPAPER
            val tones = if (onWallpaper) BarStyle.wallpaperTones(this@MainActivity, keep = tone()) else emptyList()
            val chosen = tones.firstOrNull { it.key == tone() }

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
                        refreshPreview()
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

    private fun readApps() {
        secondRow.clear()
        secondRow.addAll(prefs.secondRow)
        setRows(prefs.apps)
    }

    /** The chosen apps on the first and second row; with one row they're all on the first. */
    private fun rows() =
        if (prefs.twoRows) selected.partition { it !in secondRow } else selected.toList() to emptyList()

    /** Take [apps] as the chosen apps, keeping the first row's ahead of the second's. */
    private fun setRows(apps: List<ComponentName>) {
        selected.clear()
        selected.addAll(apps)
        val (first, second) = rows()
        selected.clear()
        selected.addAll(first + second)
    }

    private fun rowName(second: Boolean) = when {
        prefs.openHorizontal -> if (second) "Bottom" else "Top"
        else -> if (second) "Right" else "Left"
    }

    private fun useTwoRows(on: Boolean) {
        prefs.twoRows = on
        // The first time, share the apps out between the rows.
        if (on && selected.none { it in secondRow }) secondRow.addAll(selected.drop((selected.size + 1) / 2))
        setRows(selected.toList())
        saveApps()
    }

    /** The bar order as listed: the first row's apps, a null for the second row's title, then its apps. */
    private fun orderItems(): List<ComponentName?> = buildList {
        val (first, second) = rows()
        addAll(first)
        if (prefs.twoRows) add(null)
        addAll(second)
    }

    /** The chosen apps in bar order, numbered from the settings button, with a drag handle and up/down buttons. */
    private fun renderOrder() {
        if (!::orderList.isInitialized) return
        orderList.removeAllViews()
        val kind = if (prefs.openHorizontal) "ROW" else "COLUMN"
        firstRowTitle.text = if (prefs.twoRows) "${rowName(false).uppercase()} $kind" else "IN YOUR BAR"
        if (selected.isEmpty()) {
            orderList.addView(text("No apps yet. Pick some below.", 14f, muted, Fonts.sans).apply {
                setPadding(dp(4f), dp(8f), 0, 0)
            })
            return
        }
        val items = orderItems()
        var count = 0
        items.forEachIndexed { i, c ->
            if (c == null) {
                count = 0
                // As tall as an app, so dragging past it works like dragging past one.
                orderList.addView(sectionTitle("${rowName(true).uppercase()} $kind").apply {
                    gravity = Gravity.BOTTOM
                    setPadding(dp(6f), 0, 0, dp(4f))
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, orderRowH - dp(6f)).apply { topMargin = dp(6f) })
                return@forEachIndexed
            }
            val number = ++count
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
            rowV.addView(text("$number", 15f, accentLight, Fonts.dot).apply { gravity = Gravity.CENTER; isSingleLine = true },
                LinearLayout.LayoutParams(dp(26f), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8f) })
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
            rowV.addView(arrow("▼", "Move down", i < items.size - 1) { moveApp(i, i + 1) },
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
            rowV.contentDescription = "$number, ${entry?.label ?: c.packageName}. Tap to change its icon. Swipe left to remove."
            rowV.setOnClickListener { showIconPicker(c, entry?.label ?: c.packageName) }
            orderList.addView(cell, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, orderRowH - dp(6f)).apply { topMargin = dp(6f) })
            attachDrag(handle, cell, i)
            attachSwipe(rowV, cell.getChildAt(0), selected.indexOf(c))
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
                    target = (index + Math.round(dy / orderRowH)).coerceIn(0, orderList.childCount - 1)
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
        saveApps()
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
        setRows(selected.toList())
        saveApps()
    }

    /** Keep the chosen apps in the draft; refresh the order list, the counter and the checkmarks. */
    private fun saveApps() {
        prefs.apps = selected.toList()
        prefs.secondRow = secondRow.toSet()
        updateCounter()
        renderOrder()
        adapter.notifyItemRangeChanged(1, shown.size)
    }

    /** The apps page's Apply: the bar on screen takes the apps and their order. */
    private fun applyApps() {
        live.copyFrom(prefs, Prefs.APP_KEYS)
        refreshBar()
        toast("Applied")
    }

    private fun refreshBar() {
        if (live.barEnabled) Bar.start(this)
    }

    /** Move an entry of [orderItems]; past the second row's title means into the other row. */
    private fun moveApp(from: Int, to: Int) {
        val items = orderItems().toMutableList()
        if (from !in items.indices || to !in items.indices || from == to) return renderOrder()
        items.add(to, items.removeAt(from))
        val split = items.indexOf(null)
        if (split >= 0) {
            secondRow.clear()
            secondRow.addAll(items.drop(split + 1).filterNotNull())
        }
        selected.clear()
        selected.addAll(items.filterNotNull())
        saveApps()
    }

    // ------------------------------------------------------------ per-app icons

    /** The app waiting for a picture from the photo picker. */
    private var pendingIconApp: ComponentName? = null
    private var iconSheet: android.app.Dialog? = null

    /** One app's icon while it's being chosen: its source (null: same as the bar) and how it's drawn. */
    private class IconDraft(val app: ComponentName, var source: String?, var look: IconLook?) {
        /** Pictures saved while choosing; the ones not used in the end are deleted. */
        val pictures = mutableListOf<String>()
        var applied = false
    }
    private var iconDraft: IconDraft? = null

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

    /**
     * One choice in the icon picker: the icon in that style over a short name, ringed when chosen.
     * Icon pack icons show as white glyphs, like in the pack browser.
     */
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
            val glyph = style.startsWith(Prefs.ICONS_PACK_PREFIX) || style.startsWith(Prefs.ICONS_PACK_ICON_PREFIX)
            if (glyph) glyphPlate(icon)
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
                val bmp = if (glyph) Apps.browseGlyph(this@MainActivity, c, size, style)
                else Apps.iconInStyle(this@MainActivity, c, size, style)
                runOnUiThread { icon.setImageBitmap(bmp) }
            }
        }

    /** The dark circle white glyphs are shown on while choosing. */
    private fun glyphPlate(icon: ImageView, on: Boolean = false) {
        icon.setPadding(dp(9f), dp(9f), dp(9f), dp(9f))
        icon.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(raised)
            if (on) setStroke(dp(2f), accentLight)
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
     * Choose one app's icon (follow the bar's icon style, Nothing themed, the app's own, a pack, any
     * pack icon or a picture) and how it's drawn: glyph, size, plate and plate colour. Only the
     * preview changes until Apply.
     */
    private fun showIconPicker(c: ComponentName, label: String) {
        if (iconSheet != null) return
        val packs = IconPacks.installed(this)
        val saved = live.iconFor(c)
        // "Nothing themed" chosen before styles existed becomes the same thing in the new form.
        val draft = if (saved == Prefs.ICONS_THEMED) IconDraft(c, Prefs.ICONS_ORIGINAL, IconLook.THEMED)
        else IconDraft(c, saved, if (saved == null) null else live.lookFor(c) ?: IconLook.DEFAULT)
        val before = draft.source to draft.look
        fun changed() = before != (draft.source to draft.look)
        iconDraft = draft

        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        // Preview: the icon as the bar will draw it, over the wallpaper's colours. Always in view.
        val big = ImageView(this)
        page.addView(row().apply {
            setPadding(dp(16f), 0, dp(16f), 0)
            background = wallpaperBackdrop()
            addView(big, LinearLayout.LayoutParams(dp(56f), dp(56f)))
            addView(text(label, 18f, Color.WHITE, Fonts.sans).apply { isSingleLine = true },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(16f) })
        }, lp(height = 88f))
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(body)
        }
        page.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(primaryButton("APPLY") {
            if (changed()) applyIcon(draft)
            draft.applied = true
            iconSheet?.dismiss()
        }, lp(top = 12f, height = 48f))

        fun render() {
            body.removeAllViews()
            val source = draft.source
            val look = draft.look
            val px = dp(56f)
            val barStyle = prefs.iconStyle
            io.execute {
                val bmp = if (source == null || look == null) Apps.iconInStyle(this, c, px, barStyle)
                else Apps.customIcon(this, c, px, source, look)
                runOnUiThread { if (draft.source == source && draft.look == look) big.setImageBitmap(bmp) }
            }

            // ---- Which icon ----
            val themed = source == Prefs.ICONS_ORIGINAL && look == IconLook.THEMED
            val tiles = mutableListOf<View>()
            tiles.add(iconTile(c, barStyle, "Bar style", source == null) { setAppIcon(null, null) })
            tiles.add(iconTile(c, Prefs.ICONS_THEMED, "Themed", themed) {
                setAppIcon(Prefs.ICONS_ORIGINAL, IconLook.THEMED)
            })
            tiles.add(iconTile(c, Prefs.ICONS_ORIGINAL, "App's own", source == Prefs.ICONS_ORIGINAL && !themed) {
                setAppIcon(Prefs.ICONS_ORIGINAL, if (look == null || look == IconLook.THEMED) IconLook.DEFAULT else look)
            })
            packs.forEach { p ->
                // An icon browsed from the pack shows in the pack's place.
                val browsed = source?.takeIf { it.startsWith(Prefs.ICONS_PACK_ICON_PREFIX + p.packageName + ":") }
                val style = browsed ?: (Prefs.ICONS_PACK_PREFIX + p.packageName)
                tiles.add(iconTile(c, style, p.label, source == style) { setAppIcon(style, packLook(look)) })
            }
            if (source != null && source.startsWith(Prefs.ICONS_IMAGE_PREFIX)) tiles.add(iconTile(c, source, "Picture", true) {})
            body.addView(tileGrid(tiles, perRow = 5), lp(top = 8f))
            val actions = row()
            packs.forEach { p ->
                actions.addView(smallButton("Browse ${p.label}") { showPackBrowser(c, label, p) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8f) })
            }
            actions.addView(smallButton("Picture") { pickPicture(c) })
            body.addView(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(actions)
            }, lp(top = 4f))

            // ---- How it's drawn (only for an icon of its own) ----
            if (source == null || look == null) return
            fun set(l: IconLook) = setAppIcon(source, l)
            val style = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            style.addView(line("Glyph", Segmented(
                options = { listOf(IconLook.GLYPH_WHITE to "White", IconLook.GLYPH_BLACK to "Black", IconLook.GLYPH_ORIGINAL to "Original") },
                selected = { look.glyph },
                pick = { set(look.copy(glyph = it)) },
            ).view))
            style.addView(line("Size", Segmented(
                options = { listOf(IconLook.SIZE_SMALL to "Small", IconLook.SIZE_MEDIUM to "Medium", IconLook.SIZE_LARGE to "Large") },
                selected = { look.size },
                pick = { set(look.copy(size = it)) },
            ).view))
            style.addView(line("Plate", Segmented(
                options = { listOf(IconLook.BG_NONE to "None", IconLook.BG_GLASS to "Glass", IconLook.BG_SOLID to "Solid") },
                selected = { look.background },
                pick = { set(look.copy(background = it)) },
            ).view))
            if (look.usesPlate) {
                val plates = IconLook.plates(this, keep = look.plate)
                style.addView(row().apply {
                    addView(text("Plate colour", 16f, fg, Fonts.sans), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(text(plates.firstOrNull { it.first == look.plate }?.second.orEmpty(), 14f, muted, Fonts.sans))
                }, lp(top = 10f))
                style.addView(tileGrid(plates.map { (key, name) ->
                    val on = key == look.plate
                    FrameLayout(this).apply {
                        contentDescription = "$name plate" + if (on) ", selected" else ""
                        background = ripple(round = true)
                        setOnClickListener { set(look.copy(plate = key)) }
                        addView(Swatch(this@MainActivity, IconLook.plateColour(this@MainActivity, key), on),
                            FrameLayout.LayoutParams(dp(44f), dp(44f), Gravity.CENTER))
                    }
                }, perRow = 7), lp(top = 4f))
            }
            body.addView(style, lp(top = 12f))
        }

        iconPickerRender = {
            // Keep the scroll position while the sheet is rebuilt.
            val y = scroll.scrollY
            render()
            scroll.post { scroll.scrollTo(0, y) }
        }
        render()
        iconSheet = sheet(page, tall = true).also {
            it.setOnDismissListener {
                iconPickerRender = null
                iconSheet = null
                iconDraft = null
                if (!draft.applied && changed()) notApplied()
                val inUse = live.iconFor(c)
                draft.pictures.filter { name -> inUse != Prefs.ICONS_IMAGE_PREFIX + name }
                    .forEach { name -> java.io.File(Apps.customIconDir(this), name).delete() }
            }
            it.show()
        }
    }

    /** A pack icon comes out as the white glyph it was picked as, unless a black one was set. */
    private fun packLook(look: IconLook?) = (look ?: IconLook.DEFAULT).let {
        if (it.glyph == IconLook.GLYPH_ORIGINAL) it.copy(glyph = IconLook.GLYPH_WHITE) else it
    }

    /** Every icon in [pack] as a white glyph, searchable by name; tapping one gives it to [c]. */
    private fun showPackBrowser(c: ComponentName, appLabel: String, pack: IconPacks.Pack) {
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val count = text("Loading icons…", 13f, muted, Fonts.sans)
        body.addView(row().apply {
            setPadding(dp(4f), 0, dp(4f), 0)
            addView(text(pack.label.uppercase(), 18f, fg, Fonts.dot).apply {
                letterSpacing = 0.12f
                isSingleLine = true
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(count)
        })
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

        // Each icon's drawable name and the label under it.
        var icons = emptyList<Pair<String, String>>()
        var match: String? = null
        var shownIcons = emptyList<Pair<String, String>>()
        val size = dp(48f)
        val current = iconDraft?.source
        val dialogRef = arrayOfNulls<android.app.Dialog>(1)
        class Cell(val icon: ImageView, val label: TextView, view: View) : RecyclerView.ViewHolder(view)
        val grid = object : RecyclerView.Adapter<Cell>() {
            override fun getItemCount() = shownIcons.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Cell {
                val icon = ImageView(this@MainActivity)
                val label = text("", 12f, muted, Fonts.sans).apply {
                    gravity = Gravity.CENTER
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                return Cell(icon, label, LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(2f), dp(8f), dp(2f), dp(8f))
                    background = ripple()
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    addView(icon, LinearLayout.LayoutParams(dp(52f), dp(52f)))
                    addView(label, lp(top = 6f))
                })
            }
            override fun onBindViewHolder(holder: Cell, position: Int) {
                val (name, label) = shownIcons[position]
                val source = Prefs.ICONS_PACK_ICON_PREFIX + pack.packageName + ":" + name
                val v = holder.icon
                glyphPlate(v, source == current)
                v.tag = source
                v.setImageDrawable(null)
                holder.label.text = label
                holder.itemView.contentDescription = label + if (source == current) ", selected" else ""
                holder.itemView.setOnClickListener {
                    setAppIcon(source, packLook(iconDraft?.look))
                    dialogRef[0]?.dismiss()
                }
                io.execute {
                    // Skip it if it was scrolled past before its turn came.
                    if (v.tag != source) return@execute
                    val bmp = Apps.browseGlyph(this@MainActivity, c, size, source)
                    runOnUiThread { if (v.tag == source) v.setImageBitmap(bmp) }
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
            val query = q.trim()
            val found = if (query.isEmpty()) icons else icons.filter { it.second.contains(query, ignoreCase = true) }
            count.text = if (found.size == 1) "1 icon" else "${found.size} icons"
            // The pack's own icon for this app comes first.
            shownIcons = if (query.isEmpty()) listOfNotNull(match?.let { it to "For $appLabel" }) + found else found
            grid.notifyDataSetChanged()
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = show(s?.toString().orEmpty())
        })
        io.execute {
            val list = IconPacks.allIcons(this, pack.packageName).map { it to IconPacks.label(it) }
            val own = IconPacks.match(this, pack.packageName, c)
            runOnUiThread { icons = list; match = own; show(search.text.toString()) }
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
                    val draft = iconDraft?.takeIf { it.app == c }
                    if (draft == null) {
                        // The icon picker was closed meanwhile.
                        java.io.File(Apps.customIconDir(this), name).delete()
                    } else {
                        draft.pictures += name
                        setAppIcon(Prefs.ICONS_IMAGE_PREFIX + name, draft.look ?: IconLook.DEFAULT)
                    }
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

    /** Choose [source] drawn in [look] in the open icon picker (null source: follow the bar's icon style). */
    private fun setAppIcon(source: String?, look: IconLook?) {
        val draft = iconDraft ?: return
        draft.source = source
        draft.look = if (source == null) null else look
        iconPickerRender?.invoke()
    }

    /** The icon picker's Apply: save the icon and show it everywhere. */
    private fun applyIcon(draft: IconDraft) {
        val old = live.iconFor(draft.app)
        if (old != draft.source && old != null && old.startsWith(Prefs.ICONS_IMAGE_PREFIX)) {
            java.io.File(Apps.customIconDir(this), old.removePrefix(Prefs.ICONS_IMAGE_PREFIX)).delete()
        }
        live.setIconFor(draft.app, draft.source)
        live.setLookFor(draft.app, draft.look)
        renderOrder()
        renderAppsStrip()
        adapter.notifyItemRangeChanged(1, shown.size)
        refreshPreview()
        refreshBar()
        toast("Applied")
    }

    private fun renderPosition() {
        positionValue.text = (if (live.onLeft) "Left edge" else "Right edge") + if (live.positionLocked) " · Locked" else ""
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
        if (c in selected) selected.remove(c) else putInRow(c, second = false)
        saveApps()
    }

    /** Add [c] at the end of a row, or move it there. */
    private fun putInRow(c: ComponentName, second: Boolean) {
        selected.remove(c)
        if (prefs.twoRows) { if (second) secondRow.add(c) else secondRow.remove(c) }
        setRows(selected + c)
    }

    /** The settings page's Apply. */
    private fun applySettings() {
        live.copyFrom(prefs, Prefs.LOOK_KEYS + Prefs.APP_KEYS)
        refreshBar()
        toast("Applied")
    }

    private fun askNotificationsOnce() {
        if (live.askedNotifications) return
        live.askedNotifications = true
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
        /** With two rows, a button for each instead of [toggle]. */
        val rows: List<TextView>,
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
            val rows = List(2) { i ->
                text("", 13f, fg, Fonts.sans).apply {
                    gravity = Gravity.CENTER
                    row.addView(this, LinearLayout.LayoutParams(dp(66f), dp(40f)).apply { if (i > 0) leftMargin = dp(6f) })
                }
            }
            return AppHolder(row, icon, label, detail, toggle, rows)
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
            h.toggle.visibility = if (prefs.twoRows) View.GONE else View.VISIBLE
            h.rows.forEachIndexed { i, b ->
                b.visibility = if (prefs.twoRows) View.VISIBLE else View.GONE
                if (!prefs.twoRows) return@forEachIndexed
                val second = i == 1
                val here = isOn && (entry.component in secondRow) == second
                b.text = rowName(second)
                b.setTextColor(if (here) accentDark else fg)
                b.background = GradientDrawable().apply { cornerRadius = dp(14f).toFloat(); setColor(if (here) accentLight else raised) }
                b.contentDescription = "${entry.label}, ${rowName(second)}" + if (here) ", selected" else ""
                b.setOnClickListener {
                    if (here) selected.remove(entry.component) else putInRow(entry.component, second)
                    saveApps()
                }
            }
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
