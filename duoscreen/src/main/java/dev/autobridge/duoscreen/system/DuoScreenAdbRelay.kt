package dev.autobridge.duoscreen.system

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.os.Process
import dev.autobridge.duoscreen.DuoLog
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.SystemServiceHelper
import java.io.FileDescriptor

/**
 * Trusted pane displays for the ADB backend: the ones in their own display group, which stay on
 * when the driver presses the phone's power button.
 *
 * Creating one means handing the system a Surface, a binder object, and the helper's byte stream
 * cannot carry those. So the helper also hands this app a binder ([DuoScreenAdbRelay.Server])
 * through [DuoScreenAdbRelayProvider], and that binder forwards single transactions to a system
 * service as the shell user. It is how [DuoScreenShizukuOps] works too, with the helper in the
 * place of Shizuku's server; everything above the binder is the shared [DuoScreenSystemOps].
 */
object DuoScreenAdbRelayOps : DuoScreenSystemOps() {
    private const val TAG = "AutoBridgeDuoAdb"

    @Volatile
    private var relay: IBinder? = null

    override val isAvailable: Boolean
        get() = relay?.isBinderAlive == true

    private val exempted: Boolean by lazy {
        runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
            .onFailure { DuoLog.w(TAG, "Could not lift the hidden-API restriction", it) }
            .getOrDefault(false)
    }

    override val hiddenApiExempted: Boolean
        get() = exempted

    override fun systemBinder(serviceName: String): IBinder? =
        SystemServiceHelper.getSystemService(serviceName)?.let(::RelayedBinder)

    /** The helper's binder, delivered before the helper reports that it is ready. */
    internal fun onRelay(binder: IBinder) {
        relay = binder
        DuoLog.i(TAG, "ADB helper can create displays that outlast the phone's screen")
    }

    /**
     * [target] with its transactions sent through the current helper. With no helper they go
     * straight to [target] as this app: releasing or resizing a display needs no privilege, only
     * the callback it was created with, so a pane can still be closed after the helper is gone.
     */
    private class RelayedBinder(private val target: IBinder) : IBinder {
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            val via = relay?.takeIf { it.isBinderAlive } ?: return target.transact(code, data, reply, flags)
            val request = Parcel.obtain()
            try {
                request.writeInterfaceToken(DuoScreenAdbRelay.DESCRIPTOR)
                request.writeStrongBinder(target)
                request.writeInt(code)
                request.writeInt(flags)
                request.appendFrom(data, 0, data.dataSize())
                return via.transact(DuoScreenAdbRelay.FORWARD, request, reply, flags)
            } finally {
                request.recycle()
            }
        }

        override fun getInterfaceDescriptor(): String? = target.interfaceDescriptor
        override fun pingBinder(): Boolean = target.pingBinder()
        override fun isBinderAlive(): Boolean = target.isBinderAlive
        // Null, so Stub.asInterface builds a proxy on this binder.
        override fun queryLocalInterface(descriptor: String): IInterface? = null
        override fun dump(fd: FileDescriptor, args: Array<out String>?) = target.dump(fd, args)
        override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) = target.dumpAsync(fd, args)
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) = target.linkToDeath(recipient, flags)
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean =
            target.unlinkToDeath(recipient, flags)
    }
}

/** The helper's side of the relay; runs in the shell user's process, see [DuoScreenRootServer]. */
internal object DuoScreenAdbRelay {
    const val DESCRIPTOR = "dev.autobridge.duoscreen.AdbRelay"
    const val FORWARD = IBinder.FIRST_CALL_TRANSACTION
    const val METHOD = "relay"
    const val EXTRA_BINDER = "binder"
    private const val SHELL_PACKAGE = "com.android.shell"

    fun authority(packageName: String) = "$packageName.duoadb"

    /** Forwards a transaction as this process's user, for the app with [appUid] and nobody else. */
    private class Server(private val appUid: Int) : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != FORWARD) return super.onTransact(code, data, reply, flags)
            if (getCallingUid() != appUid) throw SecurityException("Not AutoBridge: uid ${getCallingUid()}")
            data.enforceInterface(DESCRIPTOR)
            val target = data.readStrongBinder() ?: return false
            val targetCode = data.readInt()
            val targetFlags = data.readInt()
            val request = Parcel.obtain()
            try {
                request.appendFrom(data, data.dataPosition(), data.dataAvail())
                return target.transact(targetCode, request, reply, targetFlags)
            } finally {
                request.recycle()
            }
        }
    }

    /**
     * Gives [packageName]'s provider a [Server]. `getContentProviderExternal` is what
     * `adb shell content` uses; IContentProvider.call gained parameters twice since Android 10.
     */
    @SuppressLint("PrivateApi")
    fun deliver(activityManager: IBinder, packageName: String, appUid: Int) {
        val manager = Class.forName("android.app.IActivityManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, activityManager)!!
        val authority = authority(packageName)
        val userId = appUid / 100_000
        val token = Binder()
        val holder = manager.javaClass.methods.first { it.name == "getContentProviderExternal" }.let { get ->
            when (get.parameterTypes.size) {
                4 -> get.invoke(manager, authority, userId, token, null)
                else -> get.invoke(manager, authority, userId, token)
            }
        } ?: error("no provider $authority")
        try {
            val provider = holder.javaClass.getField("provider").get(holder) ?: error("$authority did not start")
            val extras = Bundle().apply { putBinder(EXTRA_BINDER, Server(appUid)) }
            val calls = Class.forName("android.content.IContentProvider").methods.filter { it.name == "call" }
            val leading: List<Any?> = when {
                Build.VERSION.SDK_INT >= 31 ->
                    listOf(AttributionSource.Builder(Process.myUid()).setPackageName(SHELL_PACKAGE).build())
                Build.VERSION.SDK_INT == 30 -> listOf(SHELL_PACKAGE, null)
                else -> listOf(SHELL_PACKAGE)
            }
            val args = (leading + listOf(authority, METHOD, null, extras)).toTypedArray()
            calls.first { it.parameterTypes.size == args.size }.invoke(provider, *args)
        } finally {
            runCatching {
                manager.javaClass.getMethod(
                    "removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, Int::class.javaPrimitiveType,
                ).invoke(manager, authority, token, userId)
            }
        }
    }
}

/**
 * Receives the helper's binder. Exported, because the helper is another user, behind a permission
 * only the shell user and the system hold, and the caller is checked again here: whoever supplied
 * this binder would see every privileged request.
 */
class DuoScreenAdbRelayProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val caller = Binder.getCallingUid()
        if (caller != Process.SHELL_UID && caller != Process.ROOT_UID) throw SecurityException("uid $caller")
        if (method == DuoScreenAdbRelay.METHOD) {
            extras?.getBinder(DuoScreenAdbRelay.EXTRA_BINDER)?.let(DuoScreenAdbRelayOps::onRelay)
        }
        return null
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = 0
}
