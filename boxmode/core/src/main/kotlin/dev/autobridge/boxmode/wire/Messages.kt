package dev.autobridge.boxmode.wire

/** Message ids and enum values used on the wire. */
internal object Ids {
    // Control channel (0)
    const val VERSION_REQUEST = 1
    const val VERSION_RESPONSE = 2
    const val TLS = 3
    const val AUTH_COMPLETE = 4
    const val DISCOVERY_REQUEST = 5
    const val DISCOVERY_RESPONSE = 6
    const val CHANNEL_OPEN_REQUEST = 7
    const val CHANNEL_OPEN_RESPONSE = 8
    const val CHANNEL_CLOSE = 9
    const val PING_REQUEST = 11
    const val PING_RESPONSE = 12
    const val BYE_REQUEST = 15
    const val BYE_RESPONSE = 16
    const val AUDIO_FOCUS_REQUEST = 18
    const val AUDIO_FOCUS = 19

    // Media channels
    const val MEDIA_DATA = 0
    const val MEDIA_CODEC_CONFIG = 1
    const val MEDIA_SETUP = 0x8000
    const val MEDIA_START = 0x8001
    const val MEDIA_STOP = 0x8002
    const val MEDIA_CONFIG = 0x8003
    const val MEDIA_ACK = 0x8004
    const val VIDEO_FOCUS_REQUEST = 0x8007
    const val VIDEO_FOCUS = 0x8008

    // Input and sensor channels
    const val INPUT_REPORT = 0x8001
    const val KEY_BINDING_REQUEST = 0x8002
    const val SENSOR_REQUEST = 0x8001
    const val SENSOR_BATCH = 0x8003
}

internal object Codecs {
    const val PCM = 1
    const val H264 = 3
}

/** Sensors Box Mode asks for: what the safety gate needs, and night mode. */
internal object Sensors {
    const val SPEED = 3
    const val PARKING_BRAKE = 7
    const val GEAR = 8
    const val NIGHT = 10
    const val DRIVING_STATUS = 13
    const val GEAR_PARK = 101
}

internal object Focus {
    const val VIDEO_PROJECTED = 1
    const val VIDEO_PROJECTED_NO_INPUT = 4
    const val AUDIO_REQUEST_GAIN = 1
    const val AUDIO_REQUEST_RELEASE = 4

    /** The audio focus states that let media play: gain, transient gain, media only. */
    val AUDIO_MAY_PLAY = setOf(1, 2, 6)
}
