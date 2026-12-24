package dev.autobridge.boxmode.poc

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.LinkProperties
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.util.Log
import dev.autobridge.boxmode.session.SocketTransport
import dev.autobridge.boxmode.session.Transport
import dev.autobridge.boxmode.wireless.CarNetwork
import dev.autobridge.boxmode.wireless.Endpoint
import dev.autobridge.boxmode.wireless.JoinResult
import dev.autobridge.boxmode.wireless.NotJoinedException
import dev.autobridge.boxmode.wireless.WifiSecurity
import dev.autobridge.boxmode.wireless.WirelessSetup
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** The paired head units and the Bluetooth link to one. Needs only Android's "nearby devices" permission. */
@SuppressLint("MissingPermission") // The activity asks before any of this runs.
class CarBluetooth(context: Context) {
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter

    val isOn: Boolean get() = adapter?.isEnabled == true

    /** Paired devices known to offer wireless projection, or every paired device when none is known to. */
    fun candidates(): List<BluetoothDevice> {
        val paired = adapter?.bondedDevices.orEmpty().toList()
        return paired.filter { device -> device.uuids.orEmpty().any { it.uuid == SERVICE } }.ifEmpty { paired }
    }

    /** Prepares the link; [Transport.close] on the result also interrupts [connect]. */
    fun link(address: String): BluetoothTransport {
        val device = adapter?.getRemoteDevice(address) ?: throw IOException("no Bluetooth")
        // A secure connection to an unpaired device would start pairing it. That is the user's to do.
        if (device.bondState != BluetoothDevice.BOND_BONDED) throw IOException("the head unit is not paired")
        return BluetoothTransport(device)
    }

    class BluetoothTransport internal constructor(device: BluetoothDevice) : Transport {
        private val socket = device.createRfcommSocketToServiceRecord(SERVICE)
        override val name = "bluetooth"
        override val input get() = socket.inputStream
        override val output get() = socket.outputStream
        fun connect() = socket.connect()
        override fun close() { runCatching { socket.close() } }
    }

    companion object {
        /** The service a head unit offers for wireless projection setup. */
        val SERVICE: UUID = UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66")

        /** Before Android 12 Bluetooth is granted at install. */
        fun allowed(context: Context) = Build.VERSION.SDK_INT < 31 ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }
}

/**
 * The car's Wi-Fi for as long as one connection lasts. Android asks the user the first time, keeps
 * the network to this app, and never uses it for the internet. The phone's saved networks are not
 * touched, though a phone with one radio leaves its usual Wi-Fi meanwhile.
 */
class CarWifi(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val wifi = context.getSystemService(WifiManager::class.java)

    /** Keeps the radio awake: in power save, picture and sound stall. */
    private val radio = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "AutoBridgeBox:car").apply { setReferenceCounted(false) }
    private val answer = CompletableFuture<JoinResult>()
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var closed = false

    @Volatile var network: Network? = null
        private set

    /** Called when the car's network goes away after it was joined. */
    @Volatile var onLost: () -> Unit = {}

    /** Blocks until the phone has an address there, the user declines, or it is not found in time. */
    fun join(car: CarNetwork): JoinResult {
        if (!wifi.isWifiEnabled) return JoinResult.WifiOff
        val specifier = WifiNetworkSpecifier.Builder().setSsid(car.ssid).apply {
            // With the exact access point named, Android remembers the user's yes for next time.
            car.bssid?.let { setBssid(MacAddress.fromString(it)) }
            when (car.security) {
                WifiSecurity.WPA2 -> setWpa2Passphrase(car.password)
                WifiSecurity.WPA3 -> setWpa3Passphrase(car.password)
            }
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
        synchronized(this) {
            if (closed) return JoinResult.NotJoined
            val next = Callback()
            connectivity.requestNetwork(request, next, JOIN_MS)
            callback = next
        }
        return try {
            answer.get(JOIN_MS + 5_000L, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            JoinResult.NotJoined
        }
    }

    /** Leaves the car's network. */
    @Synchronized
    fun close() {
        closed = true
        answer.complete(JoinResult.NotJoined)
        callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        callback = null
        if (radio.isHeld) radio.release()
    }

    @Synchronized
    private fun joined(link: LinkProperties, on: Network) {
        val address = link.linkAddresses.firstOrNull { it.address is Inet4Address }?.address?.hostAddress ?: return
        if (closed || answer.isDone) return
        network = on
        radio.acquire()
        val gateway = link.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway
            ?: if (Build.VERSION.SDK_INT >= 30) link.dhcpServerAddress else null
        answer.complete(JoinResult.Joined(address, gateway?.hostAddress))
    }

    private inner class Callback : ConnectivityManager.NetworkCallback() {
        // Available comes before the address does; this follows it once there is one.
        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) = joined(link, network)
        override fun onUnavailable() { answer.complete(JoinResult.NotJoined) }
        override fun onLost(network: Network) { if (network == this@CarWifi.network) this@CarWifi.onLost() }
    }

    private companion object { const val JOIN_MS = 40_000 }
}

