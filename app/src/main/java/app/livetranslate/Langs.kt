package app.livetranslate

data class Lang(val code: String, val label: String, val english: String)

object Langs {
    val sources = listOf(
        Lang("ko", "เกาหลี", "Korean"),
        Lang("ja", "ญี่ปุ่น", "Japanese"),
        Lang("zh", "จีน", "Chinese"),
        Lang("en", "อังกฤษ", "English"),
    )

    val targets = listOf(
        Lang("th", "ไทย", "Thai"),
        Lang("en", "อังกฤษ", "English"),
        Lang("ja", "ญี่ปุ่น", "Japanese"),
        Lang("ko", "เกาหลี", "Korean"),
        Lang("zh", "จีน", "Chinese"),
        Lang("vi", "เวียดนาม", "Vietnamese"),
        Lang("id", "อินโดนีเซีย", "Indonesian"),
    )

    fun english(code: String): String =
        (sources + targets).firstOrNull { it.code == code }?.english ?: code

    private val hangul = Regex("[가-힣ᄀ-ᇿ㄰-㆏]")
    private val japanese = Regex("[぀-ヿ一-鿿]")
    private val han = Regex("[一-鿿]")
    private val latin = Regex("[A-Za-z]")

    private fun scriptOf(code: String): Regex = when (code) {
        "ko" -> hangul
        "ja" -> japanese
        "zh" -> han
        else -> latin
    }

    /** ข้อความนี้เป็นภาษาต้นทางจริงไหม (กันไม่ให้แปลตัวเลข ไอคอน หรือข้อความที่แปลแล้ว) */
    fun looksLike(code: String, text: String): Boolean {
        val letters = text.count { it.isLetter() }
        if (letters == 0) return false
        val hits = scriptOf(code).findAll(text).count()
        if (code == "en" && hits < 2) return false
        return hits >= 1 && hits.toDouble() / letters >= 0.25
    }
}
