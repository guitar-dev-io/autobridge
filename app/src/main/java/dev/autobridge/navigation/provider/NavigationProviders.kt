package dev.autobridge.navigation.provider

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.edit
import dev.autobridge.R
import dev.autobridge.browser.MapsHandoff
import dev.autobridge.diagnostics.CrashTally
import dev.autobridge.logging.StructuredLog
import dev.autobridge.navigation.route.Destination
import dev.autobridge.navigation.route.NativeNavigation
import dev.autobridge.navigation.route.SessionPhase
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Hands a trip chosen on the phone to the navigation app the user picked, and takes it back when
 * that app does not open. AutoBridge's own navigation knows nothing of this: it is only ever asked
 * to plan the trip as usual, so with the default provider nothing here runs.
 */
object NavigationProviders {
    private const val TAG = "NavProvider"
    private const val PREFS = "autobridge_nav_provider"
    private const val KEY_CHOSEN = "chosen"
    private const val KEY_FAILURES = "failures_"
    private const val TICK_MS = 500L

    private val scope = MainScope()
    private var running: MapsProvider? = null
    private var pending: Handoff? = null

    fun chosen(context: Context): MapsProvider =
        MapsProvider.entries.firstOrNull { it.name == prefs(context).getString(KEY_CHOSEN, null) } ?: MapsProvider.AUTOBRIDGE

    fun choose(context: Context, provider: MapsProvider) {
        prefs(context).edit { putString(KEY_CHOSEN, provider.name) }
    }

    /** Forgets why [provider] was left alone, so that it is tried again. */
    fun retry(context: Context, provider: MapsProvider) {
        prefs(context).edit { remove(KEY_FAILURES + provider.name) }
    }

    fun packageOf(provider: MapsProvider): String? = when (provider) {
        MapsProvider.AUTOBRIDGE -> null
        MapsProvider.GOOGLE_MAPS -> MapsHandoff.MAPS_PACKAGE
    }

    fun status(context: Context, provider: MapsProvider): ProviderStatus {
        val name = packageOf(provider) ?: return ProviderStatus.AVAILABLE
        return ProviderRules.status(ProviderFacts(
            installed = installed(context, name),
            opensLinks = context.packageManager.resolveActivity(link(name, "google.navigation:q=0,0"), 0) != null,
            paused = CrashTally.tooMany(failures(prefs(context), provider)),
            running = running == provider
        ))
    }

    fun effective(context: Context): MapsProvider =
        ProviderRules.effective(chosen(context)) { status(context, it) }

    /**
     * Starts the trip in the provider the user chose. [own] plans it with AutoBridge, as if there
     * were no other: at once when that is the choice or the other is not ready, and later when the
     * other does not open. The trip is kept either way.
     */
    fun go(activity: Activity, destination: Destination, stops: List<Destination> = emptyList(), own: () -> Unit) {
        val chosen = chosen(activity)
        val provider = effective(activity)
        if (provider == MapsProvider.AUTOBRIDGE) {
            if (chosen != provider) say(activity, R.string.provider_not_ready)
            return own()
        }
        // One guide at a time: two voices would talk over each other.
        if (NativeNavigation.session.state.value.phase != SessionPhase.IDLE) NativeNavigation.stop()
        pending?.close()
        val intent = link(requireNotNull(packageOf(provider)), HandoffLink.of(destination, stops))
        val started = runCatching { activity.startActivity(intent) }
            .onFailure { StructuredLog.w(TAG, "$provider not started: ${it.javaClass.simpleName}") }.isSuccess
        if (!started) return failed(activity, provider, own)
        // Beside another window this screen never leaves the front, so its return says nothing.
        if (activity.isInMultiWindowMode) return opened(activity.application, provider, destination, stops)
        pending = Handoff(activity,
            onOpened = { opened(activity.application, provider, destination, stops) },
            onFailed = { failed(activity, provider, own) })
    }

    private fun opened(app: Context, provider: MapsProvider, destination: Destination, stops: List<Destination>) {
        StructuredLog.i(TAG, "$provider opened")
        running = provider
        prefs(app).edit { remove(KEY_FAILURES + provider.name) }
        // Offered again on the map, in case the other app stops on the way.
        NativeNavigation.keep(destination, stops)
    }

    private fun failed(activity: Activity, provider: MapsProvider, own: () -> Unit) {
        val prefs = prefs(activity)
        val times = CrashTally.record(failures(prefs, provider), System.currentTimeMillis())
        prefs.edit { putString(KEY_FAILURES + provider.name, times.joinToString(",")) }
        running = null
        StructuredLog.w(TAG, "$provider did not stay open, back to AutoBridge; failures in a row: ${times.size}")
        say(activity, R.string.provider_fell_back)
        own()
    }

    /** Follows [activity] until the other app has settled in front of it, or it came back. */
    private class Handoff(
        private val activity: Activity,
        private val onOpened: () -> Unit,
        private val onFailed: () -> Unit
    ) : Application.ActivityLifecycleCallbacks {
        private val watch = HandoffWatch(SystemClock.elapsedRealtime())
        private val clock: Job

        init {
            activity.application.registerActivityLifecycleCallbacks(this)
            clock = scope.launch {
                while (true) {
                    delay(TICK_MS)
                    settle(watch.tick(SystemClock.elapsedRealtime()))
                }
            }
        }

        private fun settle(result: HandoffWatch.Result) {
            if (result == HandoffWatch.Result.WAITING) return
            close()
            if (result == HandoffWatch.Result.OPENED) onOpened() else if (!activity.isFinishing) onFailed()
        }

        fun close() {
            clock.cancel()
            activity.application.unregisterActivityLifecycleCallbacks(this)
            if (pending === this) pending = null
        }

        override fun onActivityPaused(paused: Activity) { if (paused === activity) watch.onPaused() }
        override fun onActivityResumed(resumed: Activity) { if (resumed === activity) settle(watch.onResumed()) }
        override fun onActivityDestroyed(destroyed: Activity) { if (destroyed === activity) close() }
        override fun onActivityCreated(created: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(started: Activity) = Unit
        override fun onActivityStopped(stopped: Activity) = Unit
        override fun onActivitySaveInstanceState(saved: Activity, state: Bundle) = Unit
    }

    private fun link(name: String, uri: String) = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(name)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun installed(context: Context, name: String) = try {
        context.packageManager.getApplicationInfo(name, 0).enabled
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    private fun failures(prefs: SharedPreferences, provider: MapsProvider): List<Long> =
        prefs.getString(KEY_FAILURES + provider.name, null)?.split(',')?.mapNotNull { it.toLongOrNull() }.orEmpty()

    private fun say(context: Context, text: Int) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
