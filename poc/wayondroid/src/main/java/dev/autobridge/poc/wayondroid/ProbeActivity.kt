package dev.autobridge.poc.wayondroid

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** The probe's one screen. Nothing runs until Start is pressed; leaving for good ends every child. */
class ProbeActivity : Activity() {
    private companion object {
        const val TAG = "WayondroidProbe"
        const val TICK_MS = 5_000L
        const val PADDING_DP = 20
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private var probe: ChildProcessProbe? = null
    private var startedAt = 0L
    private var lastAlive = 0

    // Read before the children start and not again: reading runs `getprop`, a child process itself,
    // and every extra one during a run would make Android end one more of the probe's.
    private lateinit var facts: HostFacts

    private val tick = object : Runnable {
        override fun run() {
            val running = probe ?: return
            val result = running.census(((SystemClock.elapsedRealtime() - startedAt) / 1000).toInt())
            report(result)
            // Once children have been ended and the count holds still, the answer is in.
            val settled = result.alive < result.started && result.alive == lastAlive
            lastAlive = result.alive
            if (settled || result.seconds >= GuestFeasibility.MIN_SECONDS) stopProbe() else handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val padding = (PADDING_DP * resources.displayMetrics.density).toInt()
        status = TextView(this).apply { setTextIsSelectable(true) }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
            addView(TextView(context).apply { setText(R.string.intro) })
            addView(Button(context).apply { setText(R.string.start); setOnClickListener { startProbe() } })
            addView(Button(context).apply { setText(R.string.stop); setOnClickListener { stopProbe() } })
            addView(status)
        }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(column) })
        facts = HostFactsReader.read(this)
        report(null)
    }

    private fun startProbe() {
        if (probe != null) return
        facts = HostFactsReader.read(this)
        val next = ChildProcessProbe(GuestFeasibility.GUEST_PROCESSES)
        runCatching { next.start() }.onFailure {
            status.text = it.toString()
            Log.w(TAG, "Could not start the children", it)
            return
        }
        probe = next
        lastAlive = GuestFeasibility.GUEST_PROCESSES
        startedAt = SystemClock.elapsedRealtime()
        handler.post(tick)
    }

    private fun stopProbe() {
        handler.removeCallbacks(tick)
        probe?.stop()
        probe = null
    }

    private fun report(result: ProbeResult?) {
        val feasibility = GuestFeasibility.evaluate(facts, result)
        val text = listOf(feasibility.verdict.name, feasibility.reasons.joinToString("\n"), "$result", "$facts").joinToString("\n\n")
        status.text = text
        Log.i(TAG, text.replace("\n", " | "))
    }

    override fun onDestroy() {
        stopProbe()
        super.onDestroy()
    }
}
