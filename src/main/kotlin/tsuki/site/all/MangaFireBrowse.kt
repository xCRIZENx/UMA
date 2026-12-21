package tsuki.site.all

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup

/** Only ordinary, public Browse settings belong in a browser URL. */
internal object MangaFireBrowse {
    const val PAGE_SIZE = 30
    private val base = "https://mangafire.to/browse".toHttpUrl()
    private val titlePath = Regex("""/title/[A-Za-z0-9]+(?:-[^/?#]+)?/?""")
    private val groupNames = listOf("types", "demographics", "content_rating", "genres_in", "genres_ex", "statuses")

    fun url(request: HttpUrl): HttpUrl {
        val b = base.newBuilder().addQueryParameter("languages", "en")
        request.queryParameter("page")?.toIntOrNull()?.takeIf { it > 1 }?.let {
            b.addQueryParameter("page", it.toString())
        }
        for (field in listOf("keyword", "year_from", "year_to")) {
            request.queryParameter(field)?.let { b.addQueryParameter(field, it) }
        }
        for (field in groupNames) {
            val values = request.queryParameterValues("$field[]").filterNotNull()
            if (values.isNotEmpty()) b.addQueryParameter(field, values.joinToString(","))
        }
        for (key in request.queryParameterNames) {
            if (!key.startsWith("order[") || !key.endsWith("]")) continue
            val sort = key.substring(6, key.lastIndex) + ":" + request.queryParameter(key)
            if (sort != "chapter_updated_at:desc") b.addQueryParameter("sort", sort)
        }
        return b.build()
    }

    data class Row(val path: String, val title: String, val poster: String?)

    // null denotes an incomplete, unrelated or changed page, never "no results".
    fun rows(html: String, page: Int): List<Row>? {
        val section = Jsoup.parseBodyFragment(html, base.toString())
            .selectFirst("section.results, section[aria-label=Results]") ?: return null
        if (section.selectFirst("[aria-busy=true]") != null) return null
        val total = section.selectFirst(".results__count strong")?.text()
            ?.filter { it.isDigit() }?.toIntOrNull()
        if (total == 0 || (total != null && (page - 1L) * PAGE_SIZE >= total)) return emptyList()
        val current = section.selectFirst("[aria-current=page]")?.text()?.toIntOrNull()
        if (current != null && current != page) return null
        val rows = section.select("a[href]").mapNotNull { link ->
            val name = link.selectFirst(".manga-row__title, .card__title")?.text()?.trim()
            if (name.isNullOrBlank()) return@mapNotNull null
            val target = base.resolve(link.attr("href")) ?: return@mapNotNull null
            if (target.scheme != base.scheme || target.host != base.host || target.port != base.port ||
                !titlePath.matches(target.encodedPath)) return@mapNotNull null
            val img = link.selectFirst("img.manga-row__thumb, img.card__img")
            val poster = img?.attr("src")?.takeIf { it.isNotBlank() }?.let { base.resolve(it) }
                ?.takeIf { it.isHttps && (it.host == base.host || it.host.endsWith(".mfcdn.nl")) }
                ?.toString()
            Row(target.encodedPath.trimEnd('/'), name, poster)
        }.distinctBy { it.path }
        return rows.takeIf { it.isNotEmpty() }
    }
}
