package tsuki.site.all

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MangaFireBrowseTest {
    private val root = "https://mangafire.to/api/v2/titles".toHttpUrl()

    @Test fun englishUpdatedOpensPublicCatalogue() {
        val request = root.newBuilder().addQueryParameter("page", "1")
            .addQueryParameter("limit", "30").addQueryParameter("languages[]", "en")
            .addQueryParameter("order[chapter_updated_at]", "desc")
            .addQueryParameter("unused", "do-not-copy").build()
        assertEquals("https://mangafire.to/browse?languages=en", MangaFireBrowse.url(request).toString())
    }

    @Test fun searchAndPaginationPreserveParameters() {
        val request = root.newBuilder().addQueryParameter("keyword", "Light & dark + 2")
            .addQueryParameter("genres_in[]", "5").addQueryParameter("genres_in[]", "78")
            .addQueryParameter("order[relevance]", "desc").addQueryParameter("page", "2").build()
        val page = MangaFireBrowse.url(request)
        assertEquals("Light & dark + 2", page.queryParameter("keyword"))
        assertEquals("5,78", page.queryParameter("genres_in"))
        assertEquals("relevance:desc", page.queryParameter("sort"))
        assertEquals("2", page.queryParameter("page"))
    }

    @Test fun listAndGridUseOnlyTitleRows() {
        val html = """
            <section class="results" aria-label="Results">
            <span class="results__count"><strong>69,690</strong> titles</span>
            <div class="manga-list" aria-busy="false">
              <a class="manga-row" href="/title/vqkk4-penholder">
                <img class="manga-row__thumb" src="https://s.mfcdn.nl/images/poster/example.webp">
                <span class="manga-row__title">Penholder</span><span>Ch.90</span></a>
              <a href="/title/vqkk4-penholder"><span class="card__title">Duplicate</span></a>
              <a class="card" href="/title/b22-story"><div class="card__title">A &amp; B</div></a>
              <a href="https://example.org/title/xx"><div class="card__title">Unrelated</div></a>
              <a href="/title/b22-story/chapter/42"><span class="card__title">Chapter</span></a>
            </div></section>
        """.trimIndent()
        val result = requireNotNull(MangaFireBrowse.rows(html, 1))
        assertEquals(listOf("Penholder", "A & B"), result.map { it.title })
        assertEquals("/title/vqkk4-penholder", result.first().path)
        assertEquals("https://s.mfcdn.nl/images/poster/example.webp", result.first().poster)
        assertNull(result.last().poster)
    }

    @Test fun incompletePagesAreNotEmptyResults() {
        assertNull(MangaFireBrowse.rows("<main>Loading</main>", 1))
        assertNull(MangaFireBrowse.rows("<section class='results'><div aria-busy='true'></div></section>", 1))
        val empty = "<section class='results'><span class='results__count'><strong>0</strong></span></section>"
        assertTrue(MangaFireBrowse.rows(empty, 1)?.isEmpty() == true)
        assertTrue(MangaFireBrowse.rows(empty.replace(">0<", ">30<"), 2)?.isEmpty() == true)
    }
}
