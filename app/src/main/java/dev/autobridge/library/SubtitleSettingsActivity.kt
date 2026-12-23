package dev.autobridge.library

import dev.autobridge.R
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.autobridge.logging.StructuredLog
import dev.autobridge.i18n.AppLocale
import dev.autobridge.subtitles.SubtitleLanguage
import dev.autobridge.subtitles.SubtitleLanguages
import dev.autobridge.subtitles.SubtitleSettings
import dev.autobridge.subtitles.TranslationEngine
import dev.autobridge.subtitles.opusmt.OpusMtAvailability
import dev.autobridge.subtitles.opusmt.OpusMtCatalog
import dev.autobridge.subtitles.opusmt.OpusMtModel
import dev.autobridge.subtitles.opusmt.OpusMtModelLayout
import dev.autobridge.subtitles.opusmt.OpusMtModelStore
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.dp
import dev.autobridge.ui.AutoBridgeDesign.stack
import java.io.FileNotFoundException
import java.util.Locale
import kotlin.concurrent.thread
import dev.autobridge.ui.AppFonts

/**
 * The Subtitles section of settings: whether a track is translated, by which engine, between
 * which languages, and - for Opus-MT - which models are on disk.
 *
 * Everything here writes through [SubtitleSettings], which the playback service's
 * [dev.autobridge.subtitles.SubtitleController] listens to, so a change made on this screen rebinds
 * the engine mid-playback without a round trip through the player. Nothing here needs a running
 * player.
 *
 * The model rows are the one part that touches disk and network, so a download or a delete runs on
 * a background thread and the screen is re-rendered on the main thread when it returns; the rest is
 * SharedPreferences writes that are cheap enough to do inline.
 */
class SubtitleSettingsActivity : Activity() {

    companion object {
        fun intent(context: Context): Intent = Intent(context, SubtitleSettingsActivity::class.java)
    }

    // Every accent use here is a control or its state (ON badges, values, pills), so it takes
    // the user's accent from Settings > Appearance rather than the video section hue.
    private val accent get() = AutoBridgeDesign.ACCENT

    /** Set while a download is in flight, so a second tap does not start a parallel fetch. */
    @Volatile
    private var downloading = false

    /** Applies the Settings &gt; Language choice; see [AppLocale.rebase]. */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        super.onCreate(savedInstanceState)
        // Status and navigation bar colours and icons follow the page (light pages need dark icons).
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val body = AutoBridgeDesign.body(this)

        body.stack(AutoBridgeDesign.sectionLabel(this, getString(R.string.subtitle_section)), gap = 2)

        // PlayerActivity hides the button that opens this screen when the engines are not in the
        // build; this is what any other way in gets, rather than a toggle that cannot do anything.
        if (!SubtitleSettings.isSupported) {
            body.stack(
                hintRow(
                    getString(R.string.subtitle_unsupported)
                )
            )
            AutoBridgeDesign.showPage(this, page(body))
            return
        }

        val enabled = SubtitleSettings.enabled(this)
        body.stack(
            toggleRow(
                title = getString(R.string.subtitle_translate),
                icon = R.drawable.ic_menu_translate,
                on = enabled,
                onCaption = getString(R.string.subtitle_translate_on),
                offCaption = getString(R.string.subtitle_translate_off)
            ) {
                SubtitleSettings.setEnabled(this, !enabled)
            }
        )

        if (!enabled) {
            AutoBridgeDesign.showPage(this, page(body))
            return
        }

        val engine = SubtitleSettings.engine(this)
        body.stack(
            choiceRow(getString(R.string.subtitle_engine), engine.label, getString(engine.captionRes)) {
                choose(getString(R.string.subtitle_engine), TranslationEngine.entries, engine, { it.label }) {
                    SubtitleSettings.setEngine(this, it)
                }
            }
        )

        val source = languageName(SubtitleSettings.sourceLanguage(this))
        body.stack(
            choiceRow(getString(R.string.subtitle_from), source, getString(R.string.subtitle_from_caption)) {
                chooseLanguage(getString(R.string.subtitle_from), SubtitleSettings.sourceLanguage(this)) {
                    SubtitleSettings.setSourceLanguage(this, it)
                }
            }
        )

        val target = languageName(SubtitleSettings.targetLanguage(this))
        body.stack(
            choiceRow(getString(R.string.subtitle_to), target, getString(R.string.subtitle_to_caption)) {
                chooseLanguage(getString(R.string.subtitle_to), SubtitleSettings.targetLanguage(this)) {
                    SubtitleSettings.setTargetLanguage(this, it)
                }
            }
        )

