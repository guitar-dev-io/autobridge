package dev.autobridge.legacylink

import android.os.Debug
import android.os.Process
import android.os.SystemClock

/** Cheap counters for the diagnostics screen and the simulator: draw time, frames, CPU, memory. */
object LegacyStats {
    data class Snapshot(
        val frames: Long,
        val framesPerSecond: Float,
        val lastDrawMs: Float,
        val maxDrawMs: Float,
        val cpuPercent: Float,
        val memoryMb: Int,
    )

    private var frames = 0L
    private var lastNanos = 0L
    private var maxNanos = 0L
    private var sampleAt = 0L
    private var sampleFrames = 0L
    private var sampleCpu = 0L
    private var fps = 0f
    private var cpu = 0f

    fun frame(nanos: Long) {
        frames++
        lastNanos = nanos
        if (nanos > maxNanos) maxNanos = nanos
    }

    /** Called about once a second while a LegacyLink window is up. */
    fun sample() {
        val now = SystemClock.elapsedRealtime()
        val used = Process.getElapsedCpuTime()
        val span = now - sampleAt
        if (sampleAt > 0 && span > 0) {
            fps = (frames - sampleFrames) * 1000f / span
            cpu = (used - sampleCpu) * 100f / span
        }
        sampleAt = now
        sampleFrames = frames
        sampleCpu = used
    }

    fun snapshot() = Snapshot(
        frames, fps, lastNanos / 1e6f, maxNanos / 1e6f, cpu, (Debug.getPss() / 1024).toInt(),
    )
}
