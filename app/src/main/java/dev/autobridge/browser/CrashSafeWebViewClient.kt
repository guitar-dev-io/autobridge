package dev.autobridge.browser

import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.autobridge.logging.StructuredLog

/**
 * The [WebViewClient] every WebView in the app must use.
 *
 * All WebViews in the process share one render process. When it crashes, or the system kills it for
 * memory, Android asks each of them through [onRenderProcessGone] and kills the whole app if a
 * single one — a popup probe included — does not answer true. A plain [WebViewClient] answers
 * false.
 */
open class CrashSafeWebViewClient : WebViewClient() {

    final override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        StructuredLog.w("BROWSER", "render process gone (${if (detail.didCrash()) "crashed" else "killed by system"})")
        onRendererGone(view)
        return true
    }

    /**
     * [dead] can no longer be used. The default is enough for a throwaway view; a page the user is
     * looking at overrides this to put a new WebView in its place. Load into the replacement from a
     * posted task: the other WebViews of the dead process may not have been told yet.
     */
    protected open fun onRendererGone(dead: WebView) = dead.discardAfterRendererGone()
}

/** Takes a WebView whose renderer died out of its window and destroys it. Safe to call twice. */
fun WebView.discardAfterRendererGone() {
    (parent as? ViewGroup)?.removeView(this)
    destroy()
}

/** Reloads the page, or loads [lastUrl] into a WebView that replaced a dead one and is still empty. */
fun WebView.reloadOrLoad(lastUrl: String) {
    val current = url
    if (current.isNullOrBlank() || current == "about:blank") loadUrl(lastUrl) else reload()
}
