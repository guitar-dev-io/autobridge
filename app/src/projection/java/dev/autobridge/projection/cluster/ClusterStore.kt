package dev.autobridge.projection.cluster

import android.content.Context
import androidx.core.content.edit
import dev.autobridge.aareceiver.HeadUnitIdentity
import dev.autobridge.aareceiver.ProjectionTheme
import dev.autobridge.aareceiver.VideoResolution
import dev.autobridge.core.crypto.SecretPrefs

/** Where the Android Auto that sends the pictures runs. */
enum class ClusterPeer { THIS_PHONE, OTHER_PHONE }

/** Settings of the experimental secondary-projection receiver. Off until the user turns it on. */
object ClusterStore {
    private const val PREFS = "autobridge_cluster"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PEER = "peer"
    private const val KEY_HOST = "host"
    private const val KEY_CLUSTER_SIZE = "cluster_size"
    private const val KEY_MAIN_SIZE = "main_size"
    private const val KEY_THEME = "theme"
    private const val KEY_SPLIT = "split"
    private const val KEY_IDENTITY = "identity"

    /** Android Auto's own head unit server, started from its developer settings, listens here. */
    const val HEAD_UNIT_PORT = 5277

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)
    fun setEnabled(context: Context, on: Boolean) = prefs(context).edit { putBoolean(KEY_ENABLED, on) }

    fun peer(context: Context): ClusterPeer = choice(context, KEY_PEER, ClusterPeer.THIS_PHONE)
    fun setPeer(context: Context, peer: ClusterPeer) = prefs(context).edit { putString(KEY_PEER, peer.name) }

    /** The other phone's address, as typed: a host, optionally with a port. */
    fun host(context: Context): String = prefs(context).getString(KEY_HOST, null).orEmpty()
    fun setHost(context: Context, host: String) = prefs(context).edit { putString(KEY_HOST, host.trim()) }

    fun clusterSize(context: Context): VideoResolution = choice(context, KEY_CLUSTER_SIZE, VideoResolution.P480)
    fun setClusterSize(context: Context, size: VideoResolution) = prefs(context).edit { putString(KEY_CLUSTER_SIZE, size.name) }

    fun mainSize(context: Context): VideoResolution = choice(context, KEY_MAIN_SIZE, VideoResolution.P720)
    fun setMainSize(context: Context, size: VideoResolution) = prefs(context).edit { putString(KEY_MAIN_SIZE, size.name) }

    /** [ProjectionTheme.AUTO] follows the app's own light or dark look. */
    fun theme(context: Context): ProjectionTheme = choice(context, KEY_THEME, ProjectionTheme.AUTO)
    fun setTheme(context: Context, theme: ProjectionTheme) = prefs(context).edit { putString(KEY_THEME, theme.name) }

    /** The map's share of the navigation dashboard. */
    fun split(context: Context): Float = prefs(context).getFloat(KEY_SPLIT, 0.6f)
    fun setSplit(context: Context, share: Float) = prefs(context).edit { putFloat(KEY_SPLIT, share) }

    /** The imported head unit certificate and key, or null. Kept encrypted; never leaves the phone. */
    fun identity(context: Context): HeadUnitIdentity? =
        SecretPrefs.read(prefs(context), PREFS, KEY_IDENTITY).takeIf { it.isNotBlank() }
            ?.let { runCatching { HeadUnitIdentity.fromPem(it) }.getOrNull() }

    /** Stores [pem] after checking it; throws [IllegalArgumentException] naming what is wrong. */
    fun setIdentity(context: Context, pem: String): HeadUnitIdentity =
        HeadUnitIdentity.fromPem(pem).also { SecretPrefs.write(prefs(context), PREFS, KEY_IDENTITY, pem) }

    fun clearIdentity(context: Context) = SecretPrefs.write(prefs(context), PREFS, KEY_IDENTITY, "")

    private inline fun <reified T : Enum<T>> choice(context: Context, key: String, default: T): T =
        prefs(context).getString(key, null)?.let { name -> enumValues<T>().firstOrNull { it.name == name } } ?: default
}
