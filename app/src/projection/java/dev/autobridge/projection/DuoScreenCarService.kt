package dev.autobridge.projection

import com.google.android.apps.auto.sdk.CarActivity
import com.google.android.apps.auto.sdk.CarActivityService

/** "Multi-app Touch" on Android Auto: its own projection service, as [ProjectionMirrorCarService] is. */
class DuoScreenCarService : CarActivityService() {
    override fun getCarActivity(): Class<out CarActivity> = DuoScreenCarActivity::class.java
}
