package dev.autobridge.googleplaces

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.gms.maps.model.LatLng
import com.google.android.libraries.places.api.Places
import com.google.android.libraries.places.api.model.Place
import com.google.android.libraries.places.api.model.RectangularBounds
import com.google.android.libraries.places.widget.BasicPlaceAutocomplete
import com.google.android.libraries.places.widget.PlaceDetailsFragment
import com.google.android.libraries.places.widget.PlaceLoadListener
import java.util.Locale

/**
 * Google's search as you type, then Google's page about the place, both drawn by the Places UI
 * Kit. All that leaves this screen is a position to drive to: what the page says about the place
 * is Google's and is not copied into AutoBridge (docs/SEARCH.md).
 */
class GooglePlacesActivity : AppCompatActivity() {
    private lateinit var holder: FrameLayout
    private lateinit var message: TextView
    private lateinit var use: Button
    private var found: LatLng? = null

    private val typing = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val id = if (result.resultCode == RESULT_OK && data != null) BasicPlaceAutocomplete.getPlaceFromIntent(data)?.id else null
        when {
            id != null -> show(id)
            result.resultCode == RESULT_CANCELED -> if (found == null) finish()
            else -> fail(data?.let { BasicPlaceAutocomplete.getResultStatusFromIntent(it)?.statusMessage })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        delegate.localNightMode =
            if (intent.getBooleanExtra(EXTRA_DARK, true)) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        // Before the fragments come back, which need it. Another key may have been entered since.
        val key = intent.getStringExtra(EXTRA_KEY).orEmpty()
        if (key.isEmpty()) {
            super.onCreate(null)
            return finish()
        }
        if (Places.isInitialized()) Places.deinitialize()
        Places.initializeWithNewPlacesApiEnabled(applicationContext, key, Locale.forLanguageTag(intent.getStringExtra(EXTRA_LANGUAGE) ?: "th"))
        // Not restored: the page would be loaded, and billed, once more behind the search.
        super.onCreate(null)
        build()
        ask()
    }

    private fun build() {
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        holder = FrameLayout(this).apply { id = View.generateViewId() }
        message = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 16f
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        use = Button(this).apply {
            setText(R.string.google_places_use)
            isEnabled = false
            setOnClickListener { finishWith() }
        }
        val again = Button(this).apply {
            setText(R.string.google_places_again)
            setOnClickListener { ask() }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(FrameLayout(context).apply {
                addView(holder, FrameLayout.LayoutParams(-1, -1))
                addView(message, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(LinearLayout(context).apply {
                setPadding(dp(12), dp(8), dp(12), dp(8))
                addView(again.apply { minimumHeight = dp(56) }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(use.apply { minimumHeight = dp(56) }, LinearLayout.LayoutParams(0, -2, 2f))
            }, LinearLayout.LayoutParams(-1, -2))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
    }

    private fun ask() {
        val lat = intent.getDoubleExtra(EXTRA_LAT, Double.NaN)
        val lon = intent.getDoubleExtra(EXTRA_LON, Double.NaN)
        typing.launch(BasicPlaceAutocomplete.createIntent(this) {
            setInitialQuery(intent.getStringExtra(EXTRA_QUERY).orEmpty())
            if (!lat.isNaN() && !lon.isNaN()) setLocationBias(RectangularBounds.newInstance(
                LatLng((lat - AROUND).coerceAtLeast(-90.0), lon - AROUND), LatLng((lat + AROUND).coerceAtMost(90.0), lon + AROUND)))
        })
    }

    private fun show(id: String) {
        found = null
        use.isEnabled = false
        message.text = ""
        val page = PlaceDetailsFragment.newInstance(PlaceDetailsFragment.STANDARD_CONTENT)
        page.setPlaceLoadListener(object : PlaceLoadListener {
            override fun onSuccess(place: Place) {
                found = place.location
                use.isEnabled = found != null
            }

            override fun onFailure(e: Exception) = fail(e.message)
        })
        supportFragmentManager.beginTransaction().replace(holder.id, page).commitNow()
        page.loadWithPlaceId(id)
    }

    private fun fail(reason: String?) {
        message.text = getString(R.string.google_places_failed, reason ?: "?")
    }

    private fun finishWith() {
        val at = found ?: return
        setResult(RESULT_OK, Intent().putExtra(EXTRA_LAT, at.latitude).putExtra(EXTRA_LON, at.longitude))
        finish()
    }

    private companion object {
        // The same words in :app, dev.autobridge.navigation.search.GoogleSearch.
        const val EXTRA_KEY = "key"
        const val EXTRA_QUERY = "query"
        const val EXTRA_LAT = "lat"
        const val EXTRA_LON = "lon"
        const val EXTRA_LANGUAGE = "language"
        const val EXTRA_DARK = "dark"

        /** Degrees each way that count as near, about fifty kilometres. */
        const val AROUND = 0.5
    }
}
