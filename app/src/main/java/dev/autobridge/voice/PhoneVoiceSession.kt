package dev.autobridge.voice

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.graphics.Typeface
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.autobridge.R
import dev.autobridge.bridge.AutoBridgeSessionManager
import dev.autobridge.bridge.BridgeSource
import dev.autobridge.logging.StructuredLog
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import dev.autobridge.ui.AppFonts

/**
 * The Home microphone: show what the phone's speech service heard, then run it.
 *
 * Runs through [VoiceCommandParser] and
 * [CommandValidator], and only then reaches the app's own entry points, which the host Activity
 * supplies as [Actions] - the same browser, Send to Car and navigation the rest of the phone UI
 * uses. A transcript the parser does not recognise goes to [Actions.runAgentCommand], the Agent
 * parser this microphone used before, so nothing it understood is lost.
 */
class PhoneVoiceSession(private val activity: Activity, private val actions: Actions) {

    /** What a recognised command may do on the phone. Implemented by MainActivity. */
    interface Actions {
        fun openUrl(url: String)
        fun openBrowser()
        fun goHome()
        fun goBack()
        /** Opens a home section the way tapping its tile does. */
        fun openSection(section: dev.autobridge.library.HomeSection)
        /** The pre-existing Agent path, for anything the voice grammar does not cover. */
        fun runAgentCommand(text: String)
    }

    private var dialog: AlertDialog? = null
    private var status: TextView? = null
    private var heard: TextView? = null
    private var pending: (() -> Unit)? = null
    private var editing: (() -> Unit)? = null

    /**
     * A transcript the phone's own speech service produced, run through the voice
     * grammar and the driver's own commands first, with Run and Edit when it is not understood.
     */
    fun handleTranscript(text: String) {
        showDialog()
        dialog?.setTitle(R.string.voice_test_transcript)
        heard?.text = text
        handle(text, heardAs = text, allowAuto = true)
    }

    /** The Activity went to the background: close the dialog. */
    fun stop() = dismiss()

    /**
     * Parses [text] and runs it, or offers to. [heardAs] is what was heard, kept so a fix the
     * driver types can be remembered against it.
     *
     * Runs at once only when the command was understood: a transcript nothing recognised used to
     * go straight to the Agent too, and a misheard word then did whatever the Agent made of it
     * before the driver could see the mistake. Now it waits, with Edit beside Run.
     */
    private fun handle(text: String, heardAs: String, allowAuto: Boolean) {
        val command = VoiceCommandParser.parse(text, VoiceShortcutStore.all(activity))
        StructuredLog.i("VOICE", "phone voice command ${command.action} ${command.target} conf=${command.confidence}")
        val validation = CommandValidator.validate(command)
        val run: (() -> Unit)? = when (validation) {
            is Validation.Valid -> ({ execute(validation.command) })
            is Validation.Rejected ->
                if (validation.reason == Validation.Reason.UNKNOWN_COMMAND) ({ actions.runAgentCommand(command.text.ifBlank { text }) })
                else null
        }
        val understood = when (validation) {
            is Validation.Valid -> validation.command.autoExecute
            is Validation.Rejected -> validation.reason == Validation.Reason.UNKNOWN_COMMAND &&
                dev.autobridge.agent.AgentCommandParser.parse(text) != null
        }
        val recognised = validation is Validation.Valid || understood
        val auto = allowAuto && VoiceSettings.autoExecute(activity) && understood
        val positive = dialog?.getButton(DialogInterface.BUTTON_POSITIVE)
        val neutral = dialog?.getButton(DialogInterface.BUTTON_NEUTRAL)
        when {
            run == null -> {
                status?.text = activity.getString(R.string.voice_home_unsafe)
                positive?.visibility = View.GONE
            }
            auto -> {
                dismiss()
                run()
                return
            }
            !allowAuto -> {
                // A corrected command: the driver already said Run by fixing it.
                dismiss()
                run()
                return
            }
            else -> {
                status?.text = if (recognised) "" else activity.getString(R.string.voice_home_check_words)
                positive?.text = activity.getString(R.string.voice_home_run)
                positive?.visibility = View.VISIBLE
                pending = { dismiss(); run() }
            }
        }
        neutral?.text = activity.getString(R.string.voice_home_edit)
        neutral?.visibility = View.VISIBLE
        editing = { startEditing(heardAs) }
    }

