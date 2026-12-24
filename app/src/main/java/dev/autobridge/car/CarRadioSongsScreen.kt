package dev.autobridge.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import dev.autobridge.R
import dev.autobridge.core.state.RecentActivityStore
import dev.autobridge.radio.RadioSongStore

/**
 * The songs radio stations have named, newest first: "what was that song?" answered on the car.
 *
 * Read-only rows (a song is not something to play back), four to a page like
 * [CarBrowserHistoryScreen], with the same confirm-then-clear header action. The list repaints
 * while open when the station moves on to a new song.
 */
class CarRadioSongsScreen(carContext: CarContext) : Screen(carContext) {
    private var page = 0
    private val onChanged: () -> Unit = {
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) invalidate()
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) { RadioSongStore.addListener(onChanged) }
            override fun onStop(owner: LifecycleOwner) { RadioSongStore.removeListener(onChanged) }
        })
    }

    override fun onGetTemplate(): Template {
        val songs = RadioSongStore.songs(carContext)
        page = page.coerceAtMost((songs.size - 1).coerceAtLeast(0) / PAGE)
        val items = ItemList.Builder().setNoItemsMessage(carContext.getString(R.string.radio_songs_empty))
        if (page > 0) {
            items.addItem(Row.Builder().setTitle(carContext.getString(R.string.car_browser_history_previous))
                .setOnClickListener { page--; invalidate() }.build())
        }
        songs.drop(page * PAGE).take(PAGE).forEach { song ->
            val age = RecentActivityStore.relativeAge(carContext, song.heardAtMs)
            val detail = listOfNotNull(
                song.artist,
                song.station.takeIf { it.isNotBlank() },
                age.takeIf { it.isNotBlank() }
            ).joinToString("  •  ")
            items.addItem(
                Row.Builder()
                    .setTitle(song.song)
                    .setImage(CarIcons.of(carContext, R.drawable.ic_browser_music))
                    .apply { if (detail.isNotBlank()) addText(detail) }
                    .build()
            )
        }
        if ((page + 1) * PAGE < songs.size) {
            items.addItem(Row.Builder().setTitle(carContext.getString(R.string.car_iptv_show_more))
                .setOnClickListener { page++; invalidate() }.build())
        }
        return ListTemplate.Builder()
            .setHeader(
                Header.Builder()
                    .setTitle(carContext.getString(R.string.radio_songs_title))
                    .setStartHeaderAction(Action.BACK)
                    .apply {
                        if (songs.isNotEmpty()) {
                            addEndHeaderAction(
                                Action.Builder()
                                    .setIcon(CarIcons.of(carContext, CarIcons.CLEAR))
                                    .setOnClickListener {
                                        screenManager.push(
                                            CarConfirmClearScreen(
                                                carContext,
                                                R.string.car_radio_songs_clear_title,
                                                R.string.car_radio_songs_clear_message
                                            ) {
                                                RadioSongStore.clear(carContext)
                                                page = 0
                                                invalidate()
                                            }
                                        )
                                    }
                                    .build()
                            )
                        }
                    }
                    .build()
            )
            .setSingleList(items.build())
            .build()
    }

    private companion object {
        const val PAGE = 4
    }
}
