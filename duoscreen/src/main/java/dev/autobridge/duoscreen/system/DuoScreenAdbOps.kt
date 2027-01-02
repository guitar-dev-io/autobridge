package dev.autobridge.duoscreen.system

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import dev.autobridge.duoscreen.DuoLog
import dev.autobridge.shizuku.AdbHelperTools
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbPairingRequiredException
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Duo Screen's privileged ops through this phone's own **Wireless debugging**, with neither
 * Shizuku nor root: AutoBridge pairs with the phone's adbd once (a six-digit code, see
 * [DuoScreenAdbPairing]), connects to it, and starts a helper that runs as the shell user, the
 * same user Shizuku lends.
 *
 * ADB is only how the helper gets started. It then runs on its own and is reached over binder
 * ([DuoScreenAdbRelayOps], which does all the ops), so Wireless debugging may go off afterwards, as
 * it does whenever the phone leaves its Wi-Fi - which a phone in a car does. It ends when the
 * phone restarts, or when debugging is turned off altogether; [start] has to be run again then (one
 * tap: Connect). The pairing itself is kept.
 *
 * Experimental: added alongside Shizuku and root, which it does not change.
 */
object DuoScreenAdbOps : DuoScreenPrivilegedOps by DuoScreenAdbRelayOps {
    private const val TAG = "AutoBridgeDuoAdb"

    /** How long to look for Wireless debugging on the network before calling it off. */
    private const val CONNECT_TIMEOUT_MS = 10_000L

    /** The helper hands its binder over once it is up; app_process starts in well under this. */
    private const val START_TIMEOUT_MS = 15_000L

    private const val DONE_CHECK_MS = 100L

    /** Why [start] did not bring the helper up, for the setup screen to say the right thing. */
    enum class Result {
        READY,
        NEEDS_PAIRING,
        WIRELESS_DEBUGGING_OFF,
        /**
         * Wireless debugging is on, but not found on this network, as happens on a car's Wi-Fi.
         * Opening Developer options again would not help: callers must not send the user there.
         */
        UNREACHABLE,
        FAILED,
    }

    @Volatile
    var lastError: String? = null
        private set

    private var manager: Manager? = null

    private val startLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Connects to Wireless debugging and starts the helper, unless it is already running. Blocks
     * for up to [CONNECT_TIMEOUT_MS] + [START_TIMEOUT_MS]; never call it on the main thread.
     */
    fun start(context: Context): Result = synchronized(startLock) {
        // A helper left by an earlier version of the app lacks the newer controls: start a new one,
        // which takes its place.
        if (isAvailable && AdbHelperTools.isReady) return Result.READY
        val app = context.applicationContext
        val connected = connect(app)
        // A helper from before this app was restarted finds it again within seconds, with or
        // without Wireless debugging.
        if (isAvailable && AdbHelperTools.isReady) return ready()
        if (connected != Result.READY) return connected
        // In its own session and with no stream of ADB's open, so that it outlives the connection.
        // The wait lets it get there: adbd ends whatever is still in the command's own session
        // when the command returns.
        val command = "CLASSPATH='${app.applicationInfo.sourceDir}' setsid /system/bin/app_process /system/bin " +
            "${DuoScreenRootServer::class.java.name} ${app.packageName} ${app.applicationInfo.uid} " +
            "</dev/null >/dev/null 2>&1 & sleep 1; echo started"
        // The helper reaching the app is the answer: some phones never report the end of a command
        // that leaves a process running, and that read as a failure with the helper already up.
        val ran = runShell(app, command, START_TIMEOUT_MS) { isAvailable && AdbHelperTools.isReady }
        if (ran.result != Result.READY) return ran.result
        if (!DuoScreenAdbRelayOps.awaitRelay(START_TIMEOUT_MS, needsTools = true)) {
            lastError = "helper did not start"
            DuoLog.w(TAG, "ADB helper did not start (${ran.output.trim()})")
            return Result.FAILED
        }
        ready()
    }

    private fun ready(): Result {
        lastError = null
        runCatching { manager?.disconnect() }
        DuoLog.i(TAG, "ADB helper running as the shell user")
        return Result.READY
    }

    /** Connects to Wireless debugging unless already connected. Hold [startLock]. */
    private fun connect(app: Context): Result {
        val adb = runCatching { manager(app) }.getOrElse { error ->
            lastError = error.message
            DuoLog.w(TAG, "Could not set up the ADB key", error)
            return Result.FAILED
        }
        if (adb.isConnected) return Result.READY
        val connected = try {
            adb.connectTls(app, CONNECT_TIMEOUT_MS)
        } catch (e: AdbPairingRequiredException) {
            lastError = "pairing required"
            DuoLog.i(TAG, "Wireless debugging found, but AutoBridge is not paired yet")
            return Result.NEEDS_PAIRING
        } catch (e: InterruptedException) {
            lastError = "Wireless debugging not found"
            DuoLog.i(TAG, "Wireless debugging not found on the network within ${CONNECT_TIMEOUT_MS} ms")
            return notFound(app)
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            DuoLog.w(TAG, "Could not connect to Wireless debugging", e)
            return Result.FAILED
        }
        if (!connected && !adb.isConnected) {
            lastError = "Wireless debugging not found"
            return notFound(app)
        }
        return Result.READY
    }

