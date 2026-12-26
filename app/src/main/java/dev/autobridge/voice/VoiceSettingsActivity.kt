package dev.autobridge.voice

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.i18n.AppLocale
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import dev.autobridge.ui.AutoBridgeDesign.stack
import dev.autobridge.ui.SettingsUi
import dev.autobridge.ui.ListSheet

/** Settings &gt; Voice Recognition: how voice commands run, and the driver's own commands. */
class VoiceSettingsActivity : Activity() {

    companion object {
        fun intent(context: Context): Intent = Intent(context, VoiceSettingsActivity::class.java)
    }

    private val accent: Int get() = dev.autobridge.settings.ScreenAppearance.readable(AutoBridgeDesign.ACCENT_SYSTEM)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // System and Auto modes depend on night mode and the clock, which may have moved on.
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val body = AutoBridgeDesign.body(this)
        body.stack(commandsGroup(), gap = 14)
        body.stack(shortcutsGroup(), gap = 14)
        AutoBridgeDesign.showPage(this, AutoBridgeDesign.page(
            context = this,
            header = AutoBridgeDesign.header(
                context = this,
                title = getString(R.string.voice_settings_title),
                subtitle = getString(R.string.voice_settings_subtitle_system),
                onBack = { finish() }
            ),
            body = body
        ))
    }

    private fun commandsGroup(): View {
        val autoExecute = VoiceSettings.autoExecute(this)
        return SettingsUi.group(this, getString(R.string.voice_group_commands), listOf(
            SettingsUi.switchRow(
                this, getString(R.string.voice_auto_execute_title),
                getString(if (autoExecute) R.string.voice_auto_execute_on else R.string.voice_auto_execute_off),
                R.drawable.ic_browser_play, accent, autoExecute
            ) { VoiceSettings.setAutoExecute(this, !autoExecute); render() }
        ))
    }

    /**
     * "My commands": the driver's own phrases and where each goes ([VoiceShortcut]). Listed as
     * "phrase → destination"; tapping one offers to delete it.
     */
    private fun shortcutsGroup(): View {
        val rows = VoiceShortcutStore.all(this).map { shortcut ->
            SettingsUi.valueRow(this, "“${shortcut.phrase}”", destination(shortcut)) { confirmRemove(shortcut) }
        } + SettingsUi.row(
            this, getString(R.string.voice_shortcut_add), getString(R.string.voice_shortcut_add_caption),
            R.drawable.ic_car_mic, accent
        ) { addShortcut() }
        return SettingsUi.group(this, getString(R.string.voice_group_shortcuts), rows)
    }

    private fun destination(shortcut: VoiceShortcut): String = when (shortcut.kind) {
        VoiceShortcut.Kind.SCREEN -> VoiceScreen.entries.firstOrNull { it.name == shortcut.value }
            ?.let { getString(it.section.titleRes) } ?: shortcut.value
        VoiceShortcut.Kind.URL -> shortcut.value.removePrefix("https://").removePrefix("http://")
        VoiceShortcut.Kind.COMMAND -> "“${shortcut.value}”"
    }

    private fun confirmRemove(shortcut: VoiceShortcut) {
        AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle("“${shortcut.phrase}”")
            .setMessage(destination(shortcut))
            .setPositiveButton(R.string.voice_shortcut_delete) { _, _ ->
                VoiceShortcutStore.remove(this, shortcut)
                render()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Step 1: the words. Step 2: what they do. Step 3: where (a screen, an address, a command). */
    private fun addShortcut() {
        val phrase = android.widget.EditText(this).apply {
            hint = getString(R.string.voice_shortcut_phrase_hint)
            setSingleLine()
        }
        AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(R.string.voice_shortcut_phrase_title)
            .setView(padded(phrase))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val words = phrase.text.toString().trim()
                if (words.length < 2) toast(getString(R.string.voice_shortcut_too_short)) else chooseKind(words)
            }
            .show()
    }

    private fun chooseKind(words: String) {
        ListSheet.menu(this, getString(R.string.voice_shortcut_kind_title, words), listOf(
            getString(R.string.voice_shortcut_kind_screen) to { chooseScreen(words) },
            getString(R.string.voice_shortcut_kind_url) to
                { askValue(words, VoiceShortcut.Kind.URL, R.string.voice_shortcut_url_hint) },
            getString(R.string.voice_shortcut_kind_command) to
                { askValue(words, VoiceShortcut.Kind.COMMAND, R.string.voice_shortcut_command_hint) },
        ))
    }

    private fun chooseScreen(words: String) {
        ListSheet.menu(this, getString(R.string.voice_shortcut_kind_title, words), VoiceScreen.entries.map { screen ->
            getString(screen.section.titleRes) to { save(VoiceShortcut(words, VoiceShortcut.Kind.SCREEN, screen.name)) }
        })
    }

    private fun askValue(words: String, kind: VoiceShortcut.Kind, hintRes: Int) {
        val field = android.widget.EditText(this).apply {
            hint = getString(hintRes)
            setSingleLine()
            if (kind == VoiceShortcut.Kind.URL) inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(getString(R.string.voice_shortcut_kind_title, words))
            .setView(padded(field))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val value = field.text.toString().trim()
                if (value.isEmpty()) return@setPositiveButton
                save(VoiceShortcut(words, kind, value))
            }
            .show()
    }

    private fun save(shortcut: VoiceShortcut) {
        VoiceShortcutStore.add(this, shortcut)
        toast(getString(R.string.voice_shortcut_saved, shortcut.phrase))
        render()
    }

    private fun padded(view: View): View = LinearLayout(this).apply {
        setPadding(dp(20), dp(8), dp(20), 0)
        addView(view, LinearLayout.LayoutParams(-1, -2))
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
