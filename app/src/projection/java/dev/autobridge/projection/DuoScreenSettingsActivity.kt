package dev.autobridge.projection

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.design.ThemeHolder
import dev.autobridge.duoscreen.DuoScreenHost
import dev.autobridge.duoscreen.R
import dev.autobridge.duoscreen.input.AndroidAutoInputBackend
import dev.autobridge.duoscreen.input.NativeInputStatus
import dev.autobridge.duoscreen.layout.DuoScreenLayout
import dev.autobridge.duoscreen.layout.DuoScreenPreset
import dev.autobridge.duoscreen.layout.DuoScreenStore
import dev.autobridge.duoscreen.system.DuoScreenBackend
import dev.autobridge.duoscreen.system.DuoScreenOps
import dev.autobridge.duoscreen.system.DuoScreenProtectedApps
import dev.autobridge.duoscreen.system.DuoScreenRootOps
import dev.autobridge.duoscreen.system.DuoScreenSelfPane
import dev.autobridge.i18n.AppLocale
import dev.autobridge.input.ShizukuInputBackend
import dev.autobridge.input.UsbRole
import dev.autobridge.settings.ScreenAppearance
import dev.autobridge.shizuku.ShizukuGrant
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.BottomSheet
import dev.autobridge.ui.AutoBridgeDesign.stack
import dev.autobridge.ui.AppFonts

/**
 * Phone-side setup for Duo Screen: which app each pane runs, how many panes there are, and whether
 * the privileged backend it needs is actually reachable.
 *
 * Every change is written to [DuoScreenStore] and then pushed at a live session through
 * [DuoScreenHost], so picking a different app for a pane swaps that pane on the car display while
 * the driver is looking at it. With no session running the store is all there is, and the choice
 * takes effect at the next connection; [applied] is what tells the two cases apart out loud.
 */
class DuoScreenSettingsActivity : Activity() {
    companion object {
        fun intent(context: Context): Intent = Intent(context, DuoScreenSettingsActivity::class.java)

        /** Icon for the "leave this pane empty" cell, so the grid has no gap in it. */
        private const val CLEAR_ICON = dev.autobridge.R.drawable.ic_browser_close

        private const val MAPS_PACKAGE = "com.google.android.apps.maps"

        /** Tried in this order for the bottom pane of the Maps + music shortcut, when none is chosen yet. */
        private val MUSIC_APPS = listOf(
            "com.google.android.apps.youtube.music",
            "com.spotify.music",
            "com.apple.android.music",
        )
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // System and Auto modes depend on night mode and the clock, which may have moved on.
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
    }

    override fun onResume() {
        super.onResume()
        dev.autobridge.projection.desktop.DesktopPaneTarget.install(this)
        render()
    }

    private fun render() {
        val body = AutoBridgeDesign.body(this)
        val backend = DuoScreenStore.backend(this)

        // ── Backend: Shizuku or root ─────────────────────────────────────────
        // Two ways to get the privileges Duo Screen needs; the driver picks the one their phone
        // has. The banner under it then speaks for that one only. AA status is shown on Home
        // already.
        body.stack(backendSegments(backend), gap = 8)
        body.stack(backendBanner(backend))

        // ── PANES ────────────────────────────────────────────────────────────
        // The car screen as it will look: each pane drawn where the current layout puts it, with
        // the app it holds. Tapping a pane picks its app. This is the only pane list on the page:
        // a row per pane under it said the same thing again.
        val paneCount = DuoScreenStore.paneCount(this)
        body.stack(AutoBridgeDesign.sectionLabel(this, getString(R.string.duo_screen_panes_section)), gap = 2)
        body.addView(
            layoutPreview(DuoScreenStore.preset(this), paneCount, DuoScreenStore.packages(this)),
            LinearLayout.LayoutParams(-1, dp(200)).apply { bottomMargin = dp(14) }
        )

        // ── LAYOUT ───────────────────────────────────────────────────────────
        body.stack(AutoBridgeDesign.sectionLabel(this, getString(R.string.duo_screen_layout_section)), gap = 2)

        // Layout preset visual chips + content scale chips inside one card
        val preset = DuoScreenStore.preset(this)
        val scale = DuoScreenStore.contentScale(this)
        body.stack(layoutCard(paneCount, preset, scale))

        // ── SHORTCUT ─────────────────────────────────────────────────────────
        // One tap to the arrangement a portrait head unit is made for: the map on top, music below.
        body.stack(
            AutoBridgeDesign.contentRow(
                context = this,
                title = getString(R.string.duo_screen_shortcut_title),
                subtitle = getString(R.string.duo_screen_shortcut_caption),
                accent = AutoBridgeDesign.ACCENT,
                badgeIcon = DuoScreenPreset.STACKED_60_40.iconRes,
            ) { applyMapsAndMusic() },
            gap = 8
        )

        // Reset arrangement row: a standalone card (no icon badge, design 08), title over hint
        // with a trailing chevron.
        body.stack(resetArrangementCard(), gap = 14)

        // ── EXPERIMENTAL INPUT ───────────────────────────────────────────────
        body.stack(AutoBridgeDesign.sectionLabel(this, getString(R.string.duo_experimental_section)), gap = 2)
        val nativeOn = DuoScreenStore.experimentalNativeInput(this)
        body.stack(experimentalRow(R.string.duo_experimental_native_title, nativeInputStatus()) {
            DuoScreenStore.setExperimentalNativeInput(this, !nativeOn)
            applied()
            render()
        }, gap = 8)
        val aoaOn = DuoScreenStore.experimentalAoaHid(this)
        body.stack(experimentalRow(R.string.duo_experimental_aoa_title, aoaHidStatus(aoaOn)) {
            DuoScreenStore.setExperimentalAoaHid(this, !aoaOn)
            render()
        }, gap = 14)

        // ── SESSION ──────────────────────────────────────────────────────────
        body.stack(AutoBridgeDesign.sectionLabel(this, getString(R.string.duo_screen_session_section)), gap = 2)
        body.stack(dangerCard(
            getString(R.string.duo_screen_end_session),
            getString(R.string.duo_screen_end_session_hint)
        ) { confirmEndSession() })

        AutoBridgeDesign.showPage(
            this,
            AutoBridgeDesign.page(
                context = this,
                header = AutoBridgeDesign.header(
                    context = this,
                    title = getString(R.string.duo_screen_title),
                    subtitle = getString(R.string.duo_screen_subtitle),
                    onBack = { finish() }
                ),
                body = body
            )
        )
    }

