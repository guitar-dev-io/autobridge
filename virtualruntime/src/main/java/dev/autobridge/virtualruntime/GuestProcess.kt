@file:Suppress("DEPRECATION") // LocalActivityManager and the *FromChild callbacks are the point.

package dev.autobridge.virtualruntime

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.LocalActivityManager
import android.app.Presentation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.content.res.loader.ResourcesLoader
import android.content.res.loader.ResourcesProvider
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inspector.WindowInspector
import android.widget.FrameLayout
import dalvik.system.DexClassLoader
import java.io.File

/**
 * A slot's process (`:vr0`, `:vr1`): loads the guest, runs its Activity and shows it in a
 * [Presentation] on the slot's display. Main thread only.
 *
 * Why not `startActivity` on that display: the system refuses it to an app without
 * ACTIVITY_EMBEDDING, even for the app's own activity on the app's own display (Android 15,
 * measured). A Presentation is what an app may show there, and [LocalActivityManager] runs an
 * Activity whose view can live inside one.
 */
internal class GuestProcess(private val app: Application) {
    private class Guest(val apk: GuestApk, val slot: Int, val loader: ClassLoader, val resources: ResourcesLoader)

    private var guest: Guest? = null
    private var host: Messenger? = null
    private var presentation: Presentation? = null
    private var activities: LocalActivityManager? = null
    private var current: Activity? = null
    private var touchTarget: View? = null

