package dev.autobridge.legacylink

import android.content.Context

/** Release builds have no simulator endpoint. See the debug source set. */
@Suppress("UNUSED_PARAMETER")
internal object SimulatorTransport {
    const val AVAILABLE = false
    val isClientConnected = false

    fun start(context: Context) = Unit
}