    /**
     * Swaps the transcript for an editable copy. Run executes the fixed words; with "remember"
     * ticked (the default) the fix is saved as one of the driver's commands, so the next time
     * the same thing is heard it means what was typed here ([VoiceShortcut.Kind.COMMAND]).
     */
    private fun startEditing(heardAs: String) {
        val content = heard?.parent as? LinearLayout ?: return
        val field = android.widget.EditText(activity).apply {
            setText(heardAs)
            setSelection(heardAs.length)
            textSize = 19f
            setTextColor(AutoBridgeDesign.TEXT)
            setSingleLine()
        }
        val remember = android.widget.CheckBox(activity).apply {
            isChecked = true
            text = activity.getString(R.string.voice_home_remember_fix)
            setTextColor(AutoBridgeDesign.TEXT_MUTED)
        }
        heard?.let { content.removeView(it) }
        content.addView(field)
        content.addView(remember)
        field.requestFocus()
        status?.text = activity.getString(R.string.voice_home_edit_hint)
        dialog?.getButton(DialogInterface.BUTTON_NEUTRAL)?.visibility = View.GONE
        val positive = dialog?.getButton(DialogInterface.BUTTON_POSITIVE)
        positive?.text = activity.getString(R.string.voice_home_run)
        positive?.visibility = View.VISIBLE
        pending = {
            val fixed = field.text.toString().trim()
            if (fixed.isNotEmpty()) {
                if (remember.isChecked && VoiceShortcutMatcher.key(fixed) != VoiceShortcutMatcher.key(heardAs) &&
                    VoiceShortcutMatcher.key(heardAs).length >= 2
                ) {
                    VoiceShortcutStore.add(activity, VoiceShortcut(heardAs, VoiceShortcut.Kind.COMMAND, fixed))
                    toast(activity.getString(R.string.voice_home_fix_saved, heardAs, fixed))
                }
                handle(fixed, heardAs = heardAs, allowAuto = false)
            }
        }
    }

    private fun execute(command: ValidatedCommand) {
        val url = command.url
        when (command.command.action) {
            VoiceAction.GO_HOME -> actions.goHome()
            VoiceAction.GO_BACK -> actions.goBack()
            VoiceAction.OPEN_SCREEN -> command.command.screen?.let { actions.openSection(it.section) }
            VoiceAction.SEND_TO_CAR -> if (url != null) sendToCar(url)
            VoiceAction.OPEN_APP, VoiceAction.SEARCH, VoiceAction.PLAY, VoiceAction.OPEN_URL ->
                if (url == null) actions.openBrowser() else actions.openUrl(url)
            VoiceAction.MEDIA_NEXT, VoiceAction.MEDIA_PREVIOUS, VoiceAction.MEDIA_PAUSE -> controlMedia(command.command.action)
            VoiceAction.NAVIGATE -> command.command.query?.let(::navigate)
            VoiceAction.UNKNOWN -> Unit
        }
    }

    private fun controlMedia(action: VoiceAction) {
        VoiceMediaControl.run(activity, action) { ok ->
            toast(activity.getString(if (ok) VoiceMediaControl.doneText(action) else R.string.voice_media_unavailable))
        }
    }

    /** Google Maps' navigation intent, or any app that takes a place, when Maps is not installed. */
    private fun navigate(destination: String) {
        val maps = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse(dev.autobridge.browser.MapsHandoff.navigationUri(destination))
        )
        val geo = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse("geo:0,0?q=" + android.net.Uri.encode(destination))
        )
        val started = runCatching { activity.startActivity(maps); true }.getOrElse {
            runCatching { activity.startActivity(geo); true }.getOrDefault(false)
        }
        toast(
            if (started) activity.getString(R.string.voice_navigating, destination)
            else activity.getString(R.string.voice_no_navigation_app)
        )
    }

    /** The shared Send to Car path, with the same messages the phone controller shows. */
    private fun sendToCar(url: String) {
        val result = AutoBridgeSessionManager.sendToCar(activity, BridgeSource(url = url, origin = BridgeSource.Origin.PHONE))
        toast(
            when (result) {
                is AutoBridgeSessionManager.SendResult.Opened -> activity.getString(R.string.bridge_controller_sent)
                AutoBridgeSessionManager.SendResult.Pending -> activity.getString(R.string.bridge_controller_queued_for_connect)
                is AutoBridgeSessionManager.SendResult.Refused -> activity.getString(result.error.messageRes)
            }
        )
    }

    private fun showDialog() {
        dismiss()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(22), activity.dp(8), activity.dp(22), 0)
        }
        status = TextView(activity).apply {
            textSize = 14f
            setTextColor(AutoBridgeDesign.TEXT_MUTED)
        }
        heard = TextView(activity).apply {
            textSize = 19f
            setTextColor(AutoBridgeDesign.TEXT)
            typeface = AppFonts.medium()
            setPadding(0, activity.dp(10), 0, 0)
        }
        content.addView(status)
        content.addView(heard)
        val built = AlertDialog.Builder(activity, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(R.string.voice_test_transcript)
            .setView(content)
            .setNegativeButton(R.string.voice_action_cancel, null)
            .setPositiveButton(R.string.voice_home_run, null)
            .setNeutralButton(R.string.voice_home_edit, null)
            .create()
        built.setOnShowListener {
            // Set here rather than in the builder so a tap does not also dismiss the dialog.
            built.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener { pending?.invoke() }
            built.getButton(DialogInterface.BUTTON_NEUTRAL).apply {
                visibility = View.GONE
                setOnClickListener { editing?.invoke() }
            }
        }
        dialog = built
        built.show()
    }

    private fun dismiss() {
        dialog?.let { runCatching { it.dismiss() } }
        dialog = null
        status = null
        heard = null
        pending = null
        editing = null
    }

    private fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
}
