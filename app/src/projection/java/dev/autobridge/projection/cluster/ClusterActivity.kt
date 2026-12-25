package dev.autobridge.projection.cluster

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.autobridge.R
import dev.autobridge.i18n.AppLocale
import dev.autobridge.settings.AppearanceStore
import dev.autobridge.settings.ScreenAppearance
import dev.autobridge.ui.AppearanceContext

/** What the two screens that show projected pictures share: the look, the link, full screen. */
abstract class ClusterActivity : Activity() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppearanceStore.refreshPalette(this)
        ScreenAppearance.applyWindow(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The switch is the only way in, but a screen kept in Recents can outlive it.
        if (!ClusterStore.enabled(this)) finish()
    }

    override fun onStart() {
        super.onStart()
        if (!isFinishing) ClusterLink.acquire(this, this)
    }

    override fun onStop() {
        ClusterLink.release(this)
        super.onStop()
    }

    protected fun setBarsHidden(hidden: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, !hidden)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (hidden) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
        }
    }

    /** What the user had before this feature: the Maps app itself. */
    protected fun openMaps() {
        val maps = packageManager.getLaunchIntentForPackage(MAPS_PACKAGE)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (maps == null) Toast.makeText(this, R.string.cluster_no_maps, Toast.LENGTH_LONG).show()
        else startActivity(maps)
    }

    protected companion object { const val MAPS_PACKAGE = "com.google.android.apps.maps" }
}
