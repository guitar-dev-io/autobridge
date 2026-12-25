package dev.autobridge.projection.cluster

import android.app.Activity
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.autobridge.aareceiver.DisplayRole
import dev.autobridge.aareceiver.VideoResolution
import dev.autobridge.aareceiver.testpeer.TestCertificates
import dev.autobridge.aareceiver.testpeer.TestPhone
import dev.autobridge.car.DuoSessionState
import dev.autobridge.duoscreen.layout.DuoScreenLayout
import dev.autobridge.duoscreen.layout.DuoScreenPreset
import java.io.File
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The whole path on a device: a test peer (NOT Android Auto) encodes test cards with a real H.264
 * encoder and sends them over TCP and TLS; the app's own screens receive, decode and show them, and
 * the assertions look at the pixels on the screen.
 */
@RunWith(AndroidJUnit4::class)
class ClusterOnDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val phone = TestPhone(certificates.phoneContext(), video = TestVideo())
    private var activity: Activity? = null

    @Before fun setUp() {
        ClusterStore.setEnabled(context, true)
        // Small, so an emulator without hardware help keeps up with two encoders and two decoders.
        ClusterStore.setMainSize(context, VideoResolution.P480)
        ClusterStore.setPeer(context, ClusterPeer.OTHER_PHONE)
        ClusterStore.setHost(context, "127.0.0.1:${phone.port}")
        ClusterStore.setIdentity(context, certificates.headUnitPem())
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_FREEZE_0)
    }

    @After fun tearDown() {
        activity?.let { instrumentation.runOnMainSync(it::finish) }
        phone.close()
        await("the link to go down") { ClusterLink.state.value.phase == ClusterState.Phase.OFF }
        ClusterStore.clearIdentity(context)
        ClusterStore.setEnabled(context, false)
        instrumentation.uiAutomation.setRotation(UiAutomation.ROTATION_UNFREEZE)
    }

    @Test fun dualDisplay_twoStreams_layouts_rotation_reconnect() {
        val dual = open(DualDisplayActivity.intent(context, ClusterDisplayMode.MAIN_MAP)) as DualDisplayActivity
        await("both pictures", 120) { ClusterLink.state.value.showing == DisplayRole.entries.toSet() }
        clusterIsWhole(dual, "1-columns")
        assertFalse("a phone screen is not a car session", DuoSessionState.isActive)

        for (preset in listOf(DuoScreenPreset.EVEN_ROWS, DuoScreenPreset.WIDE_RIGHT, DuoScreenPreset.EVEN_COLUMNS)) {
            instrumentation.runOnMainSync { dual.controller.applyPreset(preset) }
            SystemClock.sleep(1_500)
            clusterIsWhole(dual, "2-$preset")
        }

        val sessions = phone.connections.get()
        rotate(dual, UiAutomation.ROTATION_FREEZE_90)
        clusterIsWhole(dual, "3-turned")
        rotate(dual, UiAutomation.ROTATION_FREEZE_0)
        clusterIsWhole(dual, "3-turned-back")
        assertEquals("the stream went on through both turns", sessions, phone.connections.get())

        // A tap on the cluster goes nowhere; one on the main picture arrives in its own pixels.
        tap(dual, ClusterPanes.MAP)
        tap(dual, ClusterPanes.MAIN)
        await("the touch") { phone.touches.size == 2 }
        assertTrue(phone.touches.all { (_, x, y) -> abs(x - 400) < 12 && abs(y - 240) < 12 })

        phone.dropLink()
        await("the drop to be seen") { ClusterLink.state.value.phase != ClusterState.Phase.LIVE }
        await("both pictures after reconnecting", 120) { ClusterLink.state.value.showing == DisplayRole.entries.toSet() }
        assertEquals(sessions + 1, phone.connections.get())
        SystemClock.sleep(1_000)
        clusterIsWhole(dual, "4-reconnected")
    }

    @Test fun background_stops_the_cluster_stream_and_coming_back_restarts_it() {
        val dual = open(DualDisplayActivity.intent(context, ClusterDisplayMode.MAP_DASHBOARD)) as DualDisplayActivity
        await("the map", 120) { DisplayRole.CLUSTER in ClusterLink.state.value.showing }
        SystemClock.sleep(1_000)
        clusterIsWhole(dual, "5-map-and-gauges")
        val sessions = phone.connections.get()
        shell("input keyevent KEYCODE_HOME")
        await("the phone to stop encoding") { phone.events.lastOrNull { it.startsWith("cluster") } == "cluster:stop" }
        shell("am start --activity-reorder-to-front -a android.intent.action.MAIN -n ${context.packageName}/dev.autobridge.MainActivity")
        instrumentation.runOnMainSync {
            context.startActivity(Intent(context, DualDisplayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        await("the map again", 120) { DisplayRole.CLUSTER in ClusterLink.state.value.showing }
        assertTrue("same link or one new one", phone.connections.get() - sessions in 0..1)
    }

    @Test fun dashboard_map_turn_and_full_screen() {
        val dashboard = open(NavDashboardActivity.intent(context))
        await("the map", 120) { DisplayRole.CLUSTER in ClusterLink.state.value.showing }
        phone.navigation(0x8006, TestPhone.route(8, "TEST ROAD"))
        phone.navigation(0x8007, TestPhone.position(350, "350", 1, "14:05"))
        await("the turn") { ClusterLink.state.value.navigation.road == "TEST ROAD" }
        SystemClock.sleep(1_000)
        mapViewIsWhole(dashboard, "6-dashboard")
        val before = mapView(dashboard).width
        instrumentation.runOnMainSync { mapView(dashboard).performClick() }
        SystemClock.sleep(1_500)
        assertTrue("full screen is wider", mapView(dashboard).width > before)
        mapViewIsWhole(dashboard, "7-full-screen")
    }

    @Test fun without_a_certificate_it_says_so_and_never_connects() {
        ClusterStore.clearIdentity(context)
        open(NavDashboardActivity.intent(context))
        await("the reason") { ClusterLink.state.value.problem == ClusterState.Problem.NO_IDENTITY }
        SystemClock.sleep(1_000)
        shot("8-no-certificate")
        assertEquals(0, phone.connections.get())
    }

    // --- looking at the screen ---

    private fun clusterIsWhole(dual: DualDisplayActivity, name: String) {
        val pane = dual.controller.panes.first { it.packageName == ClusterPanes.MAP }
        val origin = IntArray(2).also { dual.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0).getLocationOnScreen(it) }
        val shown = DuoScreenLayout.aspectFit(pane.rect, 800, 480)
        looksLikeCard(name, origin[0] + shown.left, origin[1] + shown.top, shown.width, shown.height)
    }

    private fun mapView(activity: Activity) =
        (activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0) as android.view.ViewGroup).getChildAt(0) as NavMapView

    private fun mapViewIsWhole(activity: Activity, name: String) {
        val texture = mapView(activity).getChildAt(0)
        val origin = IntArray(2).also(texture::getLocationOnScreen)
        assertEquals("the picture's own shape", 800f / 480f, texture.width.toFloat() / texture.height, 0.02f)
        looksLikeCard(name, origin[0], origin[1], texture.width, texture.height)
    }

    /** Each quarter near its outer corner, so a cropped or squeezed frame fails. */
    private fun looksLikeCard(name: String, left: Int, top: Int, width: Int, height: Int) {
        val points = listOf(0.08f to 0.08f, 0.92f to 0.08f, 0.92f to 0.92f, 0.08f to 0.92f)
        var last = ""
        val end = SystemClock.uptimeMillis() + 15_000
        while (true) {
            val screen = shot(name)
            val seen = points.map { (x, y) -> screen.getPixel((left + width * x).toInt(), (top + height * y).toInt()) }
            if (seen.zip(TestVideo.CLUSTER_RGB).all { (a, b) -> near(a, b) }) return
            last = seen.joinToString { Integer.toHexString(it) }
            assertTrue("$name: corners are $last in ${width}x$height at $left,$top", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(500)
        }
    }

    private fun near(a: Int, b: Int) =
        abs(Color.red(a) - Color.red(b)) < 60 && abs(Color.green(a) - Color.green(b)) < 60 && abs(Color.blue(a) - Color.blue(b)) < 60

    private fun shot(name: String): Bitmap {
        val taken = instrumentation.uiAutomation.takeScreenshot()
        val bitmap = taken.copy(Bitmap.Config.ARGB_8888, false)
        val dir = File(context.getExternalFilesDir(null), "cluster").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bitmap
    }

    private fun tap(dual: DualDisplayActivity, id: String) {
        val rect = dual.controller.panes.first { it.packageName == id }.rect
        instrumentation.runOnMainSync { dual.controller.onClick(rect.left + rect.width / 2, rect.top + rect.height / 2) }
    }

    private fun rotate(activity: Activity, rotation: Int) {
        val before = activity.resources.configuration.orientation
        instrumentation.uiAutomation.setRotation(rotation)
        await("the turn of the screen") { activity.resources.configuration.orientation != before }
        SystemClock.sleep(2_000)
    }

    /** Not startActivitySync: that waits for an idle main thread, which live video on a slow emulator never leaves. */
    private fun open(intent: Intent): Activity {
        val name = intent.component!!.className
        fun resumed(): Activity? {
            var found: Activity? = null
            instrumentation.runOnMainSync {
                found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull { it.javaClass.name == name }
            }
            return found
        }
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        await("the screen", 90) { resumed() != null }
        return resumed()!!.also { activity = it }
    }

    private fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).close()

    private fun await(what: String, seconds: Int = 40, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + seconds * 1_000L
        while (!condition()) {
            if (SystemClock.uptimeMillis() > end) {
                shot("timeout")
                throw AssertionError("timed out waiting for $what; ${ClusterLink.state.value}; peer: ${phone.events}")
            }
            SystemClock.sleep(50)
        }
        Log.i("ClusterOnDeviceTest", "seen: $what")
    }

    private companion object { val certificates by lazy { TestCertificates(oneKey = true) } }
}
