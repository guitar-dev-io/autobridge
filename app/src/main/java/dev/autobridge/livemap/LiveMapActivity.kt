package dev.autobridge.livemap

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.i18n.AppLocale
import dev.autobridge.library.HomeSection
import dev.autobridge.settings.AppearanceStore
import dev.autobridge.settings.ScreenAppearance
import dev.autobridge.ui.AppearanceContext
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import dev.autobridge.ui.AutoBridgeDesign.stack
import dev.autobridge.ui.SystemBack
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The live map's page on the phone: the switch, the state, the system's own consent dialog, a way
 * into Google Maps, and a preview. The preview has a picture only while the map is really on
 * screen beside this page (split screen, picture-in-picture); full screen, this page hides it.
 */
class LiveMapActivity : Activity() {
    companion object {
        private const val EXTRA_ASK = "ask"
        private const val REQUEST_CAPTURE = 1

        fun intent(context: Context, ask: Boolean = false): Intent =
            Intent(context, LiveMapActivity::class.java).putExtra(EXTRA_ASK, ask)
    }

    private val accent: Int get() = ScreenAppearance.readable(HomeSection.MIRROR.accent)
    private val scope = MainScope()
    private var watch: Job? = null
    private var preview: Preview? = null
    private var fullscreen = false
    private var releaseBack: () -> Unit = {}

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppearanceStore.refreshPalette(this)
        ScreenAppearance.applyWindow(this)
        releaseBack = SystemBack.register(this) { goBack() }
        if (savedInstanceState == null) askIfRequested(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        askIfRequested(intent)
    }

    private fun askIfRequested(intent: Intent) {
        if (!intent.getBooleanExtra(EXTRA_ASK, false)) return
        intent.removeExtra(EXTRA_ASK)
        requestCapture()
    }

    override fun onStart() {
        super.onStart()
        // A resting picture changes nothing here, and rebuilding the preview would wake it again.
        watch = scope.launch {
            LiveMapSession.status.map { it.copy(still = false) }.distinctUntilChanged().collect { render() }
        }
    }

    override fun onStop() {
        watch?.cancel()
        dropPreview()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        releaseBack()
        super.onDestroy()
    }