    // ── Experimental input ──────────────────────────────────────────────────

    private fun experimentalRow(title: Int, status: Int, onClick: () -> Unit): View =
        AutoBridgeDesign.contentRow(
            context = this,
            title = getString(title),
            subtitle = getString(status),
            accent = AutoBridgeDesign.ACCENT,
            badgeIcon = dev.autobridge.R.drawable.ic_browser_settings,
        ) { onClick() }

    private fun nativeInputStatus(): Int {
        val panes = DuoScreenStore.packages(this)
        val desktop = DuoScreenStore.desktopPanes(this)
        val status = NativeInputStatus.resolve(
            enabled = DuoScreenStore.experimentalNativeInput(this),
            hasContent = AndroidAutoInputBackend.contentProvider != null,
            gateOpen = AndroidAutoInputBackend.gate(),
            privilegedAvailable = DuoScreenOps.isAvailable,
            hasOwnPane = panes.withIndex().any { (id, app) -> app == packageName && id !in desktop },
        )
        return when (status) {
            NativeInputStatus.OFF -> R.string.duo_experimental_off
            NativeInputStatus.UNSUPPORTED_BUILD -> R.string.duo_experimental_native_unsupported
            NativeInputStatus.BLOCKED_BY_SAFETY -> R.string.duo_experimental_native_blocked
            NativeInputStatus.EXISTING_BACKEND_IN_USE -> R.string.duo_experimental_native_existing
            NativeInputStatus.NO_OWN_PANE -> R.string.duo_experimental_native_no_pane
            NativeInputStatus.ACTIVE -> R.string.duo_experimental_native_active
        }
    }

    private fun aoaHidStatus(enabled: Boolean): Int {
        if (!enabled) return R.string.duo_experimental_off
        return when (UsbRole.detect(this)) {
            UsbRole.ACCESSORY -> R.string.duo_experimental_aoa_accessory
            UsbRole.HOST -> R.string.duo_experimental_aoa_host
            UsbRole.NONE -> R.string.duo_experimental_aoa_no_host
        }
    }

    // ── Backend picker + status banner ───────────────────────────────────────

