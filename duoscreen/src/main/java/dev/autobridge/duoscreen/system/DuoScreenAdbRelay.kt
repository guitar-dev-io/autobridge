package dev.autobridge.duoscreen.system

import android.annotation.SuppressLint
import android.app.ActivityManager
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
import android.os.SystemClock
import android.util.Log
import dev.autobridge.duoscreen.DuoLog
import dev.autobridge.shizuku.AdbHelperTools
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.SystemServiceHelper
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

/**
 * The ADB backend's ops, all of them over a binder of the helper's ([DuoScreenAdbRelay]) that
 * forwards single transactions to a system service as the shell user. It is how
 * [DuoScreenShizukuOps] works too, with the helper in the place of Shizuku's server; everything
 * above the binder is the shared [DuoScreenSystemOps]. That includes pane displays in their own
 * display group, which stay on when the driver presses the phone's power button.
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

    private val arrival = Object()

    /** Takes a helper's binder: one just started, or an earlier one that found the app again. */
    internal fun onRelay(binder: IBinder) {
        AdbHelperTools.publish(tools(binder))
        val previous = synchronized(arrival) {
            relay.also { relay = binder; arrival.notifyAll() }
        }
        if (previous != null && previous != binder) end(previous)
        DuoLog.i(TAG, "ADB helper reached the app")
    }

    /**
     * The helper's screen and touch controls ([AdbHelperTools]). Null from a helper that an earlier
     * version of the app started: it still serves Duo Screen, and [DuoScreenAdbOps.start] replaces it.
     */
    private fun tools(helper: IBinder): IBinder? {
        val request = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            request.writeInterfaceToken(DuoScreenAdbRelay.DESCRIPTOR)
            if (!helper.transact(DuoScreenAdbRelay.TOOLS, request, reply, 0)) return null
            reply.readException()
            reply.readStrongBinder()
        } catch (e: Exception) {
            DuoLog.w(TAG, "The helper has no screen and touch controls", e)
            null
        } finally {
            reply.recycle()
            request.recycle()
        }
    }

    /** Waits for a helper that was just started; false when none came. */
    internal fun awaitRelay(timeoutMs: Long, needsTools: Boolean = false): Boolean = synchronized(arrival) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (!isAvailable || (needsTools && !AdbHelperTools.isReady)) {
            val left = deadline - SystemClock.uptimeMillis()
            if (left <= 0) return false
            arrival.wait(left)
        }
        true
    }

    internal fun endHelper() {
        AdbHelperTools.publish(null)
        val ended = synchronized(arrival) { relay.also { relay = null } } ?: return
        end(ended)
        DuoLog.i(TAG, "ADB helper stopped")
    }

    private fun end(helper: IBinder) {
        val request = Parcel.obtain()
        try {
            request.writeInterfaceToken(DuoScreenAdbRelay.DESCRIPTOR)
            runCatching { helper.transact(DuoScreenAdbRelay.EXIT, request, null, IBinder.FLAG_ONEWAY) }
        } finally {
            request.recycle()
        }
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
    const val EXIT = IBinder.FIRST_CALL_TRANSACTION + 1
    const val TOOLS = IBinder.FIRST_CALL_TRANSACTION + 2
    const val METHOD = "relay"
    const val EXTRA_BINDER = "binder"
    private const val SHELL_PACKAGE = "com.android.shell"
    private const val TAG = "AutoBridgeDuoRelay"

    /** How often to look whether the app runs, only while it has not taken the binder. */
    private const val LOOK_MS = 2_000L

    fun authority(packageName: String) = "$packageName.duoadb"

    /** The app's own class, from the APK this helper runs from. Only the app is given its binder. */
    private val toolsDelegate = lazy {
        runCatching { Class.forName(AdbHelperTools.SERVICE_CLASS).getConstructor().newInstance() as IBinder }
            .onFailure { Log.w(TAG, "No screen and touch controls", it) }.getOrNull()
    }
    private val tools: IBinder? by toolsDelegate

    /** The phone must not be left with a dark panel or a finger down when the app is gone. */
    private fun resetTools() {
        if (toolsDelegate.isInitialized()) runCatching { (tools as? Closeable)?.close() }
    }

    /** Forwards a transaction as this process's user, for the app with [appUid] and nobody else. */
    private class Server(private val appUid: Int) : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != FORWARD && code != EXIT && code != TOOLS) return super.onTransact(code, data, reply, flags)
            if (getCallingUid() != appUid) throw SecurityException("Not AutoBridge: uid ${getCallingUid()}")
            data.enforceInterface(DESCRIPTOR)
            if (code == TOOLS) {
                reply?.writeNoException()
                reply?.writeStrongBinder(tools)
                return true
            }
            if (code == EXIT) {
                Log.i(TAG, "The app ended the helper")
                resetTools()
                exitProcess(0)
            }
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
     * The helper's life: hand the app a [Server], wait until its process ends, and do the same
     * when it runs again. The app is never started from here. Ends when the app is removed, or keeps
     * running without taking the binder ([DuoScreenRelayRetry]). Does not return.
     */
    fun serve(systemBinder: (String) -> IBinder?, packageName: String, appUid: Int): Nothing {
        val activity = systemBinder("activity") ?: error("no activity service")
        val manager = Class.forName("android.app.IActivityManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, activity)!!
        val server = Server(appUid)
        val apk = System.getenv("CLASSPATH")?.let(::File)
        Log.i(TAG, "Helper for $packageName running as uid ${Process.myUid()}")
        val retry = DuoScreenRelayRetry()
        while (true) {
            val appPid = runningPid(manager, packageName, appUid)
            if (appPid != null) {
                if (retry.shouldTry(appPid, SystemClock.elapsedRealtime())) runCatching {
                    val app = deliver(manager, packageName, appUid, server) ?: error("the app gave no answer")
                    val ended = CountDownLatch(1)
                    app.linkToDeath({ ended.countDown() }, 0)
                    retry.onReached()
                    ended.await()
                    resetTools()
                }.onFailure {
                    Log.w(TAG, "Could not reach the app", it)
                    if (retry.onFailed(SystemClock.elapsedRealtime())) {
                        Log.i(TAG, "$packageName does not take the helper; helper exiting")
                        exitProcess(0)
                    }
                }
            } else if (apk?.exists() == false && !isInstalled(packageName, appUid)) {
                Log.i(TAG, "$packageName was removed; helper exiting")
                exitProcess(0)
            }
            Thread.sleep(LOOK_MS)
        }
    }

    private fun runningPid(manager: Any, packageName: String, appUid: Int): Int? = runCatching {
        val running = manager.javaClass.getMethod("getRunningAppProcesses").invoke(manager) as? List<*>
        running.orEmpty().filterIsInstance<ActivityManager.RunningAppProcessInfo>()
            .firstOrNull { it.uid == appUid && it.processName == packageName }?.pid
    }.onFailure { Log.w(TAG, "Could not list running apps", it) }.getOrNull()

    /** An update moves the APK, so a missing one alone does not mean the app is gone. */
    private fun isInstalled(packageName: String, appUid: Int): Boolean = runCatching {
        ProcessBuilder("pm", "list", "packages", "-U", packageName).start().inputStream.bufferedReader()
            .useLines { lines -> lines.any { it.trim() == "package:$packageName uid:$appUid" } }
    }.getOrDefault(true)

    /**
     * Gives [packageName]'s provider [server] and returns a binder of the app's, to watch it by. `getContentProviderExternal` is what
     * `adb shell content` uses; IContentProvider.call gained parameters twice since Android 10.
     */
    @SuppressLint("PrivateApi")
    private fun deliver(manager: Any, packageName: String, appUid: Int, server: Binder): IBinder? {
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
            val extras = Bundle().apply { putBinder(EXTRA_BINDER, server) }
            val calls = Class.forName("android.content.IContentProvider").methods.filter { it.name == "call" }
            val leading: List<Any?> = when {
                Build.VERSION.SDK_INT >= 31 ->
                    listOf(AttributionSource.Builder(Process.myUid()).setPackageName(SHELL_PACKAGE).build())
                Build.VERSION.SDK_INT == 30 -> listOf(SHELL_PACKAGE, null)
                else -> listOf(SHELL_PACKAGE)
            }
            val args = (leading + listOf(authority, METHOD, null, extras)).toTypedArray()
            val answer = calls.first { it.parameterTypes.size == args.size }.invoke(provider, *args) as? Bundle
            return answer?.getBinder(EXTRA_BINDER)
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
        if (method != DuoScreenAdbRelay.METHOD) return null
        extras?.getBinder(DuoScreenAdbRelay.EXTRA_BINDER)?.let(DuoScreenAdbRelayOps::onRelay)
        return Bundle().apply { putBinder(DuoScreenAdbRelay.EXTRA_BINDER, alive) }
    }

    /** Lets the helper notice when this process ends. */
    private val alive = Binder()

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = 0
}