    /** Off, or on and still not found. A phone that hides the setting counts as off. */
    private fun notFound(app: Context): Result =
        if (Settings.Global.getInt(app.contentResolver, "adb_wifi_enabled", 0) == 1) {
            Result.UNREACHABLE
        } else {
            Result.WIRELESS_DEBUGGING_OFF
        }

    /** How [runShell] went; [output] is everything the command printed, when it ran. */
    data class ShellResult(val result: Result, val output: String = "")

    /**
     * Runs one shell command as the shell user, for callers outside Duo Screen (the "show on
     * Android Auto" step). Independent of the helper: it needs only the connection, which is
     * closed again afterwards. Blocks; never call it on the main thread.
     *
     * [isDone] ends the wait early, when the command has shown its effect some other way.
     */
    fun runShell(
        context: Context,
        command: String,
        timeoutMs: Long,
        isDone: () -> Boolean = { false },
    ): ShellResult = synchronized(startLock) {
        val app = context.applicationContext
        val connected = connect(app)
        if (connected != Result.READY) return ShellResult(connected)
        try {
            val stream = manager(app).openStream("exec:$command")
            val output = LinkedBlockingQueue<String>()
            thread(name = "DuoAdbShell", isDaemon = true) {
                val text = StringBuilder()
                // Reading ends with an exception when the other side closes first; what was
                // printed before that still counts.
                runCatching { stream.openInputStream().bufferedReader().forEachLine { text.appendLine(it) } }
                output.put(text.toString())
            }
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            var text: String? = null
            while (text == null && SystemClock.elapsedRealtime() < deadline) {
                text = output.poll(DONE_CHECK_MS, TimeUnit.MILLISECONDS) ?: if (isDone()) "" else null
            }
            runCatching { stream.close() }
            if (text == null) {
                lastError = "the command did not finish"
                return ShellResult(Result.FAILED)
            }
            lastError = null
            return ShellResult(Result.READY, text)
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            DuoLog.w(TAG, "Could not run a command over ADB", e)
            return ShellResult(Result.FAILED)
        } finally {
            runCatching { manager?.disconnect() }
        }
    }

    /** [start] on a worker thread; [onDone] gets the outcome on the main thread. */
    fun startAsync(context: Context, onDone: (Result) -> Unit = {}) {
        val app = context.applicationContext
        thread(name = "DuoAdbStart", isDaemon = true) {
            val result = start(app)
            mainHandler.post { onDone(result) }
        }
    }

    /** [UNREACHABLE]: that dialog is gone, and a newer one listens on another port. */
    enum class PairResult { PAIRED, REJECTED, UNREACHABLE }

    /**
     * Pairs with Wireless debugging's "Pair device with pairing code" dialog listening on [port].
     * Blocks; never call it on the main thread. The key is kept, so this is done once.
     */
    fun pair(context: Context, host: String, port: Int, code: String): PairResult {
        val adb = manager(context.applicationContext)
        return try {
            if (adb.pair(host, port, code.trim())) PairResult.PAIRED else PairResult.REJECTED
        } catch (e: java.net.ConnectException) {
            lastError = "the pairing dialog was closed"
            DuoLog.i(TAG, "Nothing listens on $host:$port any more")
            PairResult.UNREACHABLE
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            DuoLog.w(TAG, "Pairing on $host:$port failed", e)
            PairResult.REJECTED
        }
    }

    /** Ends the helper. */
    fun stop() = DuoScreenAdbRelayOps.endHelper()

    @Synchronized
    private fun manager(context: Context): Manager =
        manager ?: Manager(context).also { manager = it }

    /**
     * The ADB key AutoBridge pairs with: an RSA key and the self-signed certificate TLS carries it
     * in (adbd checks the key, not the certificate). Made once and kept in app-private storage, so
     * the pairing survives restarts.
     */
    private class Manager(context: Context) : AbsAdbConnectionManager() {
        private val privateKey: PrivateKey
        private val certificate: Certificate

        init {
            setApi(Build.VERSION.SDK_INT)
            setHostAddress("127.0.0.1")
            setTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val dir = File(context.filesDir, "duo_adb").apply { mkdirs() }
            val keyFile = File(dir, "adbkey.pk8")
            val certFile = File(dir, "adbkey.crt")
            val loaded = runCatching {
                val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                val cert = CertificateFactory.getInstance("X.509").generateCertificate(certFile.inputStream())
                key to cert
            }.getOrNull()
            if (loaded != null) {
                privateKey = loaded.first
                certificate = loaded.second
            } else {
                val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
                val name = X500Name("CN=AutoBridge")
                val now = System.currentTimeMillis()
                val holder = JcaX509v3CertificateBuilder(
                    name,
                    BigInteger.valueOf(now),
                    Date(now - 86_400_000L),
                    Date(now + 30L * 365 * 86_400_000L),
                    name,
                    pair.public,
                ).build(JcaContentSignerBuilder("SHA256withRSA").build(pair.private))
                privateKey = pair.private
                certificate = JcaX509CertificateConverter().getCertificate(holder)
                keyFile.writeBytes(privateKey.encoded)
                certFile.writeBytes(certificate.encoded)
            }
        }

        override fun getPrivateKey(): PrivateKey = privateKey
        override fun getCertificate(): Certificate = certificate
        override fun getDeviceName(): String = "AutoBridge"
    }
}
