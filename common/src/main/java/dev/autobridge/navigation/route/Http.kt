package dev.autobridge.navigation.route

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CoroutineScope

/** The one request shape routing and search need. Replaceable in tests. */
fun interface HttpClient {
    /** Returns status and body. A null [body] is a GET. */
    suspend fun send(url: String, body: String?): Pair<Int, String>
}

class UrlConnectionClient(private val userAgent: String) : HttpClient {
    override suspend fun send(url: String, body: String?): Pair<Int, String> =
        suspendCancellableCoroutine { continuation ->
            val connection = try {
                URL(url).openConnection() as HttpURLConnection
            } catch (error: IOException) {
                continuation.resumeWithException(error)
                return@suspendCancellableCoroutine
            }
            // Cancelling the coroutine drops the socket, so a superseded request stops at once.
            val job = CoroutineScope(Dispatchers.IO).launch {
                try {
                    connection.connectTimeout = TIMEOUT_MS
                    connection.readTimeout = TIMEOUT_MS
                    connection.setRequestProperty("User-Agent", userAgent)
                    if (body != null) {
                        connection.requestMethod = "POST"
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", "application/json")
                        connection.outputStream.use { it.write(body.toByteArray()) }
                    }
                    val status = connection.responseCode
                    val stream = if (status >= 400) connection.errorStream else connection.inputStream
                    val out = ByteArrayOutputStream()
                    stream?.use { input ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (out.size() + read > MAX_BYTES) throw IOException("response too large")
                            out.write(buffer, 0, read)
                        }
                    }
                    continuation.resume(status to out.toString("UTF-8"))
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                } finally {
                    connection.disconnect()
                }
            }
            continuation.invokeOnCancellation {
                job.cancel()
                CoroutineScope(Dispatchers.IO).launch { connection.disconnect() }
            }
        }

    private companion object {
        const val TIMEOUT_MS = 15_000
        const val MAX_BYTES = 8 * 1024 * 1024
    }
}