    /** Shizuku | Root, styled like the pane-count control. Switching to root asks `su` now. */
    private fun backendSegments(current: DuoScreenBackend): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        background = AutoBridgeDesign.surface(
            this@DuoScreenSettingsActivity, AutoBridgeDesign.INK, 14
        )
        val inset = dp(3)
        setPadding(inset, inset, inset, inset)
        DuoScreenBackend.entries.forEach { backend ->
            val active = backend == current
            val label = getString(
                when (backend) {
                    DuoScreenBackend.SHIZUKU -> R.string.duo_screen_backend_shizuku
                    DuoScreenBackend.ROOT -> R.string.duo_screen_backend_root
                    DuoScreenBackend.ADB -> R.string.duo_screen_backend_adb
                }
            )
            addView(
                segment(label, active, radius = 11, textSize = 14f) {
                    if (backend != current) chooseBackend(backend)
                },
                LinearLayout.LayoutParams(0, -2, 1f)
            )
        }
    }

    /**
     * One option of a segmented control: the selected one filled with the accent (its text on the
     * accent's own ink, so it reads in light mode too), the others quiet with a ripple. At least
     * 44 dp tall, the smallest target the design allows.
     */
    private fun segment(
        label: String,
        active: Boolean,
        radius: Int,
        textSize: Float,
        idleFill: Int = android.graphics.Color.TRANSPARENT,
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        this.textSize = textSize
        gravity = Gravity.CENTER
        maxLines = 1
        minHeight = dp(44)
        contentDescription = if (active) "$label, selected" else label
        isSelected = active
        setTextColor(if (active) ThemeHolder.palette.onAccent else AutoBridgeDesign.TEXT_MUTED)
        if (active) typeface = AppFonts.bold()
        background = if (active) {
            AutoBridgeDesign.surface(this@DuoScreenSettingsActivity, AutoBridgeDesign.ACCENT, radius, AutoBridgeDesign.ACCENT)
        } else {
            AutoBridgeDesign.tappable(this@DuoScreenSettingsActivity, idleFill, radius, AutoBridgeDesign.ACCENT, android.graphics.Color.TRANSPARENT)
        }
        setPadding(dp(12), dp(8), dp(12), dp(8))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun chooseBackend(backend: DuoScreenBackend) {
        if (backend == DuoScreenBackend.ADB) {
            // Stored as the choice, then connected the same way the Connect button does, so a
            // missing pairing or Wireless debugging is explained rather than just "failed".
            dev.autobridge.duoscreen.layout.DuoScreenStore.setBackend(this, backend)
            DuoScreenOps.load(this)
            dev.autobridge.duoscreen.system.DuoScreenRootOps.stop()
            connectAdb()
            render()
            return
        }
        DuoScreenOps.choose(this, backend) { ready -> onBackendResult(backend, ready) }
        render()
    }

    /**
     * Connects the ADB backend. Not paired yet: starts pairing (notification to type the code in,
     * and Developer options opened). Wireless debugging off or not on Wi-Fi: says so and opens
     * Developer options to turn it on.
     */
    private fun connectAdb() {
        Toast.makeText(this, R.string.duo_screen_adb_connecting, Toast.LENGTH_SHORT).show()
        dev.autobridge.duoscreen.system.DuoScreenAdbOps.startAsync(this) { result ->
            if (isDestroyed) return@startAsync
            when (result) {
                dev.autobridge.duoscreen.system.DuoScreenAdbOps.Result.READY ->
                    onBackendResult(DuoScreenBackend.ADB, true)
                dev.autobridge.duoscreen.system.DuoScreenAdbOps.Result.NEEDS_PAIRING -> {
                    Toast.makeText(this, R.string.duo_screen_adb_needs_pairing, Toast.LENGTH_LONG).show()
                    dev.autobridge.duoscreen.system.DuoScreenAdbPairing.begin(this)
                }
                dev.autobridge.duoscreen.system.DuoScreenAdbOps.Result.WIRELESS_DEBUGGING_OFF -> {
                    Toast.makeText(this, R.string.duo_screen_adb_off, Toast.LENGTH_LONG).show()
                    runCatching {
                        startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                    }
                }
                dev.autobridge.duoscreen.system.DuoScreenAdbOps.Result.FAILED -> Toast.makeText(
                    this,
                    getString(
                        R.string.duo_screen_adb_failed,
                        dev.autobridge.duoscreen.system.DuoScreenAdbOps.lastError.orEmpty(),
                    ),
                    Toast.LENGTH_LONG,
                ).show()
            }
            render()
        }
    }

    /** Fills a running session's empty panes, or says why root did not come up. */
    private fun onBackendResult(backend: DuoScreenBackend, ready: Boolean) {
        if (isDestroyed) return
        if (ready) {
            DuoScreenHost.onBackendReady()
        } else if (backend == DuoScreenBackend.ROOT) {
            Toast.makeText(this, R.string.duo_screen_root_failed, Toast.LENGTH_LONG).show()
        }
        render()
    }

    private fun backendBanner(backend: DuoScreenBackend): View = when (backend) {
        DuoScreenBackend.SHIZUKU -> shizukuBanner()
        DuoScreenBackend.ROOT -> statusBanner(
            ready = DuoScreenRootOps.isAvailable,
            readyTitle = R.string.duo_screen_root_ready,
            missingTitle = R.string.duo_screen_root_missing,
            hint = R.string.duo_screen_root_hint,
        ) {
            DuoScreenRootOps.startAsync(this) { ready -> onBackendResult(DuoScreenBackend.ROOT, ready) }
        }
        DuoScreenBackend.ADB -> statusBanner(
            ready = dev.autobridge.duoscreen.system.DuoScreenAdbOps.isAvailable,
            readyTitle = R.string.duo_screen_adb_ready,
            missingTitle = R.string.duo_screen_adb_missing,
            hint = R.string.duo_screen_adb_hint,
            action = R.string.duo_screen_adb_connect,
        ) { connectAdb() }
    }

    /**
     * Shizuku's banner says the one step that is missing, with the button that does it: install
     * it, open it to press Start (it stops at every reboot), or allow AutoBridge in it. Coming
     * back from Shizuku lands in [onResume], which redraws this for the new state.
     */
    private fun shizukuBanner(): View = when (ShizukuGrant.state(this)) {
        ShizukuGrant.State.READY -> statusBanner(
            ready = true,
            readyTitle = R.string.duo_screen_shizuku_ready,
            missingTitle = R.string.duo_screen_shizuku_ready,
            hint = R.string.duo_screen_shizuku_hint,
        ) {}
        ShizukuGrant.State.NOT_INSTALLED -> statusBanner(
            ready = false,
            readyTitle = R.string.duo_screen_shizuku_ready,
            missingTitle = R.string.duo_screen_shizuku_not_installed,
            hint = R.string.duo_screen_shizuku_not_installed_hint,
            action = R.string.duo_screen_shizuku_install,
        ) { openShizuku(ShizukuGrant::openInstallPage) }
        ShizukuGrant.State.NOT_RUNNING -> statusBanner(
            ready = false,
            readyTitle = R.string.duo_screen_shizuku_ready,
            missingTitle = R.string.duo_screen_shizuku_not_running,
            hint = R.string.duo_screen_shizuku_not_running_hint,
            action = R.string.duo_screen_shizuku_open,
        ) { openShizuku(ShizukuGrant::openApp) }
        ShizukuGrant.State.NOT_GRANTED -> statusBanner(
            ready = false,
            readyTitle = R.string.duo_screen_shizuku_ready,
            missingTitle = R.string.duo_screen_shizuku_not_granted,
            hint = R.string.duo_screen_shizuku_hint,
        ) {
            ShizukuInputBackend.requestPermission()
            render()
        }
    }

    private fun openShizuku(open: (Context) -> Boolean) {
        if (!open(this)) Toast.makeText(this, R.string.duo_screen_shizuku_open_failed, Toast.LENGTH_LONG).show()
    }

    /**
     * A single card with an amber (or green) circle icon, the status title + hint text, and an
     * accent-filled [action] pill ("Grant" unless told otherwise) when it is not yet ready.
     */
    private fun statusBanner(
        ready: Boolean,
        readyTitle: Int,
        missingTitle: Int,
        hint: Int,
        action: Int = R.string.duo_screen_shizuku_grant,
        onGrant: () -> Unit,
    ): View {
        val bannerAccent = if (ready) ThemeHolder.palette.good else ThemeHolder.palette.warn
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = AutoBridgeDesign.surface(
                this@DuoScreenSettingsActivity,
                AutoBridgeDesign.tint(bannerAccent, 0.08f), 20,
                AutoBridgeDesign.tint(bannerAccent, 0.25f)
            )
            setPadding(dp(12), dp(12), dp(14), dp(12))

            // Circle icon: "!" or "✓"
            addView(FrameLayout(this@DuoScreenSettingsActivity).apply {
                background = AutoBridgeDesign.surface(
                    this@DuoScreenSettingsActivity,
                    AutoBridgeDesign.tint(bannerAccent, 0.22f), 20,
                    bannerAccent
                )
                addView(dev.autobridge.ui.GlyphIcons.IconTextView(this@DuoScreenSettingsActivity).apply {
                    text = if (ready) "✓" else "!"
                    textSize = 18f
                    gravity = Gravity.CENTER
                    setTextColor(bannerAccent)
                    typeface = AppFonts.bold()
                }, FrameLayout.LayoutParams(-1, -1))
            }, LinearLayout.LayoutParams(dp(40), dp(40)))

            // Title + subtitle
            val text = LinearLayout(this@DuoScreenSettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(8), 0)
            }
            text.addView(TextView(this@DuoScreenSettingsActivity).apply {
                this.text = getString(if (ready) readyTitle else missingTitle)
                textSize = 14f
                setTextColor(AutoBridgeDesign.TEXT)
                typeface = AppFonts.medium()
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            text.addView(TextView(this@DuoScreenSettingsActivity).apply {
                this.text = getString(hint)
                textSize = 13f
                setTextColor(AutoBridgeDesign.TEXT_MUTED)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            })
            addView(text, LinearLayout.LayoutParams(0, -2, 1f))

            // Grant button — only when the backend is not ready
            if (!ready) {
                addView(TextView(this@DuoScreenSettingsActivity).apply {
                    this.text = getString(action)
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setTextColor(ThemeHolder.palette.onAccent)
                    typeface = AppFonts.bold()
                    isClickable = true
                    isFocusable = true
                    minHeight = dp(44)
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    background = AutoBridgeDesign.tappable(
                        this@DuoScreenSettingsActivity,
                        AutoBridgeDesign.ACCENT, 14,
                        AutoBridgeDesign.ACCENT,
                        stroke = AutoBridgeDesign.ACCENT
                    )
                    setOnClickListener { onGrant() }
                }, LinearLayout.LayoutParams(-2, -2))
            }
        }
    }

    // ── Pane row ──────────────────────────────────────────────────────────────

    /**
     * The accent each pane's badge carries (design 08: green, red, blue), by pane index, darkened on
     * a light page so the tile's hint stays readable.
     */
    private fun paneAccent(index: Int): Int = when (index) {
        0 -> ScreenAppearance.readable(AutoBridgeDesign.ACCENT_ONLINE)
        1 -> ScreenAppearance.readable(dev.autobridge.design.DesignTokens.Phone.ACCENT_FAVORITE)
        else -> AutoBridgeDesign.ACCENT
    }

    // ── Car screen preview ───────────────────────────────────────────────────

    /**
     * A small model of the car screen: [paneCount] tiles placed by [DuoScreenPreset.rects] on a
     * 16:9 surface, each tinted with its pane accent and naming its app. The rects are only known
     * once the frame has a width, so the tiles are positioned from a layout listener.
     */
    private fun layoutPreview(preset: DuoScreenPreset, paneCount: Int, packages: List<String?>): View {
        val frame = FrameLayout(this).apply {
            background = AutoBridgeDesign.surface(
                this@DuoScreenSettingsActivity, AutoBridgeDesign.SURFACE_RAISED, 20, AutoBridgeDesign.HAIRLINE
            )
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val tiles = List(paneCount) { index -> previewTile(index, packages.getOrNull(index)) }
        tiles.forEach { frame.addView(it, FrameLayout.LayoutParams(0, 0)) }
        var placedWidth = -1
        frame.addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
            val width = right - left - view.paddingLeft - view.paddingRight
            val height = bottom - top - view.paddingTop - view.paddingBottom
            if (width <= 0 || height <= 0 || width == placedWidth) return@addOnLayoutChangeListener
            placedWidth = width
            val gap = dp(3)
            val rects = preset.rects(paneCount, DuoScreenLayout.Bounds(width, height))
            view.post {
                rects.forEachIndexed { index, rect ->
                    tiles.getOrNull(index)?.layoutParams = FrameLayout.LayoutParams(
                        (rect.width - 2 * gap).coerceAtLeast(1),
                        (rect.height - 2 * gap).coerceAtLeast(1)
                    ).apply {
                        leftMargin = rect.left + gap
                        topMargin = rect.top + gap
                    }
                }
                // Picture-in-picture tiles sit over pane 1: keep the later panes on top.
                tiles.drop(1).forEach { it.bringToFront() }
            }
        }
        return frame
    }

    private fun previewTile(index: Int, chosen: String?): View {
        val accent = paneAccent(index)
        val paneTitle = getString(R.string.duo_screen_pane_label, index + 1)
        val appName = chosen?.let { paneLabel(it, desktop = index in DuoScreenStore.desktopPanes(this)) }
            ?: getString(R.string.duo_screen_pane_empty)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = AutoBridgeDesign.tappable(
                this@DuoScreenSettingsActivity,
                AutoBridgeDesign.tint(accent, 0.16f), 12,
                accent, stroke = AutoBridgeDesign.tint(accent, 0.35f)
            )
            isClickable = true
            isFocusable = true
            contentDescription = "$paneTitle, $appName"
            setOnClickListener { pickAppFor(index) }
            addView(TextView(this@DuoScreenSettingsActivity).apply {
                text = appName
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(AutoBridgeDesign.TEXT)
                typeface = AppFonts.bold()
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            // An app that blocks its picture says so on its tile, where the black pane will be.
            val blocked = DuoScreenProtectedApps.isProtected(chosen)
            addView(TextView(this@DuoScreenSettingsActivity).apply {
                text = if (blocked) "⚠ " + getString(R.string.duo_protected_badge)
                else getString(R.string.duo_screen_preview_tap_hint, paneTitle)
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(if (blocked) ThemeHolder.palette.warn else accent)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
    }

    // ── Pane count segmented control ─────────────────────────────────────────

    private fun paneCountSegments(current: Int): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        background = AutoBridgeDesign.surface(
            this@DuoScreenSettingsActivity, AutoBridgeDesign.INK, 14
        )
        val inset = dp(3)
        setPadding(inset, inset, inset, inset)
        for (count in DuoScreenStore.MIN_PANES..DuoScreenStore.MAX_PANES) {
            val active = count == current
            addView(
                segment(count.toString(), active, radius = 11, textSize = 14f) {
                    if (count != current) {
                        DuoScreenStore.setPaneCount(this@DuoScreenSettingsActivity, count)
                        applied()
                        render()
                    }
                }.apply { minWidth = dp(52) },
                LinearLayout.LayoutParams(-2, -2)
            )
        }
    }

    // ── Layout card (preset chips + content-size chips) ──────────────────────

    /**
     * A single card containing: "Layout preset" label + 5 mini-diagram chips, then a hairline,
     * then "Content size in a pane" label + hint + 4 percentage chips.
     */
    private fun layoutCard(paneCount: Int, selectedPreset: DuoScreenPreset, selectedScale: Int): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = AutoBridgeDesign.surface(this@DuoScreenSettingsActivity, AutoBridgeDesign.SURFACE, 20)
            clipToOutline = true
            setPadding(dp(14), dp(14), dp(14), dp(14))

            // Number of panes: 2/3 segmented control, title on the left.
            addView(LinearLayout(this@DuoScreenSettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(this@DuoScreenSettingsActivity).apply {
                    text = getString(R.string.duo_screen_pane_count)
                    textSize = 15f
                    setTextColor(AutoBridgeDesign.TEXT)
                    typeface = AppFonts.medium()
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(paneCountSegments(paneCount), LinearLayout.LayoutParams(-2, -2))
            }, LinearLayout.LayoutParams(-1, -2))

            addView(View(this@DuoScreenSettingsActivity).apply {
                setBackgroundColor(AutoBridgeDesign.HAIRLINE)
            }, LinearLayout.LayoutParams(-1, maxOf(1, dp(1) / 2)).apply {
                topMargin = dp(14)
                bottomMargin = dp(14)
            })

            // Preset label
            addView(TextView(this@DuoScreenSettingsActivity).apply {
                text = getString(R.string.duo_screen_preset)
                textSize = 15f
                setTextColor(AutoBridgeDesign.TEXT)
                typeface = AppFonts.medium()
            }, LinearLayout.LayoutParams(-1, -2))

            // 5 preset mini-diagram chips in a row
            addView(presetChipRow(paneCount, selectedPreset), LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(10)
            })

            // Hairline divider
            addView(View(this@DuoScreenSettingsActivity).apply {
                setBackgroundColor(AutoBridgeDesign.HAIRLINE)
            }, LinearLayout.LayoutParams(-1, maxOf(1, dp(1) / 2)).apply {
                topMargin = dp(14)
                bottomMargin = dp(14)
            })

            // Content size label + hint
            addView(TextView(this@DuoScreenSettingsActivity).apply {
                text = getString(R.string.duo_screen_content_scale)
                textSize = 15f
                setTextColor(AutoBridgeDesign.TEXT)
                typeface = AppFonts.medium()
            }, LinearLayout.LayoutParams(-1, -2))

            addView(TextView(this@DuoScreenSettingsActivity).apply {
                text = getString(R.string.duo_screen_content_scale_hint)
                textSize = 13f
                setTextColor(AutoBridgeDesign.TEXT_MUTED)
                maxLines = 2
                setPadding(0, dp(2), 0, 0)
            }, LinearLayout.LayoutParams(-1, -2))

            // Content scale chip row
            addView(contentScaleChipRow(selectedScale), LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(10)
            })
        }
    }

    /** The preset mini-diagram chips, three to a row so their names fit, drawn for [paneCount]. */
    private fun presetChipRow(paneCount: Int, selected: DuoScreenPreset): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val chips = DuoScreenPreset.entries.map { presetChip(paneCount, it, it == selected) }
        AutoBridgeDesign.grid(this@DuoScreenSettingsActivity, chips, columns = 3).forEachIndexed { index, row ->
            addView(row, LinearLayout.LayoutParams(-1, -2).apply { if (index > 0) topMargin = dp(8) })
        }
    }

    /** One preset chip: a mini-diagram + label. Active uses accent border, inactive uses hairline. */
    private fun presetChip(paneCount: Int, preset: DuoScreenPreset, active: Boolean): View {
        val chipAccent = if (active) AutoBridgeDesign.ACCENT else AutoBridgeDesign.HAIRLINE
        val bgFill = if (active) AutoBridgeDesign.tint(AutoBridgeDesign.ACCENT, 0.12f) else AutoBridgeDesign.SURFACE_RAISED
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = AutoBridgeDesign.tappable(this@DuoScreenSettingsActivity, bgFill, 14, AutoBridgeDesign.ACCENT, chipAccent)
            isClickable = true
            isFocusable = true
            isSelected = active
            contentDescription = preset.label(this@DuoScreenSettingsActivity)
            setPadding(dp(6), dp(8), dp(6), dp(6))
            setOnClickListener {
                DuoScreenStore.setPreset(this@DuoScreenSettingsActivity, preset)
                applied()
                render()
            }

            // Mini diagram
            addView(miniPresetDiagram(paneCount, preset, active), LinearLayout.LayoutParams(dp(40), dp(28)))

            // Label
            addView(TextView(this@DuoScreenSettingsActivity).apply {
                text = preset.label(this@DuoScreenSettingsActivity)
                textSize = 13f
                gravity = Gravity.CENTER
                maxLines = 2
                setTextColor(if (active) AutoBridgeDesign.ACCENT else AutoBridgeDesign.TEXT_MUTED)
                setPadding(0, dp(4), 0, 0)
            }, LinearLayout.LayoutParams(-1, -2))
        }
    }

    /**
     * A small model of the preset's pane arrangement, positioned from the same geometry the car
     * surface uses: [DuoScreenPreset.rects] for the selected [paneCount], so the diagram shows two
     * or three tiles to match. Active tiles use ACCENT fill; inactive use SURFACE_RAISED with a
     * HAIRLINE stroke. For picture-in-picture the floating tiles (rect index ≥ 1) keep the
     * tinted/hairline accent fill and are drawn over pane 0.
     *
     * The rects are only known once the diagram has a measured size, so each tile is placed from a
     * layout listener, mirroring [layoutPreview].
     */
    private fun miniPresetDiagram(paneCount: Int, preset: DuoScreenPreset, active: Boolean): View {
        val rectFill = if (active) AutoBridgeDesign.ACCENT else AutoBridgeDesign.SURFACE_RAISED
        val rectStroke = if (active) AutoBridgeDesign.ACCENT else AutoBridgeDesign.HAIRLINE
        val pipFill = if (active) AutoBridgeDesign.tint(AutoBridgeDesign.ACCENT, 0.6f) else AutoBridgeDesign.HAIRLINE
        val gap = dp(2)
        val frame = FrameLayout(this)
        val tiles = List(paneCount) { index ->
            val isPip = preset == DuoScreenPreset.PICTURE_IN_PICTURE && index >= 1
            val radius = if (isPip) 3 else 4
            View(this).apply {
                background = AutoBridgeDesign.surface(
                    this@DuoScreenSettingsActivity,
                    if (isPip) pipFill else rectFill,
                    radius,
                    rectStroke
                )
            }
        }
        tiles.forEach { frame.addView(it, FrameLayout.LayoutParams(0, 0)) }
        var placedWidth = -1
        frame.addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
            val width = right - left - view.paddingLeft - view.paddingRight
            val height = bottom - top - view.paddingTop - view.paddingBottom
            if (width <= 0 || height <= 0 || width == placedWidth) return@addOnLayoutChangeListener
            placedWidth = width
            val rects = preset.rects(paneCount, DuoScreenLayout.Bounds(width, height))
            view.post {
                rects.forEachIndexed { index, rect ->
                    tiles.getOrNull(index)?.layoutParams = FrameLayout.LayoutParams(
                        (rect.width - 2 * gap).coerceAtLeast(1),
                        (rect.height - 2 * gap).coerceAtLeast(1)
                    ).apply {
                        leftMargin = rect.left + gap
                        topMargin = rect.top + gap
                    }
                }
                // Picture-in-picture tiles sit over pane 0: keep the later panes on top.
                tiles.drop(1).forEach { it.bringToFront() }
            }
        }
        return frame
    }

    /** A row of 4 content-scale percentage chips. */
    private fun contentScaleChipRow(selected: Int): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        DuoScreenStore.CONTENT_SCALES.forEachIndexed { index, scale ->
            val active = scale == selected
            addView(
                segment(
                    getString(R.string.duo_screen_content_scale_value, scale), active,
                    radius = 14, textSize = 13f, idleFill = AutoBridgeDesign.SURFACE_RAISED
                ) {
                    DuoScreenStore.setContentScale(this@DuoScreenSettingsActivity, scale)
                    applied()
                    render()
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (index > 0) marginStart = dp(6)
                }
            )
        }
    }

    // ── Reset arrangement card ────────────────────────────────────────────────

    /** A standalone rounded card: "Reset arrangement" over its hint, no icon badge, chevron. */
    private fun resetArrangementCard(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        background = AutoBridgeDesign.tappable(
            this@DuoScreenSettingsActivity, AutoBridgeDesign.SURFACE, 20, AutoBridgeDesign.ACCENT
        )
        isClickable = true
        isFocusable = true
        contentDescription = getString(R.string.duo_screen_reset_layout)
        setPadding(dp(16), dp(12), dp(12), dp(12))
        setOnClickListener {
            DuoScreenStore.resetLayout(this@DuoScreenSettingsActivity)
            DuoScreenHost.onLayoutReset()
            Toast.makeText(this@DuoScreenSettingsActivity, R.string.duo_screen_reset_done, Toast.LENGTH_SHORT).show()
            render()
        }
        addView(LinearLayout(this@DuoScreenSettingsActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@DuoScreenSettingsActivity).apply {
                text = getString(R.string.duo_screen_reset_layout)
                textSize = 15f
                setTextColor(AutoBridgeDesign.TEXT)
                typeface = AppFonts.medium()
            })
            addView(TextView(this@DuoScreenSettingsActivity).apply {
                text = getString(R.string.duo_screen_reset_layout_hint)
                textSize = 13f
                setTextColor(AutoBridgeDesign.TEXT_MUTED)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(dev.autobridge.ui.GlyphIcons.IconTextView(this@DuoScreenSettingsActivity).apply {
            text = "›"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(AutoBridgeDesign.TEXT_MUTED)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(24), -2))
    }

    // ── Danger card for ending the session ───────────────────────────────────

    /** A danger-tinted card with red title and subtitle for the End session action. */
    private fun dangerCard(title: String, caption: String, onClick: () -> Unit): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = AutoBridgeDesign.tappable(
                this@DuoScreenSettingsActivity,
                AutoBridgeDesign.tint(AutoBridgeDesign.DANGER, 0.08f), 20,
                AutoBridgeDesign.DANGER,
                stroke = AutoBridgeDesign.tint(AutoBridgeDesign.DANGER, 0.35f)
            )
            isClickable = true
            isFocusable = true
            contentDescription = title
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setOnClickListener { onClick() }
            addView(TextView(this@DuoScreenSettingsActivity).apply {
                text = title
                textSize = 16f
                setTextColor(AutoBridgeDesign.DANGER)
                typeface = AppFonts.bold()
            })
            addView(TextView(this@DuoScreenSettingsActivity).apply {
                text = caption
                textSize = 13f
                setTextColor(AutoBridgeDesign.tint(AutoBridgeDesign.DANGER, 0.75f))
                setPadding(0, dp(3), 0, 0)
            })
        }

    /**
     * Confirms before tearing the session down: the hint text already says what closes (every
     * pane and the apps running in them), so the dialog reuses it rather than writing it twice.
     */
    private fun confirmEndSession() {
        AlertDialog.Builder(this, ScreenAppearance.dialogTheme())
            .setTitle(R.string.duo_screen_end_session_confirm_title)
            .setMessage(R.string.duo_screen_end_session_hint)
            .setNegativeButton(R.string.duo_screen_cancel, null)
            .setPositiveButton(R.string.duo_screen_end_session_confirm_action) { _, _ ->
                val ended = DuoScreenHost.release()
                Toast.makeText(
                    this,
                    if (ended) R.string.duo_screen_end_done else R.string.duo_screen_end_none,
                    Toast.LENGTH_SHORT
                ).show()
                render()
            }
            .show()
    }

    /**
     * The shortcut: two panes, stacked 60/40, Google Maps in the top one and a music app in the
     * bottom one. The music app already in the second pane is kept; failing that, the first of the
     * usual music apps that is installed; failing that, the picker opens for it. Maps is not
     * optional: without it the arrangement means nothing, so the phone says so and changes nothing.
     */
    private fun applyMapsAndMusic() {
        if (!launchable(MAPS_PACKAGE)) {
            Toast.makeText(this, R.string.duo_screen_maps_missing, Toast.LENGTH_LONG).show()
            return
        }
        DuoScreenStore.setPaneCount(this, 2)
        DuoScreenStore.setPackage(this, 0, MAPS_PACKAGE)
        val kept = DuoScreenStore.packages(this).getOrNull(1)?.takeIf { it != MAPS_PACKAGE && launchable(it) }
        val music = kept ?: MUSIC_APPS.firstOrNull { launchable(it) }
        if (music != null) DuoScreenStore.setPackage(this, 1, music)
        // Last, because choosing a preset drops any hand-made arrangement, which is wanted here.
        DuoScreenStore.setPreset(this, DuoScreenPreset.STACKED_60_40)
        applied()
        render()
        if (music == null) {
            Toast.makeText(this, R.string.duo_screen_pick_music, Toast.LENGTH_LONG).show()
            pickAppFor(1)
        }
    }

    private fun launchable(packageName: String): Boolean = packageManager.getLaunchIntentForPackage(packageName) != null

    /**
     * Hands the change to a running session and says which way it went. Called after every write,
     * because "I changed it and nothing happened" is the same screen either way otherwise.
     */
    private fun applied() {
        val live = DuoScreenHost.onSettingsChanged()
        Toast.makeText(
            this,
            if (live) R.string.duo_screen_applied_now else R.string.duo_screen_applied_next,
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * A grid of icon + name, not a single-column list: a phone has a hundred launchable apps, and
     * finding one of them in a dialog list means scrolling past ninety others reading text. The
     * icon is what the user recognises, and four to a row puts most of the grid on one screen.
     *
     * Launchable apps only, by label. Needs QUERY_ALL_PACKAGES (declared in this flavor's manifest):
     * picking an arbitrary app to run in a pane is the whole feature, and this build never goes to
     * Play, where that permission would have to be justified.
     */
    private fun pickAppFor(paneId: Int) {
        val items = pickerItems()
        val sheet = BottomSheet(this, getString(R.string.duo_screen_pick_app), getString(R.string.duo_screen_pick_app_why))
        val grid = GridView(this).apply {
            // AUTO_FIT with a cell width rather than a fixed column count: the same sheet opens on
            // a phone in portrait and on a 11" tablet, and the cell is the size that has to stay
            // tappable.
            numColumns = GridView.AUTO_FIT
            columnWidth = dp(80)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            // Padding, and clipped to it: the sheet cuts the grid off at its own height, and
            // without the clip the last row scrolls flush into that edge with its second label
            // line sliced in half.
            setPadding(dp(12), 0, dp(12), dp(12))
            adapter = PaneAppAdapter(this@DuoScreenSettingsActivity, items)
        }
        grid.setOnItemClickListener { _, _, position, _ ->
            val chosen = items[position].packageName
            sheet.dismiss()
            if (DuoScreenProtectedApps.isProtected(chosen)) {
                confirmProtectedApp(paneId, chosen!!, items[position].label)
            } else {
                choosePaneApp(paneId, chosen, items[position].desktop)
            }
        }
        sheet.show(grid)
    }

    private fun choosePaneApp(paneId: Int, packageName: String?, desktop: Boolean = false) {
        DuoScreenStore.setPackage(this, paneId, packageName)
        // Our own app is either browser; setPackage has already cleared the flag for any other app.
        if (packageName == this.packageName) DuoScreenStore.setDesktop(this, paneId, desktop)
        applied()
        render()
    }

    /**
     * Netflix and the like keep their picture off any screen but the phone's, so a pane shows
     * them black. Said before they go in, with the choice to pick something else.
     */
    private fun confirmProtectedApp(paneId: Int, packageName: String, label: String) {
        AlertDialog.Builder(this, ScreenAppearance.dialogTheme())
            .setTitle(getString(R.string.duo_protected_title, label))
            .setMessage(getString(R.string.duo_protected_message, label))
            .setPositiveButton(R.string.duo_protected_use_anyway) { _, _ -> choosePaneApp(paneId, packageName) }
            .setNegativeButton(R.string.duo_protected_pick_other) { _, _ -> pickAppFor(paneId) }
            .show()
    }

    /**
     * One cell of the picker. A null [packageName] is the "leave this pane empty" cell; [desktop]
     * is AutoBridge's desktop browser rather than its built-in one.
     */
    private data class PaneApp(val label: String, val packageName: String?, val desktop: Boolean = false)

    private fun pickerItems(): List<PaneApp> {
        val launchable = packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            0
        )
            .mapNotNull { it.activityInfo?.packageName }
            .distinct()
            .sortedBy { paneLabel(it).lowercase() }
        // "Leave empty" stays first, where the list had it: it is the one cell that is not an app,
        // and a driver looking for it should not have to hunt through the icons.
        // The desktop browser has no launcher icon of its own, so the app list cannot show it: it
        // gets its own cell, next to "Leave empty", when Chrome or Brave is installed.
        val desktop = if (DuoScreenSelfPane.desktopAvailable()) {
            listOf(PaneApp(paneLabel(packageName, desktop = true), packageName, desktop = true))
        } else {
            emptyList()
        }
        return listOf(PaneApp(getString(R.string.duo_screen_clear_app), null)) + desktop +
            launchable.map { PaneApp(paneLabel(it), it) }
    }

    /**
     * Cells for the picker grid.
     *
     * Icons load as a cell scrolls into view and are kept after that: a hundred
     * [android.content.pm.PackageManager.getApplicationIcon] calls before the sheet can appear is
     * a pause the user sees, while the grid itself only ever shows a dozen at a time.
     */
    private inner class PaneAppAdapter(
        private val themed: Context,
        private val items: List<PaneApp>,
    ) : BaseAdapter() {
        private val icons = HashMap<String, Drawable>()

        override fun getCount(): Int = items.size

        override fun getItem(position: Int): Any = items[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val cell = convertView as? LinearLayout ?: newCell()
            val item = items[position]
            val icon = item.packageName?.let(::iconFor)
            (cell.getChildAt(0) as ImageView).apply {
                setImageDrawable(icon ?: themed.getDrawable(CLEAR_ICON))
                // The stand-in is a plain white glyph, invisible on a light sheet; app icons keep their colours.
                if (icon == null) setColorFilter(AutoBridgeDesign.TEXT_MUTED) else clearColorFilter()
            }
            (cell.getChildAt(1) as TextView).text = item.label
            return cell
        }

        private fun newCell(): LinearLayout = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(12), dp(4), dp(12))
            addView(ImageView(themed), LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(
                TextView(themed).apply {
                    textSize = 13f
                    gravity = Gravity.CENTER_HORIZONTAL
                    // Two lines, because a lot of app names do not fit in one at this width and a
                    // name cut to "Google Pl..." is no better than no name.
                    // Always two lines tall: the grid sizes itself from its first cell.
                    minLines = 2
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(AutoBridgeDesign.TEXT)
                    setPadding(0, dp(6), 0, 0)
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        /** An app uninstalled between opening this sheet and scrolling to it has no icon. */
        private fun iconFor(packageName: String): Drawable? = icons[packageName]
            ?: runCatching { packageManager.getApplicationIcon(packageName) }.getOrNull()
                ?.also { icons[packageName] = it }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * What a pane running [packageName] is called. Our own entry says which screen it opens: a
     * pane runs AutoBridge's car browser, not the phone home the app's icon stands for (see
     * [DuoScreenSelfPane]).
     */
    private fun paneLabel(packageName: String, desktop: Boolean = false): String =
        if (DuoScreenSelfPane.isSelf(packageName, this.packageName)) {
            getString(if (desktop) R.string.duo_screen_desktop_pane else R.string.duo_screen_self_pane)
        } else {
            appLabel(packageName)
        }

    private fun appLabel(packageName: String): String = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
    }.getOrDefault(packageName)
}