    private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_START -> {
                    host = msg.replyTo
                    try {
                        start(msg.data)
                    } catch (e: Throwable) {
                        Log.e(TAG, "guest did not start", e)
                        send(EVENT_STATE, "failed: $e")
                        stop()
                    }
                }
                MSG_TOUCH -> touch(msg.obj as MotionEvent)
                MSG_STOP -> stop()
            }
        }
    })

    val binder: IBinder get() = messenger.binder

    private fun start(args: Bundle) {
        stop()
        val g = load(File(requireNotNull(args.getString(EXTRA_APK))), args.getInt(EXTRA_SLOT))
        val display = requireNotNull(
            app.getSystemService(DisplayManager::class.java).getDisplay(args.getInt(EXTRA_DISPLAY)),
        ) { "display is gone" }
        val frame = object : FrameLayout(app) {
            // The view is resized with the display, but no configuration follows it: this app has no
            // activity there for the system to tell.
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (oldw > 0) post { current?.let { reconfigure(it, w, h) } }
            }
        }
        val window = object : Presentation(app, display, android.R.style.Theme_Material_NoActionBar) {
            override fun onDisplayRemoved() = this@GuestProcess.stop()
        }
        presentation = window
        window.setContentView(frame, ViewGroup.LayoutParams(-1, -1))
        window.show()

        val manager = LocalActivityManager(Parent(), true)
        activities = manager
        app.registerActivityLifecycleCallbacks(callbacks)
        manager.dispatchCreate(null)
        manager.dispatchResume()
        GuestComponentFactory.next = {
            (g.loader.loadClass(g.apk.activity).getDeclaredConstructor().newInstance() as Activity)
                // Before attach, so the guest's first layout already has the pane's size.
                .apply { applyOverrideConfiguration(Configuration(window.context.resources.configuration)) }
        }
        val root = try {
            manager.startActivity("guest", Intent(app, GuestPlaceholder::class.java))
        } finally {
            GuestComponentFactory.next = null
        }
        frame.addView(requireNotNull(root) { "no window" }.decorView, FrameLayout.LayoutParams(-1, -1))
    }

    private fun load(file: File, slot: Int): Guest {
        guest?.let { if (it.apk.file == file) return it }
        // Checked again here rather than taken from the caller: this is where the code runs.
        val apk = GuestApk.trusted(app, file)
        val libs = Build.SUPPORTED_ABIS.joinToString(File.pathSeparator) { "${apk.file.path}!/lib/$it" }
        // Boot class loader as parent: the guest must bring its own libraries, never the host's.
        val loader = DexClassLoader(apk.file.path, null, libs, Activity::class.java.classLoader)
        val resources = ResourcesLoader().apply {
            ParcelFileDescriptor.open(apk.file, ParcelFileDescriptor.MODE_READ_ONLY).use {
                addProvider(ResourcesProvider.loadFromApk(it))
            }
        }
        app.resources.addLoaders(resources)
        return Guest(apk, slot, loader, resources).also { guest = it }
    }

    fun stop() {
        activities?.dispatchDestroy(true)
        activities = null
        current = null
        touchTarget = null
        app.unregisterActivityLifecycleCallbacks(callbacks)
        presentation?.dismiss()
        presentation = null
    }

    /** What a guest's Activity asks of the system arrives here, because it is a child activity. */
    private inner class Parent : Activity() {
        /** Empty: a child's theme is laid over its parent's without replacing what is already there. */
        override fun getTheme(): Resources.Theme = app.resources.newTheme()

        override fun startActivityFromChild(child: Activity, intent: Intent, requestCode: Int, options: Bundle?) {
            send(EVENT_STATE, "guest startActivity not supported: ${intent.component ?: intent.action}")
        }

        override fun finishFromChild(child: Activity) {
            send(EVENT_STATE, "guest finished")
            Handler(Looper.getMainLooper()).post { stop() }
        }
    }

    private val callbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
            val g = guest ?: return
            val shown = presentation ?: return
            current = activity
            activity.resources.addLoaders(g.resources)
            val appContext = GuestContext(app, g.slot, g.apk.packageName, g.loader)
            replaceBase(activity, GuestContext(shown.context, g.slot, g.apk.packageName, g.loader, appContext))
            if (g.apk.theme != 0) activity.setTheme(g.apk.theme)
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityResumed(activity: Activity) =
            send(EVENT_STATE, "resumed on display ${presentation?.display?.displayId}")
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = send(EVENT_STATE, "destroyed")
    }

    private fun reconfigure(activity: Activity, width: Int, height: Int) {
        val metrics = activity.resources.displayMetrics
        val config = Configuration(activity.resources.configuration).apply {
            screenWidthDp = (width / metrics.density).toInt()
            screenHeightDp = (height / metrics.density).toInt()
            smallestScreenWidthDp = minOf(screenWidthDp, screenHeightDp)
            orientation = if (width > height) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        }
        activity.resources.updateConfiguration(config, metrics)
        activity.onConfigurationChanged(config)
        send(EVENT_STATE, "now ${config.screenWidthDp}x${config.screenHeightDp}dp")
    }

    /**
     * The one non-SDK step: `ContextWrapper.mBase` (on the platform's "unsupported" list, open to
     * apps). The system attaches the base context before any public callback can run.
     */
    @SuppressLint("DiscouragedPrivateApi")
    private fun replaceBase(activity: Activity, context: Context) {
        ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }.set(activity, context)
    }

    /**
     * Touch without INJECT_EVENTS: the guest's windows live in this process, so the event is handed
     * to the view tree directly. It goes to the topmost window under the finger.
     */
    private fun touch(event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            touchTarget = WindowInspector.getGlobalWindowViews().lastOrNull { takes(it, event) }
        }
        val target = touchTarget
        val late = SystemClock.uptimeMillis() - event.eventTime
        val handled = target != null && target.isAttachedToWindow && run {
            val at = IntArray(2).also(target::getLocationOnScreen)
            event.offsetLocation(-at[0].toFloat(), -at[1].toFloat())
            target.dispatchTouchEvent(event)
        }
        if (event.actionMasked != MotionEvent.ACTION_MOVE) {
            send(EVENT_TOUCH, "${MotionEvent.actionToString(event.actionMasked)} handled=$handled ${late}ms")
        }
        event.recycle()
    }

    private fun takes(view: View, event: MotionEvent): Boolean {
        val flags = (view.layoutParams as? WindowManager.LayoutParams)?.flags ?: return false
        if (!view.isShown || flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0) return false
        val at = IntArray(2).also(view::getLocationOnScreen)
        val inside = event.x >= at[0] && event.x < at[0] + view.width &&
            event.y >= at[1] && event.y < at[1] + view.height
        val loose = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        return inside || flags and loose == 0
    }

    private fun send(what: Int, text: String) {
        Log.i(TAG, text)
        val to = host ?: return
        runCatching { to.send(Message.obtain(null, what).apply { data = Bundle().apply { putString("text", text) } }) }
    }

    companion object {
        const val EXTRA_APK = "apk"
        const val EXTRA_SLOT = "slot"
        const val EXTRA_DISPLAY = "display"

        const val MSG_START = 1
        const val MSG_TOUCH = 2
        const val MSG_STOP = 3
        const val EVENT_STATE = 10
        const val EVENT_TOUCH = 11

        private const val TAG = "VrGuest"
    }
}
