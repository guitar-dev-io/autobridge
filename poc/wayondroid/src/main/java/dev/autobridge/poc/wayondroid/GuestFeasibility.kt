package dev.autobridge.poc.wayondroid

/** What an ordinary app can read about the phone. Null means the phone would not say. */
data class HostFacts(
    val sdk: Int,
    val abis: List<String>,
    val pageSize: Long,
    val totalRamMb: Long,
    val developerOptionsOn: Boolean?,
    val adbOn: Boolean?,
    /** Whether Android's child process limit is switched off; it takes ADB or Developer options to do that. */
    val childLimitDisabled: Boolean?,
)

/** One run of [ChildProcessProbe]. */
data class ProbeResult(val started: Int, val alive: Int, val killedBySignal9: Int, val seconds: Int)

enum class Verdict { BLOCKED, NOT_PROVEN, INVALID_TEST, PROCESS_LIMIT_CLEARED }

data class Feasibility(val verdict: Verdict, val reasons: List<String>)

/**
 * Could a Wayondroid-style rootless guest run on this phone without ADB or Developer options?
 *
 * There is deliberately no "supported" verdict. The best a phone can get here is
 * [Verdict.PROCESS_LIMIT_CLEARED]: the known blocker is absent, and booting a real guest is the
 * next thing to try.
 */
object GuestFeasibility {
    /** Wayondroid's docs/rootless.md: "A booted guest runs 60+". */
    const val GUEST_PROCESSES = 64

    /** AOSP's DEFAULT_MAX_PHANTOM_PROCESSES, shared by every app on the phone. */
    const val AOSP_CHILD_LIMIT = 32

    /**
     * A run shorter than this can end before Android's next sweep, so surviving it says nothing.
     * On an idle Android 14 emulator the sweep came after 173 s, and its power check runs every
     * 300 s; this covers two of those.
     */
    const val MIN_SECONDS = 660

    private const val FOUR_KB = 4096L
    private const val ANDROID_12 = 31

    /** Upper end of the 1.5-2 GB the guest needs, on top of the phone, Android Auto and AutoBridge. */
    private const val COMFORTABLE_RAM_MB = 7_000L

    fun evaluate(facts: HostFacts, probe: ProbeResult?): Feasibility {
        val blockers = buildList {
            // Children dying is conclusive whatever the settings: they can only have helped.
            if (probe != null && probe.alive < probe.started) {
                add("Android ended ${probe.started - probe.alive} of ${probe.started} child processes in ${probe.seconds} s")
            }
            if ("arm64-v8a" !in facts.abis) add("Not an arm64-v8a phone; the guest image is arm64 only")
            if (facts.pageSize != FOUR_KB) add("${facts.pageSize / 1024} KB memory pages; the guest's 4 KB binaries will not load")
        }
        val invalid = buildList {
            if (facts.developerOptionsOn != false) add("Developer options must be OFF, and readable as off, for this result to count")
            if (facts.adbOn != false) add("USB debugging must be OFF, and readable as off, for this result to count")
            if (facts.childLimitDisabled == true) add("The child process limit was switched off beforehand")
        }
        val notes = buildList {
            if (facts.totalRamMb < COMFORTABLE_RAM_MB) add("Only ${facts.totalRamMb} MB RAM; the guest alone needs about 1500-2000 MB")
            if (facts.childLimitDisabled == null) add("The phone does not let apps read whether the child process limit is on")
        }

        return when {
            blockers.isNotEmpty() -> Feasibility(Verdict.BLOCKED, blockers + notes)
            invalid.isNotEmpty() -> Feasibility(Verdict.INVALID_TEST, invalid + notes)
            probe == null -> Feasibility(
                Verdict.NOT_PROVEN,
                listOf(
                    if (facts.sdk >= ANDROID_12) "Android 12+ allows about $AOSP_CHILD_LIMIT child processes for all apps together; run the probe"
                    else "Android ${facts.sdk} predates the child process limit; run the probe",
                ) + notes,
            )
            probe.started < GUEST_PROCESSES || probe.seconds < MIN_SECONDS -> Feasibility(
                Verdict.NOT_PROVEN,
                listOf("Too small a run: needs $GUEST_PROCESSES processes for $MIN_SECONDS s, had ${probe.started} for ${probe.seconds} s") + notes,
            )
            else -> Feasibility(
                Verdict.PROCESS_LIMIT_CLEARED,
                listOf("All ${probe.started} child processes lived ${probe.seconds} s. Next: boot a real guest") + notes,
            )
        }
    }
}
