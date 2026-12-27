package dev.autobridge.car

import androidx.annotation.StringRes
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.model.Toggle
import dev.autobridge.R
import dev.autobridge.settings.AppPreferences
import dev.autobridge.core.model.Feature
import dev.autobridge.core.model.RotationMode
import dev.autobridge.core.model.ScaleMode
import dev.autobridge.core.model.VehicleState
import dev.autobridge.core.policy.FeaturePolicy
import dev.autobridge.core.state.RuntimeContextStore
import dev.autobridge.display.MirrorOrientationController
import dev.autobridge.display.ScreenOffController
import dev.autobridge.display.SurfaceProfile
import dev.autobridge.input.AccessibilityInputBackend
import dev.autobridge.input.ShizukuInputBackend
import dev.autobridge.input.TouchRouter
import dev.autobridge.livemap.LiveMapFeature
import dev.autobridge.livemap.LiveMapService
import dev.autobridge.mirror.MirrorCoordinator
import dev.autobridge.mirror.ProjectionService
import dev.autobridge.settings.MirrorSettings
import dev.autobridge.settings.SettingsStore

/**
 * Car-native settings summary; invasive phone permissions remain phone-side actions.
 *
 * A host may allow only six rows in a list, sections included, so the menu and every page it opens
 * stay within that: one long list hid the mirror settings altogether on such a head unit.
 *
 * Rows that open something carry an accent-tinted icon ([CarIcons]). The toggle rows have none:
 * the client library accepts a row with both a toggle and an image, but the head unit's host does
 * the real validation and has rejected template shapes the library allowed before.
 */
