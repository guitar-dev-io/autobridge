package dev.autobridge.youtube

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import dev.autobridge.R
import dev.autobridge.i18n.AppLocale
import dev.autobridge.ui.AutoBridgeDesign
import dev.autobridge.ui.AutoBridgeDesign.stack
import dev.autobridge.ui.SettingsUi

/**
 * Settings for the YouTube add-ons.
 *
 * Every feature is off until switched on here: SponsorBlock changes what is played and talks to a
 * third-party service, forcing the highest quality overrides a choice the site made about the
 * connection, and skipping ads is something YouTube looks for and may answer with an interstitial of
 * its own. The category list stays visible while SponsorBlock is off — greyed rather than hidden —
 * so it is obvious what turning it on will do before it is turned on.
 */
class YouTubeSettingsActivity : Activity() {

    companion object {
        fun intent(context: Context): Intent = Intent(context, YouTubeSettingsActivity::class.java)
    }

    // Every accent use here is a control or its state (ON badges, values, pills), so it takes
    // the user's accent from Settings > Appearance rather than the video section hue.
    private val accent get() = AutoBridgeDesign.ACCENT

    /** Applies the Settings &gt; Language choice; see [AppLocale.rebase]. */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(dev.autobridge.ui.AppearanceContext.wrap(AppLocale.rebase(newBase)))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dev.autobridge.settings.AppearanceStore.refreshPalette(this)
        super.onCreate(savedInstanceState)
        // Status and navigation bar colours and icons follow the page (light pages need dark icons).
        dev.autobridge.settings.ScreenAppearance.applyWindow(this)
        render()
    }

    private fun render() {
        val body = AutoBridgeDesign.body(this)
        val sponsorOn = YouTubeSettings.sponsorBlockEnabled(this)

        val addOns = ArrayList<View>()
        addOns.add(
            toggleRow(
                title = "Auto highest quality",
                icon = R.drawable.ic_menu_movie,
                on = YouTubeSettings.autoHighestQuality(this),
                onCaption = "Picks the best stream the player offers",
                offCaption = "YouTube chooses, as usual"
            ) {
                YouTubeSettings.setAutoHighestQuality(this, !YouTubeSettings.autoHighestQuality(this))
                render()
            }
        )

        addOns.add(
            toggleRow(
                title = "Skip video ads",
                icon = R.drawable.ic_menu_block,
                on = YouTubeSettings.adSkipEnabled(this),
                onCaption = "Presses Skip, or seeks past an unskippable ad",
                offCaption = "Ads play as YouTube sends them"
            ) {
                YouTubeSettings.setAdSkipEnabled(this, !YouTubeSettings.adSkipEnabled(this))
                render()
            }
        )

        addOns.add(
            toggleRow(
                title = "Skip crowd-sourced segments",
                icon = R.drawable.ic_menu_community,
                on = sponsorOn,
                onCaption = "Looks up segments at sponsor.ajay.app",
                offCaption = "No lookups, nothing skipped"
            ) {
                YouTubeSettings.setSponsorBlockEnabled(this, !sponsorOn)
                render()
            }
        )
        body.stack(SettingsUi.group(this, "Playback and ads", addOns))
        // It is community data skipped by script on someone else's website: say plainly it is best effort.
        body.stack(
            TextView(this).apply {
                text = getString(R.string.youtube_sponsorblock_caveat)
                textSize = 13f
                setTextColor(AutoBridgeDesign.TEXT_MUTED)
                setPadding(0, (4 * resources.displayMetrics.density).toInt(), 0, (4 * resources.displayMetrics.density).toInt())
            },
            gap = 12
        )

        // Nothing below applies while SponsorBlock is off, so its choices come with it.
        if (sponsorOn) body.stack(SettingsUi.group(this, "SponsorBlock categories", SponsorCategory.entries.map { category ->
            val enabled = YouTubeSettings.isCategoryEnabled(this, category)
            SettingsUi.switchRow(this, category.label, category.caption, checked = enabled) {
                YouTubeSettings.setCategoryEnabled(this, category, !enabled)
                render()
            }
        }))

        body.stack(
            SettingsUi.card(this, listOf(SettingsUi.captionRow(
                this,
                "What skipping ads can and cannot do",
                "A pre-roll is served from the same address as the video itself, so it " +
                    "cannot be blocked without blocking playback. It is ended from inside the " +
                    "page instead, which means it may flash up for a moment first. YouTube " +
                    "detects ad skipping and may ask you to turn it off. Banner ads elsewhere on " +
                    "the web are handled by Block ads and trackers in Browser settings."
            ))),
            gap = 16
        )

        body.stack(
            SettingsUi.card(this, listOf(SettingsUi.captionRow(
                this,
                "Where the data comes from",
                "Segments are submitted by SponsorBlock users. A lookup sends only a " +
                    "four-character hash of the video id, so the service is told a bucket of " +
                    "videos rather than which one is playing."
            ))),
            gap = 16
        )

        AutoBridgeDesign.showPage(
            this,
            AutoBridgeDesign.page(
                context = this,
                header = AutoBridgeDesign.header(
                    context = this,
                    title = "YouTube",
                    subtitle = addOnSummary(),
                    onBack = { finish() }
                ),
                body = body
            )
        )
    }

    /** Names what is actually on, so the header is not "Add-ons off" while ad skipping is on. */
    private fun addOnSummary(): String {
        val on = buildList {
            if (YouTubeSettings.adSkipEnabled(this@YouTubeSettingsActivity)) add("Ad skip")
            if (YouTubeSettings.sponsorBlockEnabled(this@YouTubeSettingsActivity)) add("SponsorBlock")
            if (YouTubeSettings.autoHighestQuality(this@YouTubeSettingsActivity)) add("Auto quality")
        }
        return if (on.isEmpty()) "Add-ons off" else on.joinToString(" · ") + " on"
    }

    /**
     * A row that is a switch.
     */
    private fun toggleRow(
        title: String,
        icon: Int,
        on: Boolean,
        onCaption: String,
        offCaption: String,
        onClick: () -> Unit
    ): View = SettingsUi.switchRow(
        context = this,
        title = title,
        caption = if (on) onCaption else offCaption,
        icon = icon,
        accent = accent,
        checked = on,
        onToggle = onClick
    )
}
