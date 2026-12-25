package dev.autobridge.projection.cluster

import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.autobridge.R
import dev.autobridge.aareceiver.DisplayRole
import dev.autobridge.design.ThemeHolder
import dev.autobridge.duoscreen.layout.DuoScreenLayout
import dev.autobridge.duoscreen.layout.DuoScreenLayout.Rect
import dev.autobridge.ui.AppFonts
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The navigation map Android Auto draws for an instrument cluster, live, in a view of any size.
 *
 * The decoder writes onto the texture's surface, so no frame is ever copied into a bitmap. The
 * picture is always shown whole and at its own shape with bars beside it, and nothing is drawn over
 * it while it is live: the map's logo and attribution are part of the frame and stay readable.
 *
 * The stream takes no touches, so a tap is free for [onTap] (the screens use it for full screen).
 */
class NavMapView(context: Context) : FrameLayout(context) {
    var onTap: (() -> Unit)? = null

    /** Offered on the status card when the map is not going to come by itself. */
    var onFallback: (() -> Unit)? = null

    private val role = DisplayRole.CLUSTER
    private val texture = TextureView(context)
    private var surface: Surface? = null
    private var contentWidth: Int
    private var contentHeight: Int
    private var scope: CoroutineScope? = null

    private val title = label(18f, bold = true)
    private val text = label(14f, bold = false)
    private val retry = action(R.string.cluster_retry) { ClusterLink.retry() }
    private val fallback = action(R.string.cluster_use_existing) { onFallback?.invoke() }
    private val card = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(context.dp(20), context.dp(12), context.dp(20), context.dp(12))
        addView(title)
        addView(text, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(4) })
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER
            addView(retry)
            addView(fallback, LinearLayout.LayoutParams(-2, -2).apply { marginStart = context.dp(8) })
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = context.dp(10) })
    }

    init {
        val (width, height) = ClusterLink.offeredSize(context, role)
        contentWidth = width
        contentHeight = height
        setBackgroundColor(Color.BLACK)
        contentDescription = context.getString(R.string.cluster_map_description)
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                val created = Surface(st).also { surface = it }
                ClusterLink.bind(role, created, this@NavMapView) { w, h -> post { contentSize(w, h) } }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                ClusterLink.unbind(role, this@NavMapView)
                surface?.release()
                surface = null
                return true
            }
        }
        addView(texture)
        addView(card, LayoutParams(-1, -1))
        setOnClickListener { onTap?.invoke() }
    }

    private fun contentSize(width: Int, height: Int) {
        if (width == contentWidth && height == contentHeight) return
        contentWidth = width
        contentHeight = height
        requestLayout()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val fit = fitted(right - left, bottom - top)
        if (texture.measuredWidth != fit.width || texture.measuredHeight != fit.height) measureTexture(fit)
        texture.layout(fit.left, fit.top, fit.right, fit.bottom)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        measureTexture(fitted(measuredWidth, measuredHeight))
    }

    private fun measureTexture(fit: Rect) = texture.measure(
        MeasureSpec.makeMeasureSpec(fit.width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(fit.height, MeasureSpec.EXACTLY)
    )

    private fun fitted(width: Int, height: Int) = DuoScreenLayout.aspectFit(Rect(0, 0, width, height), contentWidth, contentHeight)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scope = MainScope().also { it.launch(Dispatchers.Main.immediate) { ClusterLink.state.collect(::show) } }
    }

    override fun onDetachedFromWindow() {
        scope?.cancel()
        scope = null
        super.onDetachedFromWindow()
    }

    private fun show(state: ClusterState) {
        val status = ClusterTexts.status(context, state, role)
        // The card covers a last frame that is no longer live, so an old map never passes for the
        // current one, and is gone entirely while the picture is.
        card.visibility = if (status == null) View.GONE else View.VISIBLE
        if (status == null) return
        card.setBackgroundColor(ThemeHolder.palette.background)
        title.text = status.title
        text.text = status.body
        retry.visibility = if (state.phase == ClusterState.Phase.FAILED || state.clusterRefused) View.VISIBLE else View.GONE
        fallback.visibility = if (state.unsupported && onFallback != null) View.VISIBLE else View.GONE
    }

    private fun label(size: Float, bold: Boolean) = TextView(context).apply {
        textSize = size
        gravity = Gravity.CENTER
        setTextColor(if (bold) AutoBridgeDesign.TEXT else AutoBridgeDesign.TEXT_MUTED)
        if (bold) typeface = AppFonts.bold()
    }

    private fun action(textRes: Int, onClick: () -> Unit) = AutoBridgeDesign.pill(context, context.getString(textRes)) { onClick() }
}
