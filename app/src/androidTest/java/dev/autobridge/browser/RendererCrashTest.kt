package dev.autobridge.browser

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Kills the shared render process with [android.webkit.WebViewRenderProcess.terminate] (WebView 113
 * ignored `chrome://crash`) while the split car browser and the phone
 * browser are both open. Every one of their WebViews has to handle it or Android kills the process,
 * which ends the instrumentation run, so getting to the end is itself the main assertion.
 *
 * Offline: whether the restored page then loads does not matter, only that it was asked for.
 */
@RunWith(AndroidJUnit4::class)
class RendererCrashTest {

    private companion object {
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val TIMEOUT_MS = 120_000L
    }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun theAppOutlivesItsRendererAndStopsReloadingAfterRepeatedCrashes() {
        val savedLayout = BrowserSplitStore.layout(context)
        BrowserSplitStore.setLayout(context, BrowserSplitLayout.HALF)
        val drain = HandlerThread("test-reader-drain").apply { start() }
        val reader = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 4)
        reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(drain.looper))
        val phone = openPhoneBrowser()
        lateinit var car: CarWebRenderer
        onMain {
            car = CarWebRenderer(context)
            car.start(reader.surface, WIDTH, HEIGHT, 160, "https://example.com/")
        }
        try {
            repeat(RenderCrashGuard.MAX_RELOADS) { round ->
                crash(car, phone)
                waitFor("pages restored after crash ${round + 1}") {
                    car.view("webView")?.url != null && car.view("sideView")?.url != null && phone.view("web")?.url != null
                }
            }
            crash(car, phone)
            waitFor("retry states") { car.hasError && car.view("sideView") != null }
            // Long enough for a reload that should not happen to have been posted.
            SystemClock.sleep(2_000)
            onMain {
                assertTrue(car.hasError)
                assertNull(car.view("webView")?.url)
                assertNotNull(car.field("sideLoadError"))
                assertNull(car.view("sideView")?.url)
                assertNull(phone.view("web")?.url)
                assertTrue((phone.field("loadError") as android.view.View).isShown)
                car.retry()
            }
            waitFor("the page after a manual retry") { car.view("webView")?.url != null }

            // The renderer dying while the car shows something else, then the surface returning.
            onMain { car.stop() }
            crash(car, phone)
            onMain { car.start(reader.surface, WIDTH, HEIGHT, 160) }
            waitFor("the browser after the surface came back") { car.view("webView") != null && car.hasError }
        } finally {
            onMain { car.destroy(); phone.finish() }
            BrowserSplitStore.setLayout(context, savedLayout)
            reader.close()
            drain.quitSafely()
        }
    }

    /** Not `startActivitySync`, whose fixed 45 s is too short for an emulator without KVM. */
    private fun openPhoneBrowser(): BrowserActivity {
        context.startActivity(
            Intent(context, BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .setData(android.net.Uri.parse("https://example.com/"))
        )
        var phone: BrowserActivity? = null
        waitFor("the phone browser") {
            phone = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED).filterIsInstance<BrowserActivity>().firstOrNull()
            phone != null
        }
        return phone!!
    }

    /** Kills the renderer and waits until all three pages have been given a new WebView. */
    private fun crash(car: CarWebRenderer, phone: BrowserActivity) {
        var before = emptyList<WebView?>()
        fun pages() = listOf(car.view("webView"), car.view("sideView"), phone.view("web"))
        waitFor("all pages present") { pages().none { it == null } }
        onMain {
            before = pages()
            assertTrue("renderer killed", phone.view("web")!!.webViewRenderProcess!!.terminate())
        }
        waitFor("dead WebViews replaced") { pages().zip(before).none { (now, old) -> now === old } }
    }

    private fun Any.field(name: String): Any? =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private fun Any.view(name: String): WebView? = field(name) as WebView?

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
        while (true) {
            var met = false
            onMain { met = condition() }
            if (met) return
            assertTrue("timed out waiting for $what", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(100)
        }
    }
}