    /** Every start asks again: Android gives one capture per consent and none may be reused. */
    private fun requestCapture() {
        if (!LiveMapFeature.isSupported) return
        val manager = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice()), REQUEST_CAPTURE
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE || resultCode != RESULT_OK || data == null) return
        LiveMapFeature.setEnabled(this, true)
        LiveMapService.start(this, resultCode, data)
    }

    private fun openMaps() {
        val maps = packageManager.getLaunchIntentForPackage(LiveMapFeature.MAPS_PACKAGE)
        if (maps == null) Toast.makeText(this, R.string.live_map_maps_missing, Toast.LENGTH_LONG).show()
        else startActivity(maps.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun showFullscreen(on: Boolean) {
        fullscreen = on
        render()
    }

    private fun goBack() = if (fullscreen) showFullscreen(false) else SystemBack.finishFromBack(this)

    /** Android 14; later versions come through [SystemBack]. */
    @Suppress("GestureBackNavigation", "OVERRIDE_DEPRECATION", "MissingSuperCall")
    override fun onBackPressed() = goBack()

    private fun render() {
        dropPreview()
        val status = LiveMapSession.status.value
        if (!status.isLive) fullscreen = false
        if (fullscreen) return renderFullscreen()

        val supported = LiveMapFeature.isSupported
        val enabled = LiveMapFeature.isEnabled(this)
        val body = AutoBridgeDesign.body(this)
        body.stack(
            AutoBridgeDesign.contentRow(
                context = this,
                title = getString(R.string.live_map_switch),
                subtitle = getString(if (supported) R.string.live_map_switch_text else R.string.live_map_unsupported_text),
                accent = accent,
                badgeIcon = R.drawable.ic_menu_map,
                subtitleMaxLines = 4,
                checked = enabled
            ) {
                if (!supported) return@contentRow
                LiveMapFeature.setEnabled(this, !enabled)
                if (enabled) LiveMapService.stop(this)
                render()
            },
            gap = 12
        )
        if (supported) {
            body.stack(AutoBridgeDesign.sectionLabel(this, getString(R.string.live_map_status_section)))
            body.stack(text(getString(LiveMapText.title(status)), 17f, AutoBridgeDesign.TEXT))
            body.stack(text(getString(LiveMapText.body(status)), 14f, AutoBridgeDesign.TEXT_MUTED), gap = 12)
            if (status.isLive) {
                body.stack(previewFrame(dp(220)), gap = 12)
                body.stack(AutoBridgeDesign.pill(this, getString(R.string.live_map_preview_fullscreen), accent = accent) { showFullscreen(true) })
                body.stack(AutoBridgeDesign.pill(this, getString(R.string.live_map_stop), accent = accent) { LiveMapService.stop(this) })
            } else {
                body.stack(AutoBridgeDesign.pill(this, getString(R.string.live_map_start), primary = true, accent = accent) { requestCapture() })
            }
            body.stack(AutoBridgeDesign.pill(this, getString(R.string.live_map_open_maps), accent = accent) { openMaps() }, gap = 12)
            body.stack(AutoBridgeDesign.sectionLabel(this, getString(R.string.live_map_how_section)))
            body.stack(text(getString(R.string.live_map_how_text), 14f, AutoBridgeDesign.TEXT_MUTED))
        }
        AutoBridgeDesign.showPage(
            this,
            AutoBridgeDesign.page(
                context = this,
                header = AutoBridgeDesign.header(
                    context = this,
                    title = getString(R.string.live_map_title),
                    subtitle = getString(R.string.live_map_subtitle),
                    onBack = { finish() }
                ),
                body = body
            )
        )
    }

    private fun renderFullscreen() {
        val root = previewFrame(-1)
        root.setOnClickListener { showFullscreen(false) }
        setContentView(root)
    }

    private fun text(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        setPadding(dp(6), 0, dp(6), 0)
    }

    private fun previewFrame(height: Int): FrameLayout = FrameLayout(this).apply {
        setBackgroundColor(android.graphics.Color.BLACK)
        contentDescription = getString(R.string.live_map_preview)
        val view = TextureView(context)
        addView(view, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        layoutParams = android.widget.LinearLayout.LayoutParams(-1, height)
        preview = Preview(this, view)
    }

    private fun dropPreview() {
        preview?.close()
        preview = null
    }

    /**
     * The capture drawn straight into a view of its own shape, centred in [frame]. A TextureView,
     * because it says when a new picture arrives, which [LiveMapGuard] and the status go by.
     */
    private class Preview(private val frame: FrameLayout, private val view: TextureView) :
        LiveMapSession.Output, TextureView.SurfaceTextureListener, View.OnLayoutChangeListener {
        private var surface: Surface? = null

        override val priority = LiveMapSession.PRIORITY_PHONE
        override val boxWidth get() = frame.width
        override val boxHeight get() = frame.height
        override val dpi get() = frame.resources.displayMetrics.densityDpi

        init {
            view.surfaceTextureListener = this
            frame.addOnLayoutChangeListener(this)
        }

        override fun surface(width: Int, height: Int): Surface? {
            view.surfaceTexture?.setDefaultBufferSize(width, height)
            val scale = minOf(boxWidth.toFloat() / width, boxHeight.toFloat() / height)
            val params = view.layoutParams
            val w = (width * scale).toInt().coerceAtLeast(1)
            val h = (height * scale).toInt().coerceAtLeast(1)
            if (params.width != w || params.height != h) {
                params.width = w
                params.height = h
                frame.post { view.requestLayout() }
            }
            return surface
        }

        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
            surface = Surface(texture)
            LiveMapSession.attach(this)
        }

        // The view has just given its buffer the view's own size: give it the picture's again.
        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) =
            LiveMapSession.update(this)

        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = LiveMapSession.pictureArrived()

        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
            LiveMapSession.detach(this)
            surface?.release()
            surface = null
            return true
        }

        override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
            if (surface != null && (r - l != or - ol || b - t != ob - ot)) LiveMapSession.update(this)
        }

        fun close() {
            view.surfaceTextureListener = null
            frame.removeOnLayoutChangeListener(this)
            LiveMapSession.detach(this)
            surface?.release()
            surface = null
        }
    }
}
