package dev.autobridge.obd

import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A made-up car behind a made-up adapter, so the gauges and the trouble-code page can be tried with
 * no hardware. It speaks the adapter's own text protocol, so everything above it runs as it does
 * with a real car. The idea comes from OBD2 Reader (MIT).
 *
 * [clock] is in milliseconds. The car warms up over two minutes while it speeds up and slows down
 * once a minute, and has two stored codes (one of them red) and a pending one until
 * they are cleared.
 */
class DemoTransport(private val clock: () -> Long) : ObdTransport {
    override var onChunk: ((String) -> Unit)? = null
    override var onClosed: ((String?) -> Unit)? = null

    private val startedAt = clock()
    private var cleared = false

    override suspend fun connect() = delay(400)

    override suspend fun write(text: String) {
        delay(20)
        onChunk?.invoke(answer(text.trim().uppercase()) + "\r\r>")
    }

    override fun close() = Unit

    internal fun answer(command: String): String = when {
        command == "ATZ" -> "ELM327 v1.5"
        command == "ATDPN" -> "A6"
        command.startsWith("AT") -> "OK"
        command == "03" -> if (cleared) "4300" else "430203010420"
        command == "07" -> if (cleared) "4700" else "47010171"
        command == "0A" -> "4A010420"
        command == "04" -> { cleared = true; "44" }
        // Gearbox oil as the Ranger profiles ask for it.
        command == "221674" -> "621674" + word((gearboxOil() + 18) * 72 / 5)
        command == "221E1C" -> "621E1C" + word(gearboxOil() * 16)
        command.length == 4 && command.startsWith("01") -> {
            val pid = command.substring(2).toIntOrNull(16)
            pid?.let(::data)?.let { "41" + command.substring(2) + it } ?: "NO DATA"
        }
        else -> "NO DATA"
    }

    // --- The drive -----------------------------------------------------------------------------

    private fun seconds(): Double = (clock() - startedAt) / 1000.0
    private fun warm(): Double = (seconds() / 120).coerceIn(0.0, 1.0)

    /** 0..1 and back once a minute. */
    private fun drive(): Double = (1 - sin(2 * PI * seconds() / 60 + PI / 2)) / 2

    /** How hard it is pulling: positive on the way up, 0 on the way down. */
    private fun pull(): Double = max(0.0, sin(2 * PI * seconds() / 60))

    private fun speed() = 100 * drive()
    private fun rpm() = 800 + 1_700 * drive() + 700 * pull()
    private fun gearboxOil() = 45 + 40 * warm()

    private fun data(pid: Int): String? = when (pid) {
        0x00, 0x20, 0x40, 0x60 -> listed(pid)
        0x01 -> if (cleared) "00076500" else "82076500"
        0x04 -> byte((18 + 60 * pull()) * 2.55)
        0x05 -> byte(50 + 40 * warm() + 40)
        0x06 -> byte(128 + 4 * sin(seconds()))
        0x07 -> byte(131.0)
        0x0B -> byte(100 + 90 * pull())
        0x0C -> word(rpm() * 4)
        0x0D -> byte(speed())
        0x0E -> byte((12 + 10 * drive() + 64) * 2)
        0x0F -> byte(38 + 8 * pull() + 40)
        0x10 -> word((6 + 80 * pull()) * 100)
        0x11 -> byte((12 + 55 * pull()) * 2.55)
        0x1F -> word(seconds())
        0x2F -> byte(62 * 2.55)
        0x33 -> byte(100.0)
        0x3C -> word((300 + 250 * warm() + 100 * pull() + 40) * 10)
        0x42 -> word(14_200 + 100 * sin(seconds() / 3))
        0x44 -> word(32_768.0)
        0x46 -> byte(33.0 + 40)
        0x5C -> byte(45 + 50 * warm() + 40)
        0x5E -> word((0.9 + 14 * pull()) * 20)
        0x62 -> byte(125 + 8 + 60 * pull())
        else -> null
    }

    /** The 32 bits for [block]: every parameter [data] answers, and whether another block follows. */
    private fun listed(block: Int): String {
        var bits = 0L
        for (i in 1..32) {
            val pid = block + i
            val has = if (i == 32) pid <= 0x60 else data(pid) != null
            if (has) bits = bits or (1L shl (32 - i))
        }
        return bits.toString(16).uppercase().padStart(8, '0')
    }

    private fun byte(value: Double) = hex(value.roundToInt().coerceIn(0, 0xFF), 2)
    private fun word(value: Double) = hex(value.roundToInt().coerceIn(0, 0xFFFF), 4)
    private fun hex(value: Int, digits: Int) = value.toString(16).uppercase().padStart(digits, '0')
}