        val showOriginal = SubtitleSettings.showOriginal(this)
        body.stack(
            toggleRow(
                title = getString(R.string.subtitle_original),
                icon = R.drawable.ic_menu_subtitles,
                on = showOriginal,
                onCaption = getString(R.string.subtitle_original_on),
                offCaption = getString(R.string.subtitle_original_off)
            ) {
                SubtitleSettings.setShowOriginal(this, !showOriginal)
            }
        )

        if (SubtitleSettings.sourceLanguage(this)
                .equals(SubtitleSettings.targetLanguage(this), ignoreCase = true)
        ) {
            body.stack(
                hintRow(getString(R.string.subtitle_same_language))
            )
        }

        // The model section is Opus-MT's alone: ML Kit manages its own compact models through Play
        // Services and has nothing for this screen to download or free.
        if (engine == TranslationEngine.OPUS_MT) renderOpusMtModels(body)

        AutoBridgeDesign.showPage(this, page(body))
    }

    private fun renderOpusMtModels(body: LinearLayout) {
        body.stack(AutoBridgeDesign.sectionLabel(this, getString(R.string.subtitle_models)), gap = 2)

        val wifiOnly = SubtitleSettings.downloadOnWifiOnly(this)
        body.stack(
            toggleRow(
                title = getString(R.string.subtitle_wifi_only),
                icon = R.drawable.ic_browser_download,
                on = wifiOnly,
                onCaption = getString(R.string.subtitle_wifi_only_on),
                offCaption = getString(R.string.subtitle_wifi_only_off)
            ) {
                SubtitleSettings.setDownloadOnWifiOnly(this, !wifiOnly)
            }
        )

        val model = OpusMtCatalog.model(
            SubtitleSettings.sourceLanguage(this),
            SubtitleSettings.targetLanguage(this)
        )
        if (model != null) {
            val installed = OpusMtModelStore.isInstalled(this, model)
            val availabilityNote = if (model.availability == OpusMtAvailability.UNVERIFIED) {
                getString(R.string.subtitle_unverified)
            } else {
                getString(R.string.subtitle_model_size, OpusMtModelLayout.formatSize(OpusMtCatalog.APPROXIMATE_BYTES))
            }
            body.stack(
                choiceRow(
                    title = pairName(model),
                    value = when {
                        downloading -> getString(R.string.subtitle_downloading)
                        installed -> getString(R.string.subtitle_installed)
                        else -> getString(R.string.subtitle_download)
                    },
                    caption = if (installed) getString(R.string.subtitle_on_device) else availabilityNote
                ) {
                    if (!downloading && !installed) startDownload(model.source, model.target)
                }
            )
        }

        val onDisk = OpusMtModelStore.installed(this)
        if (onDisk.isNotEmpty()) {
            val total = onDisk.sumOf { it.bytes }
            onDisk.forEach { entry ->
                body.stack(
                    choiceRow(
                        title = entry.model?.let(::pairName) ?: entry.id,
                        value = OpusMtModelLayout.formatSize(entry.bytes),
                        caption = getString(R.string.subtitle_tap_remove)
                    ) {
                        confirmDelete(entry.id, entry.model?.let(::pairName) ?: entry.id)
                    }
                )
            }
            if (onDisk.size > 1) {
                body.stack(
                    hintRow(
                        getString(R.string.subtitle_free_up_hint, OpusMtModelLayout.formatSize(total))
                    )
                )
                body.stack(
                    toggleRow(
                        title = getString(R.string.subtitle_free_up),
                        icon = R.drawable.ic_menu_storage,
                        on = false,
                        onCaption = "",
                        offCaption = getString(R.string.subtitle_free_up_caption)
                    ) {
                        freeUpSpace()
                    }
                )
            }
        }
    }

    private fun startDownload(sourceCode: String, targetCode: String) {
        val model = OpusMtCatalog.model(sourceCode, targetCode) ?: return
        if (!OpusMtModelStore.isDownloadAllowed(this, SubtitleSettings.downloadOnWifiOnly(this))) {
            toast(getString(R.string.subtitle_not_allowed))
            return
        }
        downloading = true
        render()
        thread(name = "opus-mt-download") {
            val result = runCatching { OpusMtModelStore.download(applicationContext, model) }
            downloading = false
            runOnUiThread {
                result.onFailure { error ->
                    val message = if (error is FileNotFoundException) {
                        getString(R.string.subtitle_no_model, pairName(model))
                    } else {
                        getString(R.string.subtitle_download_failed, error.message ?: error.javaClass.simpleName)
                    }
                    StructuredLog.w("SUBTITLE", "opus-mt download from settings failed: ${error.message}")
                    toast(message)
                }
                render()
            }
        }
    }

    private fun confirmDelete(id: String, label: String) {
        AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(getString(R.string.subtitle_remove_title, label))
            .setMessage(getString(R.string.subtitle_remove_message))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.subtitle_remove) { _, _ ->
                thread(name = "opus-mt-delete") {
                    OpusMtModelStore.delete(applicationContext, id)
                    runOnUiThread { render() }
                }
            }
            .show()
    }

    private fun freeUpSpace() {
        val keep = OpusMtCatalog.model(
            SubtitleSettings.sourceLanguage(this),
            SubtitleSettings.targetLanguage(this)
        )?.id
        thread(name = "opus-mt-cleanup") {
            val freed = OpusMtModelStore.deleteOthers(applicationContext, setOfNotNull(keep))
            runOnUiThread {
                if (freed > 0) toast(getString(R.string.subtitle_freed, OpusMtModelLayout.formatSize(freed)))
                render()
            }
        }
    }

    private fun chooseLanguage(title: String, current: String, onPick: (String) -> Unit) {
        choose(title, SubtitleLanguages.all, SubtitleLanguages.find(current), { it?.let { language -> languageName(language.code) } ?: "" }) { picked ->
            picked?.let { onPick(it.code) }
        }
    }

    /** The language's name in the app's language, from the system's own list. */
    private fun languageName(code: String): String {
        val locale = resources.configuration.locales[0]
        return Locale.forLanguageTag(code).getDisplayLanguage(locale).replaceFirstChar { it.titlecase(locale) }
    }

    private fun pairName(model: OpusMtModel): String =
        getString(R.string.subtitle_pair, languageName(model.source), languageName(model.target))

    private fun toast(message: String) =
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()

    private fun page(body: LinearLayout): View = AutoBridgeDesign.page(
        context = this,
        header = AutoBridgeDesign.header(
            context = this,
            title = getString(R.string.subtitle_title),
            subtitle = getString(R.string.subtitle_title_caption),
            onBack = { finish() }
        ),
        body = body
    )

    private fun toggleRow(
        title: String,
        icon: Int,
        on: Boolean,
        onCaption: String,
        offCaption: String,
        onToggle: () -> Unit
    ): View = AutoBridgeDesign.contentRow(
        context = this,
        title = title,
        subtitle = if (on) onCaption else offCaption,
        accent = if (on) accent else AutoBridgeDesign.TEXT_MUTED,
        badgeIcon = icon,
        checked = on,
        onClick = {
            onToggle()
            render()
        }
    )

    private fun hintRow(text: String): View = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(AutoBridgeDesign.TEXT_MUTED)
        setPadding(dp(14), dp(6), dp(14), dp(6))
    }

    /** Mirror of [VideoSettingsActivity.choiceRow]; kept local for the same reasons noted there. */
    private fun choiceRow(
        title: String,
        value: String,
        caption: String,
        onClick: () -> Unit
    ): View = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = AutoBridgeDesign.tappable(this@SubtitleSettingsActivity, AutoBridgeDesign.SURFACE, 16, accent)
        isClickable = true
        isFocusable = true
        contentDescription = "$title, $value"
        setPadding(dp(14), dp(12), dp(10), dp(12))

        val labels = LinearLayout(this@SubtitleSettingsActivity).apply {
            orientation = LinearLayout.VERTICAL
        }
        labels.addView(TextView(this@SubtitleSettingsActivity).apply {
            this.text = title
            textSize = 15f
            setTextColor(AutoBridgeDesign.TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        labels.addView(TextView(this@SubtitleSettingsActivity).apply {
            this.text = caption
            textSize = 13f
            setTextColor(AutoBridgeDesign.TEXT_MUTED)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        })
        addView(labels, LinearLayout.LayoutParams(0, -2, 1f))

        addView(TextView(this@SubtitleSettingsActivity).apply {
            this.text = value
            textSize = 14f
            setTextColor(accent)
            gravity = Gravity.END
            maxLines = 1
            typeface = AppFonts.medium()
            setPadding(dp(8), 0, dp(6), 0)
        }, LinearLayout.LayoutParams(-2, -2))
        addView(dev.autobridge.ui.GlyphIcons.IconTextView(this@SubtitleSettingsActivity).apply {
            this.text = "›"
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(AutoBridgeDesign.TEXT_MUTED)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(18), -2))

        setOnClickListener { onClick() }
    }

    private fun <T> choose(
        title: String,
        options: List<T>,
        current: T,
        label: (T) -> String,
        onPick: (T) -> Unit
    ) {
        val labels = options.map { option ->
            if (option == current) "● " + label(option) else "   " + label(option)
        }
        AlertDialog.Builder(this, dev.autobridge.settings.ScreenAppearance.dialogTheme())
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, index ->
                onPick(options[index])
                render()
            }
            .show()
    }
}
