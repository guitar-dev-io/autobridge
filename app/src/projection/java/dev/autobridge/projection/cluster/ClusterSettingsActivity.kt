package dev.autobridge.projection.cluster

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.aareceiver.ProjectionTheme
import dev.autobridge.aareceiver.VideoResolution
import dev.autobridge.duoscreen.system.DuoScreenOps
import dev.autobridge.i18n.AppLocale
import dev.autobridge.projection.DuoScreenSettingsActivity
import dev.autobridge.settings.AppearanceStore
import dev.autobridge.settings.ScreenAppearance
import dev.autobridge.ui.AppearanceContext
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import dev.autobridge.ui.AutoBridgeDesign.stack

/**
 * Set-up for the experimental cluster map: the switch, what this phone allows, the certificate, and
 * the screens to open. Says plainly what will not work here before anything is started.
 */
class ClusterSettingsActivity : Activity() {
    companion object {
        fun intent(context: Context) = Intent(context, ClusterSettingsActivity::class.java)
        private const val PICK_IDENTITY = 1

        /** A PEM bundle is a few kilobytes; more than this is some other file. */
        private const val MAX_IDENTITY_BYTES = 256 * 1024
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppearanceStore.refreshPalette(this)
        ScreenAppearance.applyWindow(this)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val body = AutoBridgeDesign.body(this)
        val enabled = ClusterStore.enabled(this)
        body.stack(row(R.string.cluster_enable, getString(R.string.cluster_enable_text), R.drawable.ic_menu_map, checked = enabled) {
            ClusterStore.setEnabled(this, !enabled)
            render()
        })
        body.stack(note(getString(R.string.cluster_limits)), gap = 14)
        if (enabled) options(body)
        body.stack(section(R.string.cluster_existing_section), gap = 2)
        body.stack(row(R.string.cluster_open_duo, getString(R.string.cluster_open_duo_text), R.drawable.ic_menu_restore) {
            startActivity(DuoScreenSettingsActivity.intent(this))
        })
        AutoBridgeDesign.showPage(
            this,
            AutoBridgeDesign.page(
                context = this,
                header = AutoBridgeDesign.header(
                    context = this, title = getString(R.string.cluster_title), subtitle = getString(R.string.cluster_subtitle),
                    onBack = { finish() }
                ),
                body = body
            )
        )
    }

    private fun options(body: LinearLayout) {
        val probe = AndroidAutoProbe.of(this)
        val peer = ClusterStore.peer(this)
        val identity = ClusterStore.identity(this)

        body.stack(section(R.string.cluster_open_section), gap = 2)
        body.stack(row(R.string.cluster_dashboard_title, getString(R.string.cluster_dashboard_text), R.drawable.ic_menu_navigation) {
            startActivity(NavDashboardActivity.intent(this))
        })
        ClusterDisplayMode.entries.forEach { mode ->
            val text = if (mode.needsPrivileges) R.string.cluster_mode_app_text else R.string.cluster_mode_text
            body.stack(row(mode.label, getString(text), R.drawable.ic_menu_grid) { open(mode) })
        }

        body.stack(section(R.string.cluster_source_section), gap = 2)
        ClusterPeer.entries.forEach { choice ->
            val here = choice == ClusterPeer.THIS_PHONE
            body.stack(row(
                if (here) R.string.cluster_peer_this else R.string.cluster_peer_other,
                if (here) thisPhone(probe) else ClusterStore.host(this).ifEmpty { getString(R.string.cluster_peer_other_text) },
                if (here) R.drawable.ic_menu_phone else R.drawable.ic_menu_send,
                checked = choice == peer,
            ) {
                ClusterStore.setPeer(this, choice)
                if (here) render() else askAddress()
            })
        }
        body.stack(row(
            R.string.cluster_identity,
            getString(if (identity == null) R.string.cluster_identity_none else R.string.cluster_identity_ready),
            R.drawable.ic_menu_shield,
        ) { if (identity == null) pickIdentity() else identityMenu() })

        body.stack(section(R.string.cluster_picture_section), gap = 2)
        body.stack(row(R.string.cluster_map_size, sizeText(ClusterStore.clusterSize(this)), R.drawable.ic_menu_scale) {
            choose(R.string.cluster_map_size, VideoResolution.entries, ::sizeText) { ClusterStore.setClusterSize(this, it) }
        })
        body.stack(row(R.string.cluster_main_size, sizeText(ClusterStore.mainSize(this)), R.drawable.ic_menu_landscape) {
            choose(R.string.cluster_main_size, VideoResolution.entries, ::sizeText) { ClusterStore.setMainSize(this, it) }
        })
        body.stack(row(R.string.cluster_theme, themeText(ClusterStore.theme(this)), R.drawable.ic_menu_palette) {
            choose(R.string.cluster_theme, ProjectionTheme.entries, ::themeText) { ClusterStore.setTheme(this, it) }
        }, gap = 14)
    }

