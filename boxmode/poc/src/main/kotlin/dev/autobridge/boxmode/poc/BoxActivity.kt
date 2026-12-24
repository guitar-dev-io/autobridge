package dev.autobridge.boxmode.poc

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import dev.autobridge.design.CarLook

/** The phone side: how to connect, what is happening, and a live preview of the Box Mode screen. */
class BoxActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var address: EditText
    private lateinit var start: LinearLayout
    private lateinit var stop: Button
    private lateinit var approve: Button

    /** How to connect again once the user approves the head unit; the last way they chose. */
    private var lastLink: (() -> Intent)? = null
    private val refresh: () -> Unit = ::refresh

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val look = CarLook.current()
        val pad = (12 * resources.displayMetrics.density).toInt()
        status = TextView(this).apply { textSize = 16f; setTextColor(look.text); setPadding(0, 0, 0, pad) }
        approve = button(R.string.approve) {
            val pending = BoxState.status as? LinkStatus.NeedsApproval ?: return@button
            ApprovedHeadUnits(this).approve(pending.fingerprint)
            startForegroundService((lastLink ?: { ProjectionService.listen(this) })())
        }
        stop = button(R.string.link_stop) { stopService(Intent(this, ProjectionService::class.java)) }
        address = EditText(this).apply {
            setHint(R.string.link_address_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(look.text)
            setHintTextColor(look.textSecondary)
            textSize = 16f
        }
        val half = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
        start = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(context).apply {
                addView(button(R.string.link_usb) { useUsb() }, half)
                addView(button(R.string.link_listen) { connect { ProjectionService.listen(this@BoxActivity) } }, half)
            })
            addView(LinearLayout(context).apply {
                addView(address, half)
                addView(button(R.string.link_connect) { connectToAddress() })
            })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(look.background)
            setPadding(pad, pad, pad, pad)
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION") // The replacement needs API 30; minSdk is 29.
                view.setPadding(
                    pad + insets.systemWindowInsetLeft, pad + insets.systemWindowInsetTop,
                    pad + insets.systemWindowInsetRight, pad + insets.systemWindowInsetBottom
                )
                insets
            }
            addView(status)
            addView(approve)
            addView(stop)
            addView(start, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(BoxRootView(context, resources.displayMetrics.densityDpi), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
    }

    override fun onStart() {
        super.onStart()
        BoxState.observe(refresh)
        refresh()
    }

    override fun onStop() {
        BoxState.unobserve(refresh)
        super.onStop()
    }

    private fun button(text: Int, onClick: () -> Unit) = Button(this).apply {
        setText(text)
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun connect(intent: () -> Intent) {
        lastLink = intent
        startForegroundService(intent())
    }

    private fun connectToAddress() {
        val text = address.text.toString().trim()
        val host = text.substringBeforeLast(':')
        val port = text.substringAfterLast(':', "").toIntOrNull()
        if (host.isEmpty() || port == null || port !in 1..65535) {
            address.error = getString(R.string.link_address_bad)
            return
        }
        connect { ProjectionService.connect(this, host, port) }
    }

    private fun useUsb() {
        val usb = getSystemService(UsbManager::class.java)
        val accessory = UsbLink.find(usb)
        if (accessory == null) {
            BoxState.status = LinkStatus.NoUsb
            return
        }
        if (usb.hasPermission(accessory)) return connect { ProjectionService.usb(this) }
        val answer = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                unregisterReceiver(this)
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connect { ProjectionService.usb(this@BoxActivity) }
                else BoxState.status = LinkStatus.UsbDenied
            }
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(answer, IntentFilter(USB_ANSWER), RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(answer, IntentFilter(USB_ANSWER))
        // Mutable because the system adds the answer to it; explicit to this package for that reason.
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        usb.requestPermission(accessory, PendingIntent.getBroadcast(this, 0, Intent(USB_ANSWER).setPackage(packageName), mutable))
    }

    private fun refresh() {
        val now = BoxState.status
        status.text = when (now) {
            LinkStatus.Idle -> getString(R.string.status_idle)
            is LinkStatus.Listening -> getString(R.string.status_listening, now.port)
            LinkStatus.Connecting -> getString(R.string.status_connecting)
            is LinkStatus.Connected -> getString(if (now.projecting) R.string.status_projecting else R.string.status_connected, now.car)
            is LinkStatus.Retrying -> getString(R.string.status_retry, now.seconds)
            LinkStatus.GaveUp -> getString(R.string.status_gave_up)
            LinkStatus.CarEnded -> getString(R.string.status_car_ended)
            LinkStatus.Refused -> getString(R.string.status_refused)
            is LinkStatus.Unsupported -> getString(R.string.status_unsupported, now.what)
            LinkStatus.NoUsb -> getString(R.string.status_no_usb)
            LinkStatus.UsbDenied -> getString(R.string.status_usb_denied)
            LinkStatus.NoCertificate -> getString(R.string.status_no_certificate)
            is LinkStatus.NeedsApproval -> getString(R.string.status_new_head_unit, now.fingerprint.chunked(4).joinToString(" "))
        }
        val active = now is LinkStatus.Listening || now == LinkStatus.Connecting || now is LinkStatus.Connected || now is LinkStatus.Retrying
        stop.visibility = if (active) android.view.View.VISIBLE else android.view.View.GONE
        start.visibility = if (active) android.view.View.GONE else android.view.View.VISIBLE
        approve.visibility = if (now is LinkStatus.NeedsApproval) android.view.View.VISIBLE else android.view.View.GONE
    }

    private companion object {
        const val USB_ANSWER = "dev.autobridge.boxmode.poc.USB_PERMISSION"
    }
}
