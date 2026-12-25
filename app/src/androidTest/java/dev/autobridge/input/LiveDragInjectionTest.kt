package dev.autobridge.input

import android.app.Activity
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.autobridge.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * What an app on the phone really receives while the driver drags on the car screen, through the
 * real Accessibility service. Emulator only: it switches the service on in the system settings.
 */
@RunWith(AndroidJUnit4::class)
class LiveDragInjectionTest {
    private data class Touch(val action: Int, val x: Float, val y: Float, val at: Long, val pointers: Int)

    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val touches = CopyOnWriteArrayList<Touch>()
    private lateinit var automation: UiAutomation
    private lateinit var activity: Activity
    private lateinit var pad: View
    private var servicesBefore = "null"

    @Before fun setUp() {
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        servicesBefore = shell("settings get secure enabled_accessibility_services").trim()
        shell(
            "settings put secure enabled_accessibility_services " +
                "${context.packageName}/${AutoBridgeAccessibilityService::class.java.name}"
        )
        shell("settings put secure accessibility_enabled 1")
        waitFor("the Accessibility service") { AutoBridgeAccessibilityService.instance != null }
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        context.startActivity(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        activity = instrumentation.waitForMonitorWithTimeout(monitor, 30_000) ?: error("no activity")
        instrumentation.runOnMainSync {
            pad = View(activity).apply {
                setBackgroundColor(0xFF204060.toInt())
                setOnTouchListener { _, event ->
                    touches += Touch(event.actionMasked, event.rawX, event.rawY, event.eventTime, event.pointerCount)
                    true
                }
            }
            (activity.window.decorView as ViewGroup).addView(pad, ViewGroup.LayoutParams(-1, -1))
        }
        waitFor("the window") { pad.hasWindowFocus() && pad.width > 0 }
        SystemClock.sleep(1_500)
        touches.clear()
    }

    @After fun tearDown() {
        if (!::automation.isInitialized) return
        if (servicesBefore == "null") shell("settings delete secure enabled_accessibility_services")
        else shell("settings put secure enabled_accessibility_services $servicesBefore")
        if (::activity.isInitialized) instrumentation.runOnMainSync { activity.finish() }
    }

    @Test fun oneFingerFollowsTheDragWhileItIsStillGoing() {
        var movesBeforeEnd = 0
        repeat(20) {
            scroll(6f)
            SystemClock.sleep(25)
            if (it == 19) movesBeforeEnd = count(MotionEvent.ACTION_MOVE)
        }
        waitFor("the finger to lift") { count(MotionEvent.ACTION_UP) == 1 }
        report("drag")
        assertEquals(1, count(MotionEvent.ACTION_DOWN))
        assertEquals(0, count(MotionEvent.ACTION_CANCEL))
        assertTrue("only $movesBeforeEnd moves during the drag", movesBeforeEnd >= 10)
        val expected = expectedDelta(-120f)
        val moved = touches.last().y - touches.first().y
        assertTrue("moved $moved, wanted $expected", abs(moved - expected) <= 3f)
    }

    @Test fun flingLiftsAtOnceInTheDirectionOfTheDrag() {
        repeat(6) {
            scroll(10f)
            SystemClock.sleep(20)
        }
        val at = SystemClock.uptimeMillis()
        instrumentation.runOnMainSync { TouchRouter.fling(context, 0f, -1500f, CAR_W, CAR_H) }
        waitFor("the finger to lift") { count(MotionEvent.ACTION_UP) == 1 }
        report("fling")
        assertEquals(0, count(MotionEvent.ACTION_CANCEL))
        assertTrue(touches.last().at - at < 170)
        val beforeLast = touches.last { it.y != touches.last().y }
        assertTrue(touches.last().y < beforeLast.y)
    }

    @Test fun tapRightAfterADragArrivesWhole() {
        repeat(4) {
            scroll(10f)
            SystemClock.sleep(20)
        }
        instrumentation.runOnMainSync {
            assertTrue(TouchRouter.tap(context, CAR_W / 2f, CAR_H / 2f, CAR_W, CAR_H))
        }
        waitFor("both fingers to lift") { count(MotionEvent.ACTION_UP) == 2 }
        report("tap")
        assertEquals(2, count(MotionEvent.ACTION_DOWN))
        assertEquals(0, count(MotionEvent.ACTION_CANCEL))
    }

    @Test fun pinchRightAfterADragStillUsesTwoFingers() {
        repeat(4) {
            scroll(10f)
            SystemClock.sleep(20)
        }
        instrumentation.runOnMainSync {
            assertTrue(TouchRouter.pinch(context, CAR_W / 2f, CAR_H / 2f, CAR_W, CAR_H, 1.8f))
        }
        waitFor("the pinch to end") { count(MotionEvent.ACTION_UP) == 2 }
        report("pinch")
        assertEquals(2, touches.maxOf { it.pointers })
        assertEquals(0, count(MotionEvent.ACTION_CANCEL))
    }

    private fun scroll(distanceY: Float) = instrumentation.runOnMainSync {
        assertTrue(TouchRouter.scroll(context, 0f, distanceY, CAR_W, CAR_H))
    }

    private fun expectedDelta(carDy: Float): Float {
        val metrics = activity.windowManager.maximumWindowMetrics.bounds
        return DisplayTransform.resolve(CAR_W, CAR_H, metrics.width(), metrics.height())!!.mapDelta(0f, carDy)!!.y
    }

    private fun count(action: Int) = touches.count { it.action == action }

    private fun report(name: String) = Log.i(
        "LiveDragTest", "$name: " + touches.joinToString(" ") {
            "${MotionEvent.actionToString(it.action).removePrefix("ACTION_")}@${it.at - touches.first().at}ms:${it.y.toInt()}"
        }
    )

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 30_000
        while (!condition()) {
            if (SystemClock.uptimeMillis() > end) error("Timed out waiting for $what; got $touches")
            SystemClock.sleep(20)
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private companion object {
        const val CAR_W = 1280
        const val CAR_H = 720
    }
}
