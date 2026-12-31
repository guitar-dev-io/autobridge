package dev.autobridge.navigation.search

import java.text.Normalizer

/**
 * Names and queries in one comparable form. People leave out Thai tone marks, accents, spaces and
 * the long form of common words, so all of that is folded away on both sides before comparing.
 */
object PlaceText {
    private val SHORT = listOf(
        Regex("""(?<!\S)รพ\s*\.\s*|(?<!\S)รพ\s+""") to "โรงพยาบาล",
        Regex("""(?<!\S)ร\s*\.?\s*ร\s*\.\s*""") to "โรงเรียน",
        Regex("""(?<!\S)ถ\s*\.\s*""") to "ถนน",
        Regex("""(?<!\S)ซ\s*\.\s*""") to "ซอย",
        Regex("""(?<!\S)สน\s*\.\s*""") to "สถานีตำรวจนครบาล",
        Regex("""(?<!\S)มหาลัย""") to "มหาวิทยาลัย"
    )

    /** Zero-width characters, which copied Thai text is full of, and the marks people leave out. */
    private val DROPPED = Regex("[\u200B-\u200D\uFEFF\u0E47-\u0E4C]")
    private val LATIN = Regex("[\u00C0-\u024F\u1EA0-\u1EF9]")
    private val NOT_WORD = Regex("""[^\p{L}\p{M}\p{Nd}]+""")

    /** "รพ.ศิริราช" as "โรงพยาบาลศิริราช"; the search servers do not know the short form. */
    fun expand(text: String): String = SHORT.fold(text.trim()) { now, (short, long) -> short.replace(now, long) }

    /** What people write into the area's name; Thai has no space to tell the two apart by. */
    private val BRANDS = listOf(
        "เทสโก้โลตัส", "โลตัส", "บิ๊กซี", "แม็คโคร", "เซ็นทรัล", "โรบินสัน", "เดอะมอลล์", "เมเจอร์", "โฮมโปร", "ไทวัสดุ",
        "เซเว่น", "ปตท", "เชลล์", "คาลเท็กซ์", "คาเฟ่อเมซอน", "สตาร์บัคส์", "เคเอฟซี", "แมคโดนัลด์",
        "โรงพยาบาล", "โรงเรียน", "มหาวิทยาลัย", "สถานีตำรวจ", "ตลาด"
    )

    /** "โลตัสบางกรวย" as "โลตัส บางกรวย"; anything else as it is. */
    fun brandApart(text: String): String {
        val brand = BRANDS.firstOrNull { text.startsWith(it) } ?: return text
        val rest = text.substring(brand.length)
        // A mark on the brand's last letter makes it another word; one or two letters are no area.
        return if (rest.length < 3 || !rest.first().isLetter()) text else "$brand $rest"
    }

    /** Folded, with one space between words. */
    fun fold(text: String): String = expand(text)
        .replace(LATIN) { Normalizer.normalize(it.value, Normalizer.Form.NFD).replace(Regex("""\p{Mn}+"""), "") }
        .lowercase()
        // Two ways to type the same Thai vowel.
        .replace("\u0E4D\u0E32", "\u0E33").replace("\u0E40\u0E40", "\u0E41")
        .map { if (it in '๐'..'๙') '0' + (it - '๐') else it }.joinToString("")
        .replace(DROPPED, "")
        .replace(NOT_WORD, " ").trim()

    /** Folded without spaces: "Central World" and "CentralWorld" are the same. */
    fun squeeze(text: String): String = fold(text).replace(" ", "")

    fun words(text: String): List<String> = fold(text).split(' ').filter { it.isNotEmpty() }
}

/** Words that ask for a kind of place and not for one by name, with its OpenStreetMap value. */
object PlaceKinds {
    private val WORDS: Map<String, String> = mapOf(
        "fuel" to "ปั๊ม|ปั๊มน้ำมัน|ปั้มน้ำมัน|สถานีบริการน้ำมัน|เติมน้ำมัน|gas|gas station|petrol|petrol station|fuel",
        "charging_station" to "ชาร์จรถ|ชาร์จรถไฟฟ้า|ที่ชาร์จรถ|สถานีชาร์จ|สถานีชาร์จรถไฟฟ้า|ev charger|ev charging|charging station",
        "parking" to "ที่จอดรถ|ลานจอดรถ|จอดรถ|parking|car park",
        "restaurant" to "ร้านอาหาร|อาหาร|ของกิน|restaurant|restaurants|food",
        "cafe" to "กาแฟ|ร้านกาแฟ|คาเฟ่|cafe|coffee|coffee shop",
        "hospital" to "โรงพยาบาล|รพ.|hospital",
        "pharmacy" to "ร้านขายยา|ร้านยา|pharmacy|drugstore",
        "atm" to "atm|เอทีเอ็ม|ตู้เอทีเอ็ม|ตู้ atm|กดเงิน",
        "bank" to "ธนาคาร|bank",
        "hotel" to "โรงแรม|ที่พัก|hotel|hotels",
        "convenience" to "ร้านสะดวกซื้อ|convenience store",
        "supermarket" to "ซูเปอร์มาร์เก็ต|ซุปเปอร์มาร์เก็ต|supermarket",
        "toilets" to "ห้องน้ำ|สุขา|toilet|toilets|restroom",
        "police" to "สถานีตำรวจ|ตำรวจ|police|police station"
    ).flatMap { (kind, words) -> words.split('|').map { PlaceText.squeeze(it) to kind } }.toMap()

    private val NEAR = listOf("ใกล้ฉัน", "ใกล้ๆ", "ใกล้เคียง", "ใกล้ที่สุด", "แถวนี้", "near me", "nearby").map(PlaceText::squeeze)

    /** "ปั๊มน้ำมันใกล้ฉัน" is "fuel"; null for anything that may be a name. */
    fun of(query: String): String? {
        val text = PlaceText.squeeze(query)
        val bare = NEAR.firstOrNull { text.endsWith(it) }?.let { text.removeSuffix(it) } ?: text
        return WORDS[bare]
    }
}
