package ar.canastacerca

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * T23: откуда поставили приложение. Google Play отдаёт строку referrer из ссылки, по которой человек пришёл в Play
 * (Play Install Referrer: без разрешений и без данных о человеке — только метка канала). Ссылка /app?src=… на сайте
 * уже кладёт туда utm_* (`lib/appstores.js` → `playUrl`); поставившие из поиска Play приходят с
 * `utm_source=google-play&utm_medium=organic`. При первом запуске один раз дописываем метки к адресу первой страницы —
 * utm_source, utm_medium=play и utm_campaign / utm_content / utm_term, если были, — а сайт (W539) запоминает первое
 * касание и убирает метки из адресной строки. Значения чистим так же, как сервер (`srcOf`, `utmVal`).
 */
object InstallSource {
    /** Отметка в настройках приложения: метки уже были (или Play не ответил) — больше не спрашиваем. */
    const val KEY_DONE = "install_source_done"

    /** Сколько ждать ответа Play при первом запуске (под заставкой), потом — сайт без меток. */
    const val WAIT_MS = 1500L

    private val EXTRA = listOf("utm_campaign", "utm_content", "utm_term")

    /** Метки для первой страницы из строки referrer Play; пустой список — источника нет. */
    fun params(referrer: String?): List<Pair<String, String>> {
        val q = parse(referrer ?: return emptyList())
        val source = (q["utm_source"] ?: q["src"]).orEmpty().lowercase().replace(Regex("[^a-z0-9_-]"), "").take(40)
        if (source.isEmpty()) return emptyList()
        val out = mutableListOf("utm_source" to source, "utm_medium" to "play")
        for (k in EXTRA) {
            val v = q[k].orEmpty().replace(Regex("[^\\w.-]"), "").take(60)
            if (v.isNotEmpty()) out += k to v
        }
        return out
    }

    /**
     * Адрес первой страницы с метками. Если в нём уже есть своя метка (ссылка из WhatsApp с ?src= или utm_*) — без
     * изменений: первое касание — та ссылка.
     */
    fun withParams(url: String, params: List<Pair<String, String>>): String {
        if (params.isEmpty()) return url
        val hash = url.indexOf('#')
        val base = if (hash >= 0) url.substring(0, hash) else url
        val tail = if (hash >= 0) url.substring(hash) else ""
        val query = base.substringAfter('?', "")
        if (parse(query).keys.any { it == "src" || it.startsWith("utm_") }) return url
        val add = params.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        val sep = if (!base.contains('?')) "?" else if (base.endsWith('?') || base.endsWith('&')) "" else "&"
        return base + sep + add + tail
    }

    private fun parse(query: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val k = decode(part.substringBefore('='))
            if (k.isNotEmpty() && k !in out) out[k] = decode(part.substringAfter('=', ""))
        }
        return out
    }

    private fun decode(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
