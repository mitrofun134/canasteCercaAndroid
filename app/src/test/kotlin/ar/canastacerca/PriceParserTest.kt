package ar.canastacerca

import ar.canastacerca.PriceParser.Piece
import ar.canastacerca.PriceParser.Price
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Правила чтения цены с ценника (T15). Те же правила — в iOS (`PriceParser.swift`), те же случаи — в его тесте
 * (`tools/price-parser-test/main.swift`, CI «iOS — сборка»): правила и случаи меняем в обоих местах. Второе число в паре —
 * высота строки в кадре.
 */
class PriceParserTest {

    private fun read(vararg p: Pair<String, Int>) = PriceParser.read(p.map { Piece(it.first, it.second.toFloat()) })

    @Test fun carrefour() = assertEquals(
        Price(2149, true),
        read("$ 2.149" to 60, "Precio por kg $ 4.298" to 14, "Precio sin impuestos nacionales $ 1.776" to 10, "7790070318114" to 12),
    )

    @Test fun dollarApartCentsSmall() = assertEquals(Price(6899, true), read("$" to 30, "6.899" to 70, "99" to 25, "Precio sin imp. nac. $ 5.701" to 9))

    @Test fun promoAhoraAntes() = assertEquals(Price(5499, true), read("AHORA $ 5.499" to 50, "ANTES $ 6.999" to 20, "2do al 50%" to 30))

    @Test fun centsComma() = assertEquals(Price(1235, true), read("$1.234,50" to 55))

    @Test fun noDollarPerKgSmall() = assertEquals(Price(6900, false), read("6900" to 80, "$/kg 13.800" to 15))

    @Test fun onlyPerKg() = assertEquals(Price(12990, false), read("$ 12.990 x kg" to 60))

    @Test fun installments() = assertEquals(Price(89999, true), read("$ 89.999" to 70, "6 cuotas sin interés de $ 14.999" to 20))

    @Test fun dateAndBarcode() = assertEquals(Price(3250, true), read("Vigencia 10/12 al 15/12" to 12, "7791234567890" to 14, "$ 3.250" to 40))

    @Test fun sInsteadOfDollar() = assertEquals(Price(6900, true), read("S 6.900" to 60))

    @Test fun spaceThousands() = assertEquals(Price(12345, true), read("$ 12 345" to 50))

    @Test fun nothing() = assertEquals(null, read("Leche entera" to 30, "1 L" to 20))

    @Test fun twoSameSize() = assertEquals(Price(1999, false), read("$ 1.999" to 50, "$ 2.499" to 48))

    @Test fun twoForOneBig() = assertEquals(Price(3100, true), read("2x1" to 80, "$ 3.100" to 60))

    @Test fun perUnitWithPromo() = assertEquals(Price(4500, true), read("$ 4.500" to 40, "Llevando 2: $ 3.600 c/u" to 30))

    @Test fun mlInName() = assertEquals(Price(2300, true), read("Gaseosa 1500 ml" to 30, "$ 2.300" to 50))

    @Test fun nameAndPriceOneLine() = assertEquals(Price(1999, true), read("Pan integral $ 1.999" to 50))

    @Test fun per100g() = assertEquals(Price(3499, true), read("$ 3.499" to 50, "x 100 g $ 699" to 14))

    @Test fun secondUnit() = assertEquals(Price(2800, true), read("$ 2.800" to 50, "2° al 70%" to 40))

    @Test fun superscriptCents() = assertEquals(Price(1299, true), read("$ 1.299" to 70, "00" to 20))

    @Test fun numbers() {
        assertEquals(6900.0, PriceParser.number("6.900")!!, 0.0)
        assertEquals(6900.5, PriceParser.number("6.900,50")!!, 0.0)
        assertEquals(6900.5, PriceParser.number("6,900.50")!!, 0.0)
        assertEquals(69.9, PriceParser.number("69.90")!!, 0.0001)
        assertEquals(12345.0, PriceParser.number("12 345")!!, 0.0)
    }
}
