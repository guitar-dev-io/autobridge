package dev.autobridge.projection

import android.content.Context
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.Button
import android.widget.LinearLayout
import dev.autobridge.R
import dev.autobridge.browser.BrowserDefaults
import dev.autobridge.browser.BrowserStartupStore
import dev.autobridge.browser.CarStartPage
import dev.autobridge.browser.CrashSafeWebViewClient
import dev.autobridge.browser.WebViewTimerGate
import dev.autobridge.browser.discardAfterRendererGone
import dev.autobridge.duoscreen.input.NativePaneContent

/**
 * The browser shown in a Multi-app pane under the experimental Android Auto native input: a WebView
 * in a window of this process, with Back and Home drawn above it because the car sends neither to a
 * pane. It is the car start page and browser settings, not the full [dev.autobridge.browser.BrowserActivity]
 * (no tabs, downloads or fullscreen video).
 */
class NativeBrowserPaneContent(private val context: Context) : NativePaneContent {
    private companion object {
        const val TIMER_GATE_OWNER = "duo-native-pane"
    }

    private val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var web: WebView = newWebView()

    override val view: View get() = root

    private val timerOwner = "$TIMER_GATE_OWNER-${System.identityHashCode(this)}"

    init {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(barButton(R.string.duo_native_back) { if (web.canGoBack()) web.goBack() })
            addView(barButton(R.string.duo_native_home) { web.loadUrl(home()) })
        }
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        root.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
        WebViewTimerGate.hold(timerOwner, web)
        web.loadUrl(home())
    }

    override fun reload() = web.reload()

    override fun destroy() {
        WebViewTimerGate.release(timerOwner, web)
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
    }

    private fun home(): String = BrowserStartupStore.homePage(context)
        .takeIf { it != BrowserStartupStore.START_PAGE } ?: CarStartPage.URL

    private fun barButton(label: Int, onClick: () -> Unit) = Button(context).apply {
        setText(label)
        isAllCaps = false
        // Never takes focus, so the page's text field keeps it while the car keyboard is open.
        isFocusable = false
        minHeight = (48 * resources.displayMetrics.density).toInt()
        layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        setOnClickListener { onClick() }
    }

    private fun newWebView(): WebView = WebView(context).also { created ->
        BrowserDefaults.configure(context, created)
        // No tabs here: a target="_blank" link opens in the same page instead of being dropped.
        created.settings.setSupportMultipleWindows(false)
        created.webViewClient = object : CrashSafeWebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                CarStartPage.intercept(context.applicationContext, request, desktopAvailable = false)

            // Nothing but web pages: an intent or market link has no screen to open on here.
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !isWeb(request.url)

            override fun onRendererGone(dead: WebView) {
                val at = root.indexOfChild(dead)
                dead.discardAfterRendererGone()
                if (at < 0) return
                web = newWebView()
                root.addView(web, at, LinearLayout.LayoutParams(-1, 0, 1f))
                web.post { web.loadUrl(home()) }
            }
        }
    }

    private fun isWeb(url: Uri): Boolean = url.scheme == "https" || url.scheme == "http"
}
