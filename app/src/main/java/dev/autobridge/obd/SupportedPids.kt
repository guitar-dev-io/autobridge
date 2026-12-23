package dev.autobridge.obd

/**
 * Which standard (service 01) parameters a car says it answers.
 *
 * Each of the requests 0100, 0120, 0140... returns 32 bits, one for each of the 32 parameters after
 * it, and the last bit says whether the next request is worth sending. Several control units may
 * answer; a parameter counts as listed when any of them lists it. A block the car did not answer
 * stays unknown, which is not the same as "not supported".
 */
class SupportedPids private constructor(private val listed: Set<Int>, private val blocks: Set<Int>) {

    /**
     * False only when the car answered for the block [pid] is in and left it out. The lists of some
     * cars and adapters are nonsense; one without engine speed or road speed is not believed at all.
     */
    fun mayAnswer(pid: Int): Boolean {
        if (SPEED !in listed && RPM !in listed) return true
        val block = (pid - 1) / 32 * 32
        return block !in blocks || pid in listed
    }

    /** The same for a request such as `010C`; anything but a standard parameter may always be tried. */
    fun mayAnswer(request: String): Boolean {
        if (request.length != 4 || !request.startsWith("01")) return true
        return mayAnswer(request.substring(2).toIntOrNull(16) ?: return true)
    }

    /** A copy with the answer [raw] to the request for [block] (0x00, 0x20...) added. */
    fun with(block: Int, raw: String): SupportedPids {
        val bits = parse(block, raw) ?: return this
        return SupportedPids(listed + bits, blocks + block)
    }

    /** The block to ask for after [block], or null when the car lists nothing further. */
    fun next(block: Int): Int? = (block + 32).takeIf { it <= LAST_BLOCK && it in listed }

    companion object {
        private const val RPM = 0x0C
        private const val SPEED = 0x0D
        private const val LAST_BLOCK = 0xC0

        /** Nothing known: every parameter may be tried. */
        val UNKNOWN = SupportedPids(emptySet(), emptySet())

        fun request(block: Int): String = "01" + hex(block)

        private fun hex(value: Int) = value.toString(16).uppercase().padStart(2, '0')

        private fun parse(block: Int, raw: String): Set<Int>? {
            val head = "41" + hex(block)
            var found: MutableSet<Int>? = null
            for (line in raw.replace('>', '\n').split('\r', '\n')) {
                val text = line.replace(" ", "").uppercase()
                if (!text.startsWith(head) || text.length < head.length + 8) continue
                val bits = text.substring(head.length, head.length + 8).toLongOrNull(16) ?: continue
                val set = found ?: HashSet<Int>().also { found = it }
                for (i in 0 until 32) if (bits shr (31 - i) and 1L == 1L) set += block + 1 + i
            }
            return found
        }
    }
}
