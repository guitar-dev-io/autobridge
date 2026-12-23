package dev.autobridge.obd

/**
 * The car's make from its VIN (service 09, parameter 02), used to say whose a maker-specific trouble
 * code is. Only the make is kept: the VIN itself is personal, so it is neither stored nor logged.
 *
 * The first three characters name the manufacturer. The table is based on OBD2 Reader's (MIT, see
 * the README credits); a prefix it does not have gives null rather than a guess.
 */
object VinMake {
    const val REQUEST = "0902"

    private val PREFIXES: Map<String, String> = buildMap {
        fun add(make: String, codes: String) = codes.split(' ').forEach { put(it, make) }
        add("Ford", "1FA 1FB 1FC 1FD 1FM 1FT 1ZV 2FA 2FM 2FT 3FA 3FM 3FT 6FP WF0 SFA MAJ MNB MNC NM0 8AF 9BF LVS")
        add("Lincoln", "1LN 2LM 3LN 5LM")
        add("Mercury", "1ME 2ME 4M2")
        add("Mazda", "JM0 JM1 JM3 JMZ 4F2 4F4 MM0 MM6 MM7 MM8")
        add("Honda", "1HG 2HG 2HJ 2HK 3HG 5FN 5J6 JHM JHL SHH SHS MRH 93H 19X")
        add("Acura", "JH4 19U 2HN 5J8")
        add("Toyota", "JT2 JT3 JT4 JTD JTE JTK JTL JTM JTN 4T1 4T3 4T4 5TD 5TE 5TF 2T1 2T3 MR0 MR1 MR2 6T1 SB1 VNK AHT NMT")
        add("Lexus", "JTH JTJ 2T2")
        add("BMW", "WBA WBS WBX WBY 4US 5UX 5YM")
        add("Mercedes-Benz", "WDB WDC WDD WDF WD3 WD4 4JG 55S W1K W1N W1V")
        add("Chevrolet", "1G1 1GC 1GN 1GB 2G1 3G1 3GN 3GC KL1 6G3")
        add("GMC", "1GT 1GK 1GD 2GT 3GT 3GK")
        add("Cadillac", "1G6 1GY")
        add("Buick", "1G4 2G4 5GA KL4")
        add("Pontiac", "1G2 2G2 5Y2 6G2")
        add("Holden", "6H8 6G1")
        add("Chrysler", "1C3 2C3")
        add("Dodge", "1B3 2B3 1B4 1B7 1D7 3D7 1D4 2D4 3D4")
        add("Jeep", "1J4 1J8 ZAC")
        add("Ram", "1C6 3C6 3C7")
        add("Fiat", "ZFA")
        add("Alfa Romeo", "ZAR")
        add("Peugeot", "VF3")
        add("Citroën", "VF7")
        add("DS", "VR1")
        add("Opel", "W0L W0V")
        add("Saab", "YS3")
        add("Volkswagen", "WVW WVG WV1 WV2 1VW 3VW 3VV 1V2 9BW AAV")
        add("Audi", "WAU WA1 WUA TRU")
        add("Skoda", "TMB")
        add("SEAT", "VSS")
        add("Porsche", "WP0 WP1")
        add("Nissan", "JN1 JN8 1N4 1N6 3N1 5N1 SJN VSK")
        add("Infiniti", "JNK JNR 5N3")
        add("Subaru", "JF1 JF2 4S3 4S4")
        add("Mitsubishi", "JA3 JA4 JMB JMY 4A3 4A4 6MM MMB")
        add("Suzuki", "JS2 JS3 JSA TSM MA3")
        add("Isuzu", "JAA JAC 4S2 MPA")
        add("Daihatsu", "JDA")
        add("Tesla", "5YJ 7SA LRW XP7")
        add("Mini", "WMW")
        add("Volvo", "YV1 YV4 7JR LVY")
        add("Polestar", "LPS")
        add("Jaguar", "SAJ")
        add("Land Rover", "SAL")
        add("Renault", "VF1")
        add("Dacia", "UU1")
        add("MG", "LSJ MML")
        add("Hyundai", "KMH KMF 5NP 5NM MAL TMA NLH")
        add("Kia", "KNA KNC KND KNE 5XX 5XY U5Y")
        add("Genesis", "KMT")
        add("SsangYong", "KPT")
        add("BYD", "LGX LC0")
        add("GWM", "LGW")
        add("Tata", "MAT")
        add("Mahindra", "MA1")
        add("Proton", "PL1")
        add("Chery", "LVV")
        add("Geely", "L6T LB3 Y4K")
    }

    /** The make named by the answer [raw] to [REQUEST], or null when it is missing, broken or unknown. */
    fun fromReply(raw: String): String? = vin(raw)?.let { PREFIXES[it.take(3)] }

    /** What may be written in a log in place of the answer: the manufacturer's prefix and no more. */
    fun redacted(raw: String): String =
        vin(raw)?.let { "(VIN hidden, starts with ${it.take(3)})" } ?: "(no readable VIN)"

    /**
     * The 17 characters. On CAN one message holds them all, after `49 02` and a count; on the older
     * buses they come four at a time in numbered messages, the first padded with zeros.
     */
    private fun vin(raw: String): String? {
        val parts = DtcParser.messages(raw).filter { it.startsWith("4902") && it.length > 6 }.map { it.substring(6) }
        val whole = parts.firstNotNullOfOrNull(::characters)
        return whole ?: characters(parts.joinToString(""))
    }

    private fun characters(hex: String): String? {
        val text = hex.chunked(2).mapNotNull { it.toIntOrNull(16) }.filter { it != 0 }.map { it.toChar() }.joinToString("")
        return text.takeIf { VIN.matches(it) }
    }

    private val VIN = Regex("[A-HJ-NPR-Z0-9]{17}")
}