    private fun thisPhone(probe: AndroidAutoProbe): String = when (probe.selfStart) {
        AndroidAutoProbe.SelfStart.NOT_INSTALLED -> getString(R.string.cluster_probe_none)
        AndroidAutoProbe.SelfStart.AVAILABLE -> getString(R.string.cluster_probe_open, probe.version.orEmpty())
        AndroidAutoProbe.SelfStart.BLOCKED -> getString(R.string.cluster_probe_blocked, probe.version.orEmpty())
    }

    private fun sizeText(size: VideoResolution) = "${size.width} × ${size.height}"

    private fun themeText(theme: ProjectionTheme) = getString(
        when (theme) {
            ProjectionTheme.AUTO -> R.string.cluster_theme_auto
            ProjectionTheme.LIGHT -> R.string.cluster_theme_light
            ProjectionTheme.DARK -> R.string.cluster_theme_dark
        }
    )

    private fun open(mode: ClusterDisplayMode) {
        if (!mode.needsPrivileges) return startActivity(DualDisplayActivity.intent(this, mode))
        if (!DuoScreenOps.isAvailable) {
            // Running another app in a pane is Duo Screen's own requirement, unchanged here.
            Toast.makeText(this, R.string.cluster_app_needs_duo, Toast.LENGTH_LONG).show()
            return startActivity(DuoScreenSettingsActivity.intent(this))
        }
        val apps = launchableApps(this).filter { it.first != packageName }
        AlertDialog.Builder(this, ScreenAppearance.dialogTheme())
            .setTitle(R.string.cluster_pick_pane)
            .setItems(apps.map { it.second }.toTypedArray()) { _, index ->
                startActivity(DualDisplayActivity.intent(this, mode, apps[index].first))
            }
            .show()
    }

    private fun <T> choose(title: Int, options: List<T>, label: (T) -> String, onPick: (T) -> Unit) {
        AlertDialog.Builder(this, ScreenAppearance.dialogTheme())
            .setTitle(title)
            .setItems(options.map(label).toTypedArray()) { _, index -> onPick(options[index]); render() }
            .show()
    }

    private fun askAddress() {
        val field = EditText(this).apply {
            setText(ClusterStore.host(context))
            hint = "192.168.1.20"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
        }
        AlertDialog.Builder(this, ScreenAppearance.dialogTheme())
            .setTitle(R.string.cluster_peer_other)
            .setMessage(R.string.cluster_address_text)
            .setView(field)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val typed = field.text.toString()
                if (ClusterEndpoint.parse(typed) != null) ClusterStore.setHost(this, typed)
                else Toast.makeText(this, R.string.cluster_problem_no_address, Toast.LENGTH_LONG).show()
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { render() }
            .show()
    }

    // --- certificate ---

    private fun identityMenu() {
        AlertDialog.Builder(this, ScreenAppearance.dialogTheme())
            .setTitle(R.string.cluster_identity)
            .setItems(arrayOf(getString(R.string.cluster_identity_replace), getString(R.string.cluster_identity_remove))) { _, index ->
                if (index == 0) pickIdentity() else { ClusterStore.clearIdentity(this); render() }
            }
            .show()
    }

    @Suppress("DEPRECATION")
    private fun pickIdentity() = startActivityForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PICK_IDENTITY
    )

    @Deprecated("The plain Activity result API is what this screen has")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val file = data?.data
        if (requestCode != PICK_IDENTITY || resultCode != RESULT_OK || file == null) return
        importIdentity(file)
        render()
    }

    private fun importIdentity(file: Uri) {
        runCatching {
            val bytes = contentResolver.openInputStream(file)?.use { it.readNBytesCompat(MAX_IDENTITY_BYTES + 1) } ?: ByteArray(0)
            require(bytes.size <= MAX_IDENTITY_BYTES) { "the file is too large" }
            ClusterStore.setIdentity(this, String(bytes, Charsets.US_ASCII))
        }.onSuccess { Toast.makeText(this, R.string.cluster_identity_saved, Toast.LENGTH_SHORT).show() }
            .onFailure {
                AlertDialog.Builder(this, ScreenAppearance.dialogTheme())
                    .setTitle(R.string.cluster_identity_bad)
                    .setMessage(getString(R.string.cluster_identity_bad_text, it.message.orEmpty()))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
    }

    /** InputStream.readNBytes needs Android 13. */
    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        while (out.size() < limit) {
            val count = read(chunk, 0, minOf(chunk.size, limit - out.size()))
            if (count < 0) break
            out.write(chunk, 0, count)
        }
        return out.toByteArray()
    }

    // --- views ---

    private fun section(text: Int) = AutoBridgeDesign.sectionLabel(this, getString(text))

    private fun row(title: Int, subtitle: String, icon: Int, checked: Boolean? = null, onClick: () -> Unit): View =
        AutoBridgeDesign.contentRow(
            context = this, title = getString(title), subtitle = subtitle, accent = AutoBridgeDesign.ACCENT,
            badgeIcon = icon, subtitleMaxLines = 6, checked = checked, onClick = onClick
        )

    private fun note(words: String) = TextView(this).apply {
        text = words
        textSize = 13f
        setTextColor(AutoBridgeDesign.TEXT_MUTED)
        setPadding(dp(4), 0, dp(4), 0)
    }
}
