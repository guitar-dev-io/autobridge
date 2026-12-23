package dev.autobridge.settings

/** User-facing automation knobs inspired by ScreenOnAuto's documented feature set. */
enum class AutoDimDelay(val seconds: Int) {
    OFF(0),
    SECONDS_15(15),
    SECONDS_30(30),
    SECONDS_60(60),
    SECONDS_120(120);

    companion object {
        fun fromSeconds(seconds: Int): AutoDimDelay =
            entries.firstOrNull { it.seconds == seconds } ?: OFF
    }

    fun next(): AutoDimDelay = entries[(ordinal + 1) % entries.size]
}

/**
 * Runtime mirror settings. [SettingsStore] is the durable backing store; keeping these values in
 * memory means projection and car callbacks do not perform disk I/O on their hot paths.
 */
object MirrorSettings {
    @Volatile
    var preventScreenSleep: Boolean = true

    @Volatile
    var autoDimDelay: AutoDimDelay = AutoDimDelay.OFF

    /** Opt-in ScreenOnAuto-style panel-only power-off when auto-dim fires. */
    @Volatile
    var screenOffOnAutoDim: Boolean = false

    /** Opt-in privileged pointer injection when a raw pointer source is available. */
    @Volatile
    var realTouchEnabled: Boolean = false

    @Volatile
    var stopOnDisconnect: Boolean = false

    @Volatile
    var autoLaunchLastApp: Boolean = false

    @Volatile
    var autoStartMirror: Boolean = false

    /** Active per-app FPS target; null falls back to the vehicle profile/default renderer rate. */
    @Volatile
    var preferredFps: Int? = null
}
