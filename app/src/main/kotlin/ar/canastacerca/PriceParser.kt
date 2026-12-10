package ar.canastacerca

/**
 * Цена с ценника полки по тексту, который распознала камера (T15, `docs/specs/opiniones-y-privacidad.md` §1.2b п. 3).
 * Та же логика — в iOS (`PriceParser.swift`): правила менять в обоих и в тестах (`PriceParserTest`).
 *
 * Правила: цена товара — **самая крупная** (по высоте строки) сумма **со знаком «$»**. Не цена товара — суммы в строках
 * «за кг / литр / 100 г», «c/u», «2do al …», «antes», «sin impuestos nacionales», рассрочка, проценты: их берём, только если
 * другого нет, и тогда не уверены. Две разные суммы почти одного размера — тоже не уверены. «$» отдельной строкой и число
 * своей (на ценниках так бывает) — считаем со знаком. Штрихкоды и даты — не суммы. Копейки округляем до песо.
 */
object PriceParser {

    /** Строка текста с камеры и её высота (любые единицы, одинаковые для всех строк кадра). */
    data class Piece(val text: String, val height: Float)

    /** Цена в песо; sure = false — спросить «¿$ …?» внимательнее (на экране всегда спрашиваем). */
    data class Price(val value: Long, val sure: Boolean)

    private data class Candidate(val value: Long, val height: Float, val dollar: Boolean, val notItem: Boolean)

    private val EXCLUDE = Regex(
        "\\d\\s*(kg|kgs|gr|grs|g|lt|lts|l|ml|cc)\\b|\\b(kg|kilo|kilos|litro|litros)\\b|/\\s*(kg|k|l|lt|100|un)\\b" +
            "|\\bx\\s*(kg|k|l|lt|100|un|unidad)\\b|\\bc\\s*/\\s*u\\b|\\bunid|%|\\b2\\s*(do|da|°)|segunda|\\b\\d\\s*x\\s*\\d\\b" +
            "|cuota|ahorr|antes|sin\\s*imp|impuesto|\\biva\\b|precio\\s*(por|x)|final\\s*por",
    )
    private val AMOUNT = Regex(
        "(\\$)?\\s*(\\d{1,3}(?:[.\\s]\\d{3})+(?:,\\d{1,2})?|\\d{1,3}(?:,\\d{3})+(?:\\.\\d{1,2})?|\\d+(?:[.,]\\d{1,2})?)(?![\\d/])",
    )
    private val S_AS_DOLLAR = Regex("(^|\\s)[Ss§](\\s*\\d)")
    private val BARCODE = Regex("\\d{8,}")
    private val DATE = Regex("\\d{1,2}/\\d{1,2}")
    private val LETTER = Regex("[a-záéíóúñü]")

    fun read(pieces: List<Piece>): Price? {
        val all = candidates(pieces)
        if (all.isEmpty()) return null
        val pools = listOf(
            all.filter { it.dollar && !it.notItem } to true,
            all.filter { !it.notItem } to false,
            all to false,
        )
        for ((pool, sureIfClear) in pools) {
            if (pool.isEmpty()) continue
            val sorted = pool.sortedByDescending { it.height }
            val best = sorted[0]
            var sure = sureIfClear
            // Две разные суммы почти одного размера — не уверены
            if (sorted.size > 1 && sorted[1].value != best.value && sorted[1].height >= best.height * 0.85f) sure = false
            return Price(best.value, sure)
        }
        return null
    }

    private fun candidates(pieces: List<Piece>): List<Candidate> {
        val out = mutableListOf<Candidate>()
        val loneDollar = pieces.any { it.text.trim() == "$" || it.text.trim() == "S" }
        for (p in pieces) {
            val t = S_AS_DOLLAR.replace(p.text, "$1\\$$2")
            val low = t.lowercase()
            if (BARCODE.containsMatchIn(t.replace(" ", ""))) continue
            if (DATE.containsMatchIn(t)) continue
            val notItem = EXCLUDE.containsMatchIn(low)
            val letters = LETTER.findAll(low).count()
            for (m in AMOUNT.findAll(t)) {
                val v = number(m.groupValues[2]) ?: continue
                if (v < 10.0 || v > 10_000_000.0) continue
                val has = m.groupValues[1].isNotEmpty()
                val bare = !has && letters == 0 && loneDollar
                out += Candidate(Math.round(v), p.height, has || bare, notItem)
            }
        }
        return out
    }

    /** «6.900» и «6.900,50» (Аргентина), «6,900.50», «6900,5», «69.90», «12 345». */
    internal fun number(raw: String): Double? {
        val s = raw.replace(" ", "")
        return when {
            Regex("\\d{1,3}(\\.\\d{3})+(,\\d{1,2})?").matches(s) -> s.replace(".", "").replace(",", ".").toDoubleOrNull()
            Regex("\\d{1,3}(,\\d{3})+(\\.\\d{1,2})?").matches(s) -> s.replace(",", "").toDoubleOrNull()
            Regex("\\d+,\\d{1,2}").matches(s) -> s.replace(",", ".").toDoubleOrNull()
            Regex("\\d+\\.\\d{1,2}").matches(s) -> s.toDoubleOrNull()
            Regex("\\d+").matches(s) -> s.toDoubleOrNull()
            else -> null
        }
    }
}
