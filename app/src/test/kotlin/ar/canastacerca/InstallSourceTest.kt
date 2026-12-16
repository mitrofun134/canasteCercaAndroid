package ar.canastacerca

import org.junit.Assert.assertEquals
import org.junit.Test

/** T23: метки источника установки из Play Install Referrer — для первой страницы сайта (W539). */
class InstallSourceTest {
    private fun first(referrer: String?, url: String = "https://canastacerca.com/") =
        InstallSource.withParams(url, InstallSource.params(referrer))

    @Test
    fun fromOurAppPage() {
        // /app?src=instagram&utm_campaign=navidad → playUrl → referrer
        assertEquals(
            "https://canastacerca.com/?utm_source=instagram&utm_medium=play&utm_campaign=navidad",
            first("utm_source=instagram&utm_medium=web&utm_campaign=navidad"),
        )
    }

    @Test
    fun organicPlaySearch() {
        assertEquals("https://canastacerca.com/?utm_source=google-play&utm_medium=play", first("utm_source=google-play&utm_medium=organic"))
    }

    @Test
    fun encodedReferrerAndDirtyValues() {
        // Play может отдать строку как есть из ссылки (закодированную); чужие знаки — вон, как srcOf/utmVal на сервере
        assertEquals(
            "https://canastacerca.com/?utm_source=facebook&utm_medium=play&utm_campaign=promo_dic.1script",
            first("utm_source%3DFaceBook%26utm_campaign%3Dpromo_dic.1%3Cscript%3E".let { java.net.URLDecoder.decode(it, "UTF-8") }),
        )
        assertEquals("https://canastacerca.com/?utm_source=qr&utm_medium=play", first("src=QR!"))
    }

    @Test
    fun noSourceNoParams() {
        assertEquals("https://canastacerca.com/", first(null))
        assertEquals("https://canastacerca.com/", first(""))
        assertEquals("https://canastacerca.com/", first("utm_medium=organic"))
        assertEquals("https://canastacerca.com/", first("garbage"))
    }

    @Test
    fun keepsKeyAndHashAndOwnLinkLabel() {
        assertEquals(
            "https://canastacerca.com/?k=abc&utm_source=tiktok&utm_medium=play#x",
            first("utm_source=tiktok", "https://canastacerca.com/?k=abc#x"),
        )
        // Ссылка из WhatsApp со своей меткой — первое касание она, метки Play не добавляем
        val link = "https://canastacerca.com/canasta?b=1&src=futbol"
        assertEquals(link, first("utm_source=tiktok", link))
        val utm = "https://canastacerca.com/?utm_source=wa"
        assertEquals(utm, first("utm_source=tiktok", utm))
    }
}
