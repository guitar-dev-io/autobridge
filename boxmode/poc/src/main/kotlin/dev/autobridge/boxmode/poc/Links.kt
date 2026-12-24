package dev.autobridge.boxmode.poc

import android.content.Context
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import dev.autobridge.boxmode.session.SocketTransport
import dev.autobridge.boxmode.session.Transport
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** The link cannot open until the user does something, so trying again by itself is no use. */
class LinkUnavailable(val status: LinkStatus) : IOException("$status")

/** One way to reach a head unit. [open] blocks; [cancel] makes it give up, from any thread. */
interface Link {
    val waitingStatus: LinkStatus get() = LinkStatus.Connecting
    @Throws(IOException::class) fun open(): Transport
    fun cancel() {}
}

/** Waits for the head unit to connect, as desktop head units do. */
class ListenLink(private val port: Int) : Link {
    override val waitingStatus = LinkStatus.Listening(port)
    @Volatile private var server: ServerSocket? = null

    override fun open(): Transport = ServerSocket().use {
        server = it
        it.reuseAddress = true
        it.bind(InetSocketAddress(port), 1)
        SocketTransport(it.accept())
    }

    override fun cancel() { runCatching { server?.close() } }
}

/** Connects to a head unit that is already on the same network. */
class ConnectLink(private val host: String, private val port: Int) : Link {
    @Volatile private var socket: Socket? = null

    override fun open(): Transport {
        val next = Socket().also { socket = it }
        try {
            next.connect(InetSocketAddress(host, port), 8_000)
        } catch (error: IOException) {
            next.close()
            throw error
        }
        return SocketTransport(next)
    }

    override fun cancel() { runCatching { socket?.close() } }
}

/**
 * The car as a USB host that switched this phone into accessory mode. Opening it needs only
 * Android's own per-accessory permission dialog; no debugging is involved.
 */
class UsbLink(context: Context) : Link {
    private val usb = context.getSystemService(UsbManager::class.java)

    override fun open(): Transport {
        val accessory = find(usb) ?: throw IOException("no car on USB")
        // Android forgets the permission when the cable is pulled, so a replug needs the user again.
        if (!usb.hasPermission(accessory)) throw IOException("no permission for the USB accessory")
        val file = usb.openAccessory(accessory) ?: throw IOException("the USB accessory did not open")
        return object : Transport {
            override val name = "usb ${accessory.manufacturer} ${accessory.model}"
            override val input = FileInputStream(file.fileDescriptor)
            override val output = FileOutputStream(file.fileDescriptor)
            override fun close() { runCatching { file.close() } }
        }
    }

    companion object {
        /** The model strings a head unit announces for projection. */
        private val MODELS = setOf("Android Auto", "Android Open Automotive Protocol")
        fun find(usb: UsbManager): UsbAccessory? = usb.accessoryList?.firstOrNull { it.model in MODELS }
    }
}