/**
 * Wireless as a car does it: Bluetooth to learn the car's Wi-Fi, then the projection connection over
 * that. The Bluetooth link and the network last exactly as long as the transport.
 *
 * [openBluetooth] prepares the link and [connectBluetooth] dials it, apart so that [cancel] can
 * close it while it dials.
 */
class WirelessLink<B : Transport>(
    private val context: Context,
    private val openBluetooth: () -> B,
    private val connectBluetooth: (B) -> Unit
) : Link {
    /** Everything one attempt opened, closed newest first. */
    private class Attempt {
        private val open = ArrayDeque<() -> Unit>()
        private var closed = false

        fun add(close: () -> Unit) {
            val late = synchronized(this) { if (!closed) open.addFirst(close); closed }
            if (late) {
                close()
                throw IOException("cancelled")
            }
        }

        fun close() {
            val all = synchronized(this) { closed = true; open.toList().also { open.clear() } }
            all.forEach { it() }
        }
    }

    @Volatile private var attempt: Attempt? = null

    override fun open(): Transport {
        val current = Attempt().also { attempt = it }
        try {
            val bluetooth = openBluetooth()
            current.add(bluetooth::close)
            connectBluetooth(bluetooth)
            val setup = WirelessSetup(bluetooth.input, bluetooth.output, phoneId(context), Build.MODEL) { Log.i(TAG, it) }
            current.add(setup::close)
            val wifi = CarWifi(context)
            current.add(wifi::close)
            val endpoint = setup.run(wifi::join)
            val socket = connect(wifi.network ?: throw IOException("the car's Wi-Fi is gone"), endpoint, current)
            wifi.onLost = {
                Log.i(TAG, "the car's Wi-Fi is gone")
                current.close()
            }
            return object : Transport by SocketTransport(socket) {
                override val name = "wireless $endpoint"
                override fun close() = current.close()
            }
        } catch (error: NotJoinedException) {
            current.close()
            throw LinkUnavailable(if (error.result == JoinResult.WifiOff) LinkStatus.WifiOff else LinkStatus.WifiNotJoined)
        } catch (error: Exception) {
            current.close()
            throw error
        }
    }

    override fun cancel() { attempt?.close() }

    /** Over the car's network only: it is not the phone's default one. Its server may start a little late. */
    private fun connect(network: Network, endpoint: Endpoint, attempt: Attempt): Socket {
        val address = InetSocketAddress(InetAddresses.parseNumericAddress(endpoint.host), endpoint.port)
        repeat(CONNECT_TRIES) { round ->
            val socket = network.socketFactory.createSocket()
            attempt.add { runCatching { socket.close() } }
            try {
                socket.connect(address, 8_000)
                return socket
            } catch (error: IOException) {
                runCatching { socket.close() }
                if (round == CONNECT_TRIES - 1) throw error
                Thread.sleep(1_000)
            }
        }
        error("unreachable")
    }

    companion object {
        private const val CONNECT_TRIES = 3

        fun to(context: Context, address: String): WirelessLink<CarBluetooth.BluetoothTransport> {
            val bluetooth = CarBluetooth(context)
            return WirelessLink(
                context,
                openBluetooth = { if (bluetooth.isOn) bluetooth.link(address) else throw LinkUnavailable(LinkStatus.BluetoothOff) },
                connectBluetooth = { it.connect() }
            )
        }

        /** Made up once per installation, so the car can recognise this phone; says nothing about it. */
        @Synchronized
        private fun phoneId(context: Context): String {
            val store = context.getSharedPreferences("wireless", Context.MODE_PRIVATE)
            return store.getString("phone_id", null)
                ?: UUID.randomUUID().toString().also { store.edit().putString("phone_id", it).apply() }
        }
    }
}
