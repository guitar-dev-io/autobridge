package dev.autobridge.voice

import android.content.Context
import androidx.core.content.edit
import dev.autobridge.logging.StructuredLog
import java.io.File

/**
 * Offline Whisper was removed. A phone that downloaded one of its models on an earlier version
 * still holds it (about 80 MB or more) with nothing left that could use or delete it, so the models
 * directory goes (finished, partial and imported files alike) along with the stored selection.
 */
object ParkedModels {
    private const val MODELS_DIRECTORY = "whisper/models"

    /** Called on every process start; with no directory it is one stat on a background thread. */
    fun remove(context: Context) {
        val app = context.applicationContext
        Thread {
            val freed = delete(File(app.filesDir, MODELS_DIRECTORY)) ?: return@Thread
            app.getSharedPreferences(VoiceSettings.PREFS, Context.MODE_PRIVATE).edit { remove("whisper_model") }
            StructuredLog.i("VOICE", "removed $freed bytes of old whisper models")
        }.start()
    }

    /** Deletes [dir] and returns the bytes its files held, or null when there was nothing there. */
    internal fun delete(dir: File): Long? {
        if (!dir.exists()) return null
        val bytes = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
        dir.deleteRecursively()
        return bytes
    }
}