class CarSettingsScreen(
    carContext: CarContext,
    private val page: Page,
    private val onSafetyRequested: () -> Unit
) : Screen(carContext) {
    constructor(carContext: CarContext, onSafetyRequested: () -> Unit) :
        this(carContext, Page.MAIN, onSafetyRequested)

    /** The settings menu, and the three pages it opens. */
    enum class Page(@StringRes val titleRes: Int) {
        MAIN(R.string.car_settings_title),
        MIRROR(R.string.car_settings_section_mirror),
        DRIVING(R.string.car_settings_section_driving),
        ADVANCED(R.string.car_settings_section_advanced)
    }

    override fun onGetTemplate(): Template =
        ListTemplate.Builder()
            .setHeader(
                Header.Builder()
                    .setTitle(carContext.getString(page.titleRes))
                    .setStartHeaderAction(androidx.car.app.model.Action.BACK)
                    .build()
            )
            .setSingleList(
                when (page) {
                    Page.MAIN -> mainList()
                    Page.MIRROR -> mirrorList()
                    Page.DRIVING -> drivingList()
                    Page.ADVANCED -> advancedList()
                }
            )
            .build()

    private fun open(target: Page) {
        CarNavigation.open(screenManager, "CarSettingsScreen.${target.name}") {
            CarSettingsScreen(carContext, target, onSafetyRequested)
        }
    }

    private fun mainList(): ItemList =
        ItemList.Builder()
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_section_mirror))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_tile_mirror))
                    .addText(carContext.getString(R.string.car_settings_mirror_caption))
                    .setBrowsable(true)
                    .setOnClickListener { open(Page.MIRROR) }
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_section_driving))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_tile_car))
                    .addText(carContext.getString(R.string.car_settings_driving_caption))
                    .setBrowsable(true)
                    .setOnClickListener { open(Page.DRIVING) }
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_speed_safety))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_menu_shield))
                    .addText(vehicleLabel())
                    .setOnClickListener { onSafetyRequested() }
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_resume_session))
                    .addText(carContext.getString(R.string.car_settings_resume_session_caption))
                    .setToggle(
                        Toggle.Builder { checked ->
                            AppPreferences.setResumeLastSession(carContext, checked)
                        }.setChecked(AppPreferences.resumeLastSession(carContext)).build()
                    )
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_section_advanced))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_menu_diagnostics))
                    .addText(carContext.getString(R.string.car_settings_advanced_caption))
                    .setBrowsable(true)
                    .setOnClickListener { open(Page.ADVANCED) }
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.support_card_title))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_browser_support))
                    .addText(carContext.getString(R.string.support_car_row_caption))
                    .setOnClickListener { CarNavigation.open(screenManager, "CarSupportScreen") { CarSupportScreen(carContext) } }
                    .build()
            )
            .build()

    // Driving-aware UI toggles. IMPORTANT: these adjust PRESENTATION only. There is intentionally
    // NO setting to block/disable Browser, Mirror, Media, etc. while driving — AutoBridge's
    // driving mode is not a restriction system.
    private fun drivingList(): ItemList =
        ItemList.Builder()
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_driving_ui))
                    .addText(carContext.getString(R.string.car_settings_driving_ui_caption))
                    .setToggle(
                        Toggle.Builder { checked ->
                            AppPreferences.setDrivingAwareUi(carContext, checked)
                        }.setChecked(AppPreferences.drivingAwareUi(carContext)).build()
                    )
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_larger_controls))
                    .setToggle(
                        Toggle.Builder { checked ->
                            AppPreferences.setLargerControls(carContext, checked)
                        }.setChecked(AppPreferences.largerControls(carContext)).build()
                    )
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_prefer_voice))
                    .setToggle(
                        Toggle.Builder { checked ->
                            AppPreferences.setPreferVoice(carContext, checked)
                        }.setChecked(AppPreferences.preferVoice(carContext)).build()
                    )
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_reduce_clutter))
                    .setToggle(
                        Toggle.Builder { checked ->
                            AppPreferences.setReduceClutter(carContext, checked)
                        }.setChecked(AppPreferences.reduceClutter(carContext)).build()
                    )
                    .build()
            )
            // The one row in this section that is not about presentation: it is where location
            // becomes readable for the speed display, so it is also where the user is told what
            // that means. Turning it on never grants anything by itself.
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_gps_speed))
                    .addText(carContext.getString(R.string.car_settings_gps_speed_caption))
                    .setToggle(
                        Toggle.Builder { checked ->
                            if (checked) enableGpsSpeed() else AppPreferences.setGpsSpeed(carContext, false)
                        }.setChecked(AppPreferences.gpsSpeed(carContext)).build()
                    )
                    .build()
            )
            .build()

    /** What changes the mirrored picture. The renderer is here because rotation and scale need it. */
    private fun mirrorList(): ItemList =
        ItemList.Builder()
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_display_profile))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_browser_desktop))
                    .addText(dev.autobridge.profile.ActiveCarProfile.label)
                    .setOnClickListener {
                        SurfaceProfile.active = if (SurfaceProfile.active == SurfaceProfile.DEFAULT) {
                            SurfaceProfile.FORD_NEXT_GEN
                        } else {
                            SurfaceProfile.DEFAULT
                        }
                        SettingsStore.persistSurfaceProfile(carContext, SurfaceProfile.active)
                        dev.autobridge.profile.CarProfileStore.select(carContext, null)
                        CarToast.makeText(
                            carContext,
                            carContext.getString(
                                R.string.car_settings_profile_toast,
                                SurfaceProfile.active.displayLabel
                            ),
                            CarToast.LENGTH_SHORT
                        ).show()
                        invalidate()
                    }
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_renderer))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_menu_layers))
                    .addText(pipelineSubtitle())
                    .setOnClickListener { cyclePipeline() }
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_rotation))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_menu_rotate))
                    .addText(rotationSubtitle())
                    .setOnClickListener { cycleRotation() }
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_scale))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_menu_scale))
                    .addText(scaleSubtitle())
                    .setOnClickListener { cycleScale() }
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_stop_mirroring))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_car_stop))
                    .addText(carContext.getString(R.string.car_settings_stop_mirroring_caption))
                    .setOnClickListener {
                        ProjectionService.stop(carContext)
                        carContext.finishCarApp()
                    }
                    .build()
            )
            .build()

    /** Troubleshooting, then what this phone and car can do: read-only, so last. */
    /** The experimental Google Maps pane on the home; says why when the phone is too old for it. */
    private fun liveMapRow(): Row {
        val row = Row.Builder().setTitle(carContext.getString(R.string.live_map_switch))
        if (!LiveMapFeature.isSupported) {
            return row.addText(carContext.getString(R.string.live_map_unsupported_text)).setEnabled(false).build()
        }
        return row
            .addText(carContext.getString(R.string.live_map_subtitle))
            .setToggle(
                Toggle.Builder { checked ->
                    LiveMapFeature.setEnabled(carContext, checked)
                    if (!checked) LiveMapService.stop(carContext)
                }.setChecked(LiveMapFeature.isEnabled(carContext)).build()
            )
            .build()
    }

    private fun advancedList(): ItemList =
        ItemList.Builder()
            .addItem(liveMapRow())
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_diagnostics))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_menu_diagnostics))
                    .addText(carContext.getString(R.string.car_settings_diagnostics_caption))
                    .setOnClickListener { CarNavigation.open(screenManager, "CarDiagnosticsScreen") { CarDiagnosticsScreen(carContext) } }
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_log))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_menu_log))
                    .addText(carContext.getString(R.string.car_settings_log_caption))
                    .setOnClickListener { CarNavigation.open(screenManager, "CarLogScreen") { CarLogScreen(carContext) } }
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_touch))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_tile_touch))
                    .addText(
                        when {
                            !FeaturePolicy.app.isAvailable(Feature.TOUCH) ->
                                FeaturePolicy.app.denialMessage(Feature.TOUCH)
                            else -> carContext.getString(TouchRouter.multiTouchStatusRes())
                        }
                    )
                    .setEnabled(false)
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_screen_off))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_menu_screen_off))
                    .addText(
                        when {
                            MirrorSettings.screenOffOnAutoDim && ScreenOffController.panelOffAvailable() ->
                                R.string.car_settings_screen_off_panel
                            ScreenOffController.pipelineMode == ScreenOffController.PipelineMode.AUTO_MIRROR ->
                                R.string.car_settings_screen_off_follows
                            ScreenOffController.pipelineMode == ScreenOffController.PipelineMode.SELF_DRAWN ->
                                R.string.car_settings_screen_off_partial
                            else -> R.string.car_settings_screen_off_unavailable
                        }.let { carContext.getString(it) }
                    )
                    .setEnabled(false)
                    .build()
            )
            .addItem(
                Row.Builder()
                    .setTitle(carContext.getString(R.string.car_settings_landscape_global))
                    .setImage(CarIcons.of(carContext, R.drawable.ic_menu_landscape))
                    .addText(
                        carContext.getString(
                            if (MirrorOrientationController.isEnabled) R.string.car_settings_landscape_on
                            else R.string.car_settings_landscape_off
                        )
                    )
                    .setEnabled(false)
                    .build()
            )
            .build()

    /**
     * Turns on GPS speed, disclosure first.
     *
     * The explanation is shown every time the user enables this, whether or not the app already
     * holds location permission: the permission may have been granted for something else entirely
     * (a web page asking for a fix), and this is the point at which location starts being read for
     * a new purpose. Only after the user goes on is the preference written, and only then is
     * Android asked for the permission if it is missing - a denial leaves the setting off.
     */
    private fun enableGpsSpeed() {
        screenManager.push(
            CarDisclosureScreen(
                carContext,
                R.string.gps_speed_disclosure_title,
                R.string.gps_speed_disclosure_body
            ) { requestLocationThenEnable() }
        )
        // The toggle flipped itself on screen; redraw it from the preference, which is still off
        // until the disclosure is accepted.
        invalidate()
    }

    private fun requestLocationThenEnable() {
        val permission = android.Manifest.permission.ACCESS_FINE_LOCATION
        if (carContext.checkSelfPermission(permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            AppPreferences.setGpsSpeed(carContext, true)
            invalidate()
            return
        }
        // The car host cannot show the system dialog; it tells the driver to look at their phone.
        carContext.requestPermissions(listOf(permission), carContext.mainExecutor) { granted, _ ->
            val allowed = permission in granted
            AppPreferences.setGpsSpeed(carContext, allowed)
            if (!allowed) {
                CarToast.makeText(
                    carContext,
                    carContext.getString(R.string.gps_speed_denied),
                    CarToast.LENGTH_LONG
                ).show()
            }
            invalidate()
        }
    }

    private fun vehicleLabel(): String = carContext.getString(
        when (RuntimeContextStore.vehicleState) {
            VehicleState.PARKED -> R.string.car_vehicle_parked
            VehicleState.MOVING -> R.string.car_vehicle_moving
            VehicleState.UNKNOWN -> R.string.car_vehicle_unknown
        }
    )

    private fun selfDrawnActive(): Boolean =
        ScreenOffController.pipelineMode == ScreenOffController.PipelineMode.SELF_DRAWN

    private fun pipelineSubtitle(): String = carContext.getString(
        when (ScreenOffController.pipelineMode) {
            ScreenOffController.PipelineMode.AUTO_MIRROR -> R.string.car_pipeline_auto_mirror
            ScreenOffController.PipelineMode.SELF_DRAWN -> R.string.car_pipeline_self_drawn
            ScreenOffController.PipelineMode.OWN_CONTENT -> R.string.car_pipeline_own_content
        }
    )

    private fun rotationSubtitle(): String {
        val value = carContext.getString(
            when (MirrorCoordinator.activeRotationMode) {
                RotationMode.AUTO -> R.string.car_rotation_auto
                RotationMode.PHONE -> R.string.car_rotation_phone
                RotationMode.PORTRAIT -> R.string.car_rotation_portrait
                RotationMode.LANDSCAPE -> R.string.car_rotation_landscape
            }
        )
        return carContext.getString(
            if (selfDrawnActive()) R.string.car_rotation_car_only
            else R.string.car_rotation_needs_self_drawn,
            value
        )
    }

    private fun scaleSubtitle(): String =
        if (selfDrawnActive()) MirrorCoordinator.requestedScale.name
        else carContext.getString(R.string.car_scale_needs_self_drawn)

    private fun cyclePipeline() {
        if (MirrorCoordinator.isProjectionReady) {
            CarToast.makeText(
                carContext,
                carContext.getString(R.string.car_stop_before_renderer),
                CarToast.LENGTH_SHORT
            ).show()
            return
        }
        val next = when (ScreenOffController.pipelineMode) {
            ScreenOffController.PipelineMode.AUTO_MIRROR -> ScreenOffController.PipelineMode.SELF_DRAWN
            ScreenOffController.PipelineMode.SELF_DRAWN,
            ScreenOffController.PipelineMode.OWN_CONTENT -> ScreenOffController.PipelineMode.AUTO_MIRROR
        }
        if (!MirrorCoordinator.setPipelineMode(next)) {
            CarToast.makeText(
                carContext,
                carContext.getString(R.string.car_renderer_unavailable),
                CarToast.LENGTH_SHORT
            ).show()
            return
        }
        invalidate()
    }

    private fun cycleRotation() {
        val next = when (MirrorCoordinator.activeRotationMode) {
            RotationMode.AUTO -> RotationMode.LANDSCAPE
            RotationMode.LANDSCAPE -> RotationMode.PORTRAIT
            RotationMode.PORTRAIT -> RotationMode.PHONE
            RotationMode.PHONE -> RotationMode.AUTO
        }
        MirrorCoordinator.setRotationMode(next)
        if (!selfDrawnActive() && next != RotationMode.AUTO && next != RotationMode.PHONE) {
            CarToast.makeText(
                carContext,
                carContext.getString(R.string.car_needs_self_drawn_rotation),
                CarToast.LENGTH_LONG
            ).show()
        }
        invalidate()
    }

    private fun cycleScale() {
        val modes = ScaleMode.entries
        val next = modes[(modes.indexOf(MirrorCoordinator.requestedScale) + 1) % modes.size]
        MirrorCoordinator.setScaleMode(next)
        if (!selfDrawnActive() && next != ScaleMode.FIT) {
            CarToast.makeText(
                carContext,
                carContext.getString(R.string.car_scale_requires_self_drawn, next.name),
                CarToast.LENGTH_SHORT
            ).show()
        }
        invalidate()
    }
}
