package dev.autobridge.aareceiver

/** The two pictures a phone can be asked for. */
enum class DisplayRole { MAIN, CLUSTER }

/** The frame sizes the protocol defines, landscape and portrait. [code] is the wire value. */
enum class VideoResolution(val code: Int, val width: Int, val height: Int) {
    P480(1, 800, 480),
    P720(2, 1280, 720),
    P1080(3, 1920, 1080),
    P720_PORTRAIT(6, 720, 1280),
    P1080_PORTRAIT(7, 1080, 1920),
}

/** Which look the phone draws in. [AUTO] follows the night sensor, which can change mid-session. */
enum class ProjectionTheme(val code: Int) { AUTO(0), LIGHT(1), DARK(2) }

/** Space, in frame pixels, the phone keeps its cards and the map's logo out of. */
data class ContentInsets(val top: Int = 0, val bottom: Int = 0, val left: Int = 0, val right: Int = 0)

/**
 * One offered picture. No margins are ever asked for: the frame is always shown whole, so the map's
 * logo and attribution, which the phone draws into it, are never cut off.
 */
data class VideoSpec(
    val resolution: VideoResolution,
    val density: Int,
    val sixtyFps: Boolean = false,
    val theme: ProjectionTheme = ProjectionTheme.AUTO,
    val insets: ContentInsets = ContentInsets(),
)

/**
 * What this head unit tells the phone it is.
 *
 * [cluster] null leaves the secondary display out, which is a stock single-display session.
 */
data class ReceiverConfig(
    val main: VideoSpec = VideoSpec(VideoResolution.P720, density = 160),
    val cluster: VideoSpec? = VideoSpec(VideoResolution.P480, density = 140),
    val name: String = "AutoBridge",
    val driverOnRight: Boolean = false,
)

/** Service ids; a channel has the id of the service opened on it. */
internal object Services {
    const val CONTROL = 0
    const val SENSOR = 1
    const val MAIN_VIDEO = 2
    const val MAIN_INPUT = 3
    const val SYSTEM_AUDIO = 4
    const val CLUSTER_VIDEO = 5
    const val CLUSTER_INPUT = 6
    const val NAVIGATION = 7
}

/** The service discovery response. */
internal object Discovery {
    const val CODEC_PCM = 1
    const val CODEC_H264 = 3
    const val SENSOR_NIGHT = 10
    const val SENSOR_DRIVING_STATUS = 13
    private const val AUDIO_SYSTEM = 2
    private const val TOUCH_CAPACITIVE = 1
    private const val NAVIGATION_ENUM = 2

    /** The only keys a cluster display takes: the wheel's OK button and the rotary. */
    val CLUSTER_KEYS = listOf(23, 65536)
    private val MAIN_KEYS = listOf(3, 4, 23, 65536)

    fun response(config: ReceiverConfig): ByteArray = proto {
        service(Services.SENSOR) {
            message(2) {
                message(1) { int(1, SENSOR_DRIVING_STATUS) }
                message(1) { int(1, SENSOR_NIGHT) }
            }
        }
        service(Services.MAIN_VIDEO) { videoSink(config.main, DisplayRole.MAIN) }
        service(Services.MAIN_INPUT) {
            message(4) {
                packed(1, MAIN_KEYS)
                message(2) {
                    int(1, config.main.resolution.width)
                    int(2, config.main.resolution.height)
                    int(3, TOUCH_CAPACITIVE)
                }
                int(5, DisplayRole.MAIN.ordinal)
            }
        }
        // Interface sounds only. Media and guidance sinks are left out, so music and spoken
        // directions keep playing from the phone (or whatever it is paired with), untouched.
        service(Services.SYSTEM_AUDIO) {
            message(3) {
                int(1, CODEC_PCM)
                int(2, AUDIO_SYSTEM)
                message(3) { int(1, 16_000); int(2, 16); int(3, 1) }
            }
        }
        config.cluster?.let { cluster ->
            service(Services.CLUSTER_VIDEO) { videoSink(cluster, DisplayRole.CLUSTER) }
            // A display without an input service of its own is refused by the phone; no touchscreen
            // is offered, because the phone does not take touches for a cluster display.
            service(Services.CLUSTER_INPUT) {
                message(4) { packed(1, CLUSTER_KEYS); int(5, DisplayRole.CLUSTER.ordinal) }
            }
        }
        service(Services.NAVIGATION) { message(8) { int(1, 1_000); int(2, NAVIGATION_ENUM) } }
        string(2, config.name)
        string(3, config.name)
        string(4, YEAR)
        string(5, VEHICLE_ID)
        int(6, if (config.driverOnRight) 1 else 0)
        string(7, config.name)
        string(8, config.name)
        string(9, BUILD)
        string(10, BUILD)
        string(14, config.name)
        message(17) {
            string(1, config.name)
            string(2, config.name)
            string(3, YEAR)
            string(4, VEHICLE_ID)
            string(5, config.name)
            string(6, config.name)
            string(7, BUILD)
            string(8, BUILD)
        }
    }

    private const val YEAR = "2026"
    private const val VEHICLE_ID = "autobridge-secondary-projection"
    private const val BUILD = "1"

    private fun ProtoWriter.service(id: Int, body: ProtoWriter.() -> Unit) = message(1) { int(1, id); body() }

    private fun ProtoWriter.videoSink(spec: VideoSpec, role: DisplayRole) = message(3) {
        int(1, CODEC_H264)
        message(4) {
            int(1, spec.resolution.code)
            int(2, if (spec.sixtyFps) 1 else 2)
            int(3, 0)
            int(4, 0)
            int(5, spec.density)
            int(10, CODEC_H264)
            message(11) {
                message(2) {
                    int(1, spec.insets.top)
                    int(2, spec.insets.bottom)
                    int(3, spec.insets.left)
                    int(4, spec.insets.right)
                }
                int(4, spec.theme.code)
            }
        }
        bool(5, true)
        int(6, role.ordinal)
        int(7, role.ordinal)
    }
}
