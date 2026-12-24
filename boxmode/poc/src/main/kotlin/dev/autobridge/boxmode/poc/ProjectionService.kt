package dev.autobridge.boxmode.poc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import dev.autobridge.boxmode.input.CarTouch
import dev.autobridge.boxmode.input.TouchAction
import dev.autobridge.boxmode.safety.VehicleSignals
import dev.autobridge.boxmode.session.AudioSink
import dev.autobridge.boxmode.session.EndReason
import dev.autobridge.boxmode.session.HeadUnitCapabilities
import dev.autobridge.boxmode.session.ProjectionSession
import dev.autobridge.boxmode.session.ReconnectPolicy
import dev.autobridge.boxmode.session.VideoMode
import kotlin.concurrent.thread

/** Owns the connection: opens the link, runs one session at a time, and reconnects when that can help. */
class ProjectionService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AutoBridgeBox:projection").apply { setReferenceCounted(false) }
    }

    // Main thread only. [run] tells callbacks of an abandoned attempt from the current one.
    private var run = 0
    private var link: Link? = null
    private var policy = ReconnectPolicy()
    private var session: ProjectionSession? = null
    private var screen: CarScreen? = null
    private var tone: TonePlayer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        disconnect()
        link = when (intent?.action) {
            LISTEN -> ListenLink(PORT)
            CONNECT -> ConnectLink(intent.getStringExtra(HOST).orEmpty(), intent.getIntExtra(PORT_EXTRA, PORT))
            USB -> UsbLink(this)
            WIRELESS -> WirelessLink.to(this, intent.getStringExtra(HOST).orEmpty())
            else -> null
        }
        if (link == null) finish(LinkStatus.Idle) else {
            policy = ReconnectPolicy()
            wakeLock.acquire(MAX_DRIVE_MS)
            open()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Still set only when the user disconnected; otherwise the status already says what ended it.
        if (link != null) BoxState.status = LinkStatus.Idle
        disconnect()
        super.onDestroy()
    }

    private fun open() {
        val link = link ?: return
        val current = ++run
        BoxState.status = link.waitingStatus
        thread(name = "box-link") {
            val opened = runCatching {
                val identity = Identity.load()
                link.open() to identity
            }
            main.post {
                val (transport, identity) = opened.getOrElse { error ->
                    Log.i(TAG, "link: $error")
                    if (current == run) {
                        if (error is LinkUnavailable) finish(error.status) else ended(EndReason.LinkLost(error.toString()))
                    }
                    return@post
                }
                if (current != run) return@post transport.close()
                Log.i(TAG, "link up: ${transport.name}")
                BoxState.status = LinkStatus.Connecting
                session = ProjectionSession(transport, identity, ApprovedHeadUnits(this), Build.MODEL, Events(current)) { Log.i(TAG, it) }
                    .also { it.start() }
            }
        }
    }

    private fun ended(reason: EndReason) {
        closeSession()
        val wait = policy.nextDelayMs(reason)
        if (wait != null) {
            val current = ++run
            BoxState.status = LinkStatus.Retrying(wait / 1000)
            main.postDelayed({ if (current == run) open() }, wait)
            return
        }
        finish(
            when (reason) {
                EndReason.Stopped -> LinkStatus.Idle
                EndReason.HeadUnitSaidBye -> LinkStatus.CarEnded
                is EndReason.AuthRefused -> LinkStatus.Refused
                is EndReason.HeadUnitNotTrusted -> reason.fingerprint?.let(LinkStatus::NeedsApproval) ?: LinkStatus.NoCertificate
                is EndReason.Unsupported -> LinkStatus.Unsupported(reason.what)
                is EndReason.LinkLost -> LinkStatus.GaveUp
            }
        )
    }

    private fun finish(status: LinkStatus) {
        run++
        link = null
        BoxState.status = status
        if (wakeLock.isHeld) wakeLock.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun disconnect() {
        run++
        link?.cancel()
        link = null
        closeSession()
        if (wakeLock.isHeld) wakeLock.release()
    }

    private fun closeSession() {
        closeScreen()
        tone?.stop()
        tone = null
        session?.stop()
        session = null
        BoxState.onToneButton = {}
        BoxState.tone = Tone.NEEDS_CAR
        // What this car said about being parked says nothing about the next connection.
        BoxState.signals = VehicleSignals()
    }

    private fun closeScreen() {
        screen?.close()
        screen = null
    }

    /** Hands session events to the main thread, and drops those of a session that was replaced. */
    private inner class Events(private val current: Int) : ProjectionSession.Listener {
        private var car = ""

        private fun onMain(block: () -> Unit) { main.post { if (current == run) block() } }

        override fun onConnected(capabilities: HeadUnitCapabilities) = onMain {
            policy.onConnected()
            car = capabilities.name
            BoxState.status = LinkStatus.Connected(car, projecting = false)
            if (capabilities.mediaAudio != null) BoxState.tone = Tone.READY
            BoxState.onToneButton = {
                if (BoxState.tone == Tone.READY) {
                    BoxState.tone = Tone.WAITING
                    session?.requestAudio()
                } else {
                    session?.releaseAudio()
                    stopTone()
                }
            }
        }

        override fun onVideoStart(mode: VideoMode) = onMain {
            closeScreen()
            val session = session ?: return@onMain
            val started = runCatching {
                CarScreen(this@ProjectionService, mode, session::sendCodecConfig, session::sendVideo) { onMain { ended(EndReason.LinkLost("the car screen failed")) } }
            }
            screen = started.getOrNull()
            started.exceptionOrNull()?.let {
                Log.w(TAG, "no car screen", it)
                return@onMain ended(EndReason.Unsupported("${mode.width}x${mode.height} H.264"))
            }
            BoxState.status = LinkStatus.Connected(car, projecting = true)
        }

        override fun onVideoStop() = onMain {
            closeScreen()
            BoxState.status = LinkStatus.Connected(car, projecting = false)
        }

        override fun onKeyFrameNeeded() = onMain { screen?.requestKeyFrame() }
        override fun onTouch(touch: CarTouch) = onMain {
            if (touch.action != TouchAction.MOVE) Log.d(TAG, "touch $touch")
            screen?.touch(touch)
        }

        override fun onKey(keycode: Int, down: Boolean) = onMain { if (down) BoxState.home() }
        override fun onVehicle(signals: VehicleSignals) = onMain { BoxState.signals = signals }

        override fun onAudio(playing: Boolean, sink: AudioSink) = onMain {
            stopTone()
            if (!playing) return@onMain
            tone = session?.let { TonePlayer(sink, it::sendAudio) }
            BoxState.tone = Tone.PLAYING
        }

        private fun stopTone() {
            tone?.stop()
            tone = null
            BoxState.tone = Tone.READY
        }

        override fun onEnded(reason: EndReason) = onMain { ended(reason) }
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, BoxActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_directions)
            .setContentTitle(getString(R.string.app_name))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val PORT = 5277
        private const val LISTEN = "listen"
        private const val CONNECT = "connect"
        private const val USB = "usb"
        private const val WIRELESS = "wireless"
        private const val HOST = "host"
        private const val PORT_EXTRA = "port"
        private const val CHANNEL = "link"
        private const val MAX_DRIVE_MS = 12 * 60 * 60 * 1000L

        private fun intent(context: Context, action: String) = Intent(context, ProjectionService::class.java).setAction(action)
        fun listen(context: Context) = intent(context, LISTEN)
        fun usb(context: Context) = intent(context, USB)
        fun wireless(context: Context, bluetoothAddress: String) = intent(context, WIRELESS).putExtra(HOST, bluetoothAddress)
        fun connect(context: Context, host: String, port: Int) = intent(context, CONNECT).putExtra(HOST, host).putExtra(PORT_EXTRA, port)
    }
}
