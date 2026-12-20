package tsuki.site.en

import tsuki.MangaLoaderContext
import tsuki.MangaParserAuthProvider
import tsuki.MangaSourceParser
import tsuki.config.ConfigKey
import tsuki.core.AbstractMangaParser
import tsuki.network.OkHttpWebClient

import tsuki.model.ContentRating
import tsuki.model.ContentType
import tsuki.model.Manga
import tsuki.model.MangaChapter
import tsuki.model.MangaListFilter
import tsuki.model.MangaListFilterCapabilities
import tsuki.model.MangaListFilterOptions
import tsuki.model.MangaPage
import tsuki.model.MangaParserSource
import tsuki.model.MangaState
import tsuki.model.MangaTag
import tsuki.model.RATING_UNKNOWN
import tsuki.model.SortOrder

import tsuki.util.LinkResolver
import tsuki.util.attrAsAbsoluteUrl
import tsuki.util.attrAsAbsoluteUrlOrNull
import tsuki.util.generateUid
import tsuki.util.getCookies
import tsuki.util.mapChapters
import tsuki.util.mapToSet
import tsuki.util.parseHtml
import tsuki.util.parseSafe
import tsuki.util.selectFirstOrThrow
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.text.SimpleDateFormat
import java.util.EnumSet
import java.util.Locale

@MangaSourceParser("WEEBCENTRAL", "Weeb Central", "en")
internal class WeebCentral(context: MangaLoaderContext) : AbstractMangaParser(context, MangaParserSource.WEEBCENTRAL),
    MangaParserAuthProvider {

    override val configKeyDomain = ConfigKey.Domain("weebcentral.com")

    override val authUrl: String
        get() = "https://$domain"

    private val cooldown = java.util.concurrent.atomic.AtomicLong(0L)

    override val webClient by lazy {
        val client = context.httpClient.newBuilder().addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.code == 429) {
                val hint = response.header("Retry-After")
                val waitMs = when {
                    hint == null -> 15_000L
                    hint.trim().toLongOrNull() != null ->
                        hint.trim().toLong().coerceIn(1L, 86_400L) * 1000L
                    else -> response.headers.getDate("Retry-After")?.let {
                        (it.time - System.currentTimeMillis()).coerceAtLeast(1000L)
                    } ?: 15_000L
                }
                val until = System.currentTimeMillis() + waitMs
                synchronized(cooldown) { cooldown.set(maxOf(cooldown.get(), until)) }
            }
            response
        }.build()
        OkHttpWebClient(client, source)
    }

    // Keep only parsed results in memory. A per-key lock lets unrelated titles
    // load concurrently and makes repeated taps share the first successful load.
    private class Recent<T : Any>(private val capacity: Int, private val ttlSeconds: Long) {
        private class Slot<T> {
            val gate = Mutex()
            var value: T? = null
            var saved = 0L
        }
        private val entries = java.util.LinkedHashMap<String, Slot<T>>(16, 0.75f, true)
        private var session: String? = null

        suspend fun get(key: String, account: String?, load: suspend () -> T): T {
            val slot = synchronized(entries) {
                if (account != session) {
                    entries.clear()
                    session = account
                }
                val result = entries.getOrPut(key) { Slot<T>() }
                if (entries.size > capacity) entries.remove(entries.keys.first())
                result
            }
            return slot.gate.withLock {
                val hit = slot.value
                if (hit != null && System.nanoTime() - slot.saved < ttlSeconds * 1_000_000_000L) {
                    return@withLock hit
                }
                val fresh = load()
                if (fresh !is Collection<*> || fresh.isNotEmpty()) {
                    slot.saved = System.nanoTime()
                    slot.value = fresh
                }
                fresh
            }
        }
    }

    private val filters = Recent<MangaListFilterOptions>(1, 1800)
    private val results = Recent<List<Manga>>(12, 60)
    private val details = Recent<Manga>(12, 90)
    private val pages = Recent<List<MangaPage>>(12, 60)

    private suspend fun sessionKey() = context.cookieJar.getCookies(domain)
        .firstOrNull { it.name == "access_token" }?.value

    // Allow short browsing bursts within the original five-per-15-second budget.
    private val requestGate = Mutex()
    private val starts = java.util.ArrayDeque<Long>(5)

    private suspend fun pacedGet(url: String) = pacedGet(url.toHttpUrl())

    private suspend fun pacedGet(url: HttpUrl): okhttp3.Response {
        awaitPermit()
        return try {
            webClient.httpGet(url)
        } catch (error: org.jsoup.HttpStatusException) {
            if (error.statusCode != 429 || cooldown.get() - System.currentTimeMillis() !in 1L..20_000L) throw error
            awaitPermit()
            webClient.httpGet(url)
        }
    }

    private suspend fun awaitPermit() {
        requestGate.withLock {
            while (starts.size >= 5) {
                val remaining = 15_000_000_000L - (System.nanoTime() - starts.getFirst())
                if (remaining <= 0L) {
                    starts.removeFirst()
                } else {
                    delay((remaining + 999_999L) / 1_000_000L)
                }
            }
            while (true) {
                val waitMs = cooldown.get() - System.currentTimeMillis()
                if (waitMs <= 0) break
                if (waitMs > 20_000L) throw tsuki.exception.TooManyRequestExceptions("https://$domain", waitMs)
                delay(waitMs)
            }
            starts.addLast(System.nanoTime())
        }
    }

    override suspend fun isAuthorized(): Boolean =
        context.cookieJar.getCookies(domain).any { it.name == "access_token" }

    override suspend fun getUsername(): String {
        return pacedGet("https://$domain/users/me/profiles")
            .parseHtml()
            .selectFirstOrThrow("div:has(section > .avatar) .text-4xl")
            .text()
    }

    override val availableSortOrders: Set<SortOrder> = EnumSet.of(
        SortOrder.RELEVANCE,
        SortOrder.ALPHABETICAL,
        SortOrder.ALPHABETICAL_DESC,
        SortOrder.POPULARITY,
        SortOrder.POPULARITY_ASC,
        SortOrder.RATING,
        SortOrder.RATING_ASC,
        SortOrder.ADDED,
        SortOrder.ADDED_ASC,
        SortOrder.UPDATED,
        SortOrder.UPDATED_ASC,
    )

    override val filterCapabilities: MangaListFilterCapabilities =
        MangaListFilterCapabilities(
            isMultipleTagsSupported = true,
            isTagsExclusionSupported = true,
            isSearchSupported = true,
            isSearchWithFiltersSupported = true,
        )

    override suspend fun getFilterOptions(): MangaListFilterOptions =
        filters.get(domain, sessionKey()) { loadFilters() }

    private suspend fun loadFilters(): MangaListFilterOptions {
        val document = pacedGet("https://$domain/search")
            .parseHtml()

        val tags = document.select("section[x-show=show_filter] div:contains(tags) fieldset label").mapToSet {
            MangaTag(
                title = it.selectFirstOrThrow("span").text(),
                key = it.selectFirstOrThrow("input[id$=value]").attr("value"),
                source = source,
            )
        }

        val states = EnumSet.of(
            MangaState.ONGOING, MangaState.FINISHED, MangaState.ABANDONED, MangaState.PAUSED,
        )

        val types = EnumSet.of(
            ContentType.MANGA, ContentType.MANHWA, ContentType.MANHUA, ContentType.COMICS,
        )

        val rating = EnumSet.of(
            ContentRating.SAFE, ContentRating.SUGGESTIVE,
        )

        return MangaListFilterOptions(
            availableTags = tags,
            availableStates = states,
            availableContentTypes = types,
            availableContentRating = rating,
        )
    }

    override suspend fun getList(offset: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
        val url = "https://$domain/search/data".toHttpUrl().newBuilder().apply {
            addQueryParameter("limit", "32")
            addQueryParameter("offset", offset.toString())
            filter.query?.let {
                val query = it
                    .replace(Regex("""[^a-zA-Z0-9\s]"""), " ")
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                addQueryParameter("text", query)
            }
            addQueryParameter(
                name = "sort",
                value = when (order) {
                    SortOrder.RELEVANCE -> "Best Match"
                    SortOrder.ALPHABETICAL, SortOrder.ALPHABETICAL_DESC -> "Alphabet"
                    SortOrder.POPULARITY, SortOrder.POPULARITY_ASC -> "Popularity"
                    SortOrder.RATING, SortOrder.RATING_ASC -> "Subscribers"
                    SortOrder.ADDED, SortOrder.ADDED_ASC -> "Recently Added"
                    SortOrder.UPDATED, SortOrder.UPDATED_ASC -> "Latest Updates"
                    else -> throw UnsupportedOperationException("unsupported order: $order")
                },
            )
            addQueryParameter(
                name = "order",
                value = when (order) {
                    SortOrder.RELEVANCE, SortOrder.ALPHABETICAL, SortOrder.POPULARITY_ASC, SortOrder.RATING_ASC, SortOrder.ADDED_ASC, SortOrder.UPDATED_ASC -> "Ascending"
                    SortOrder.ALPHABETICAL_DESC, SortOrder.POPULARITY, SortOrder.RATING, SortOrder.ADDED, SortOrder.UPDATED -> "Descending"
                    else -> throw UnsupportedOperationException("unsupported order: $order")
                },
            )
            addQueryParameter("official", "Any")
            addQueryParameter("anime", "Any")
            with(filter.contentRating) {
                addQueryParameter(
                    name = "adult",
                    value = when {
                        isEmpty() -> "Any"
                        ContentRating.SAFE in this && ContentRating.SUGGESTIVE in this -> "Any"
                        ContentRating.SAFE in this -> "False"
                        ContentRating.SUGGESTIVE in this -> "True"
                        else -> throw UnsupportedOperationException("unsupported content rating: $this")
                    },
                )
            }
            filter.states.forEach { state ->
                addQueryParameter(
                    name = "included_status",
                    value = when (state) {
                        MangaState.ONGOING -> "Ongoing"
                        MangaState.FINISHED -> "Complete"
                        MangaState.ABANDONED -> "Canceled"
                        MangaState.PAUSED -> "Hiatus"
                        else -> throw UnsupportedOperationException("unsupported state: $state")
                    },
                )
            }
            filter.types.forEach { type ->
                addQueryParameter(
                    name = "included_type",
                    value = when (type) {
                        ContentType.MANGA -> "Manga"
                        ContentType.MANHWA -> "Manhwa"
                        ContentType.MANHUA -> "Manhua"
                        ContentType.COMICS -> "OEL"
                        else -> throw UnsupportedOperationException("unsupported type: $type")
                    },
                )
            }
            filter.tags.forEach { tag ->
                addQueryParameter("included_tag", tag.key)
            }
            filter.tagsExclude.forEach { tag ->
                addQueryParameter("excluded_tag", tag.key)
            }
            addQueryParameter("display_mode", "Full Display")
        }.build()

        return results.get(url.toString(), sessionKey()) { loadResults(url) }
    }

    private suspend fun loadResults(url: HttpUrl): List<Manga> {
        val document = pacedGet(url).parseHtml()

        return document.select("article:has(section)").map { element ->
            val mangaId = element.selectFirstOrThrow("a")
                .attrAsAbsoluteUrl("href")
                .toHttpUrl()
                .pathSegments[1]
            val authors = element.select("div:contains(author) a").eachText().filter { it.isNotBlank() }.toSet()
            val title =
                element.selectFirst("div.text-ellipsis.truncate.text-white.text-center.text-lg.z-20.w-\\[90\\%\\]")
                    ?.text()
                    ?: "No name"
            Manga(
                id = generateUid(mangaId),
                url = mangaId,
                publicUrl = "https://$domain/series/$mangaId",
                title = title,
                altTitles = emptySet(),
                rating = RATING_UNKNOWN,
                contentRating = if (element.selectFirst("svg:has(style:containsData(ff0000))") == null) {
                    ContentRating.SAFE
                } else {
                    ContentRating.SUGGESTIVE
                },
                coverUrl = element.selectFirst("picture img")?.attrAsAbsoluteUrlOrNull("src"),
                tags = element.selectFirst("div:contains(Tag(s): )")?.text()
                    ?.substringAfter("Tag(s): ")
                    ?.split(", ")
                    ?.mapToSet {
                        MangaTag(
                            title = it,
                            key = it,
                            source = source,
                        )
                    }
                    .orEmpty(),
                state = when (element.selectFirst("div:contains(status) span")?.text()) {
                    "Ongoing" -> MangaState.ONGOING
                    "Complete" -> MangaState.FINISHED
                    "Canceled" -> MangaState.ABANDONED
                    "Hiatus" -> MangaState.PAUSED
                    else -> null
                },
                authors = authors,
                largeCoverUrl = null,
                chapters = null,
                source = source,
            )
        }
    }

    override suspend fun getDetails(manga: Manga): Manga =
        details.get("$domain/series/${manga.url}", sessionKey()) { loadDetails(manga) }

    private suspend fun loadDetails(manga: Manga): Manga = coroutineScope {
        val document = pacedGet("https://$domain/series/${manga.url}")
            .parseHtml()

        val chapters = async { getChapters(manga.url, document) }

        val sectionLeft = document.select("section[x-data] > section")[0]
        val sectionRight = document.select("section[x-data] > section")[1]
        val authors = sectionLeft.select("ul > li:has(strong:contains(Author)) > span > a")
            .eachText().filter { it.isNotBlank() }.toSet()

        manga.copy(
            title = sectionRight.selectFirstOrThrow("h1").text(),
            altTitles = sectionRight.select("li:has(strong:contains(Associated Name)) li")
                .eachText().toSet(),
            publicUrl = "https://$domain/series/${manga.url}",
            rating = RATING_UNKNOWN,
            contentRating = if (sectionLeft.selectFirst("ul > li > strong:contains(Official Translation) + a:contains(Yes)") != null) {
                ContentRating.SUGGESTIVE
            } else {
                ContentRating.SAFE
            },
            coverUrl = sectionLeft.selectFirst("img")?.attrAsAbsoluteUrlOrNull("src"),
            tags = sectionLeft.select("ul > li:has(strong:contains(Tag)) a").mapToSet {
                MangaTag(
                    title = it.text(),
                    key = it.text(),
                    source = source,
                )
            },
            state = when (sectionLeft.selectFirst("ul > li:has(strong:contains(Status)) > a")?.text()) {
                "Ongoing" -> MangaState.ONGOING
                "Complete" -> MangaState.FINISHED
                "Canceled" -> MangaState.ABANDONED
                "Hiatus" -> MangaState.PAUSED
                else -> null
            },
            authors = authors,
            description = Element("div").also { desc ->
                sectionRight.selectFirst("li:has(strong:contains(Description)) > p")?.let {
                    desc.appendChild(it)
                }

                val ul = Element("ul")
                sectionLeft.select("ul > li:has(strong:contains(Track)) abbr").stream().forEach { abbr ->
                    abbr.selectFirst("a")?.attr("href")?.let { url ->
                        val a = Element("a")
                            .text(
                                abbr.attr("title"),
                            )
                            .attr("href", url)

                        ul.appendChild(
                            Element("li").appendChild(a),
                        )
                    }
                }

                if (ul.children().isNotEmpty()) {
                    desc.append("<br><strong>Links:</strong>")
                    desc.appendChild(ul)
                }
            }.outerHtml(),
            chapters = chapters.await(),
            source = source,
        )
    }

    private suspend fun getChapters(mangaId: String, mangaDocument: Document): List<MangaChapter> {
        val document = if (mangaDocument.selectFirst("#chapter-list > button[hx-get*=full-chapter-list]") != null) {
            pacedGet("https://$domain/series/$mangaId/full-chapter-list").parseHtml()
        } else {
            mangaDocument
        }

        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ENGLISH)
        return document.select("div[x-data] > a").mapChapters(reversed = true) { i, element ->
            val chapterId = element.attrAsAbsoluteUrl("href")
                .toHttpUrl()
                .pathSegments[1]
            val name = element.selectFirstOrThrow("span.flex > span").text()

            MangaChapter(
                id = generateUid(chapterId),
                url = chapterId,
                title = name,
                number = Regex("""(?<!S)\b(\d+(\.\d+)?)\b""").find(name)
                    ?.groupValues?.get(1)?.toFloatOrNull()
                    ?: i.toFloat(),
                volume = Regex("""(?:S|vol(?:ume)?)\s*(\d+)""").find(name)
                    ?.groupValues?.get(1)?.toInt()
                    ?: 0,
                scanlator = when (element.selectFirst("svg")?.attr("stroke")) {
                    "#d8b4fe" -> "Official"
                    else -> null
                },
                uploadDate = dateFormat.parseSafe(
                    element.selectFirst("time[datetime]")?.attr("datetime"),
                ),
                branch = null,
                source = source,
            )
        }
    }

    override suspend fun getPages(chapter: MangaChapter): List<MangaPage> =
        pages.get("$domain/chapters/${chapter.url}", sessionKey()) { loadPages(chapter) }

    private suspend fun loadPages(chapter: MangaChapter): List<MangaPage> {
        val url = "https://$domain".toHttpUrl().newBuilder().apply {
            addPathSegment("chapters")
            addPathSegment(chapter.url)
            addPathSegment("images")
            addQueryParameter("is_prev", "False")
            addQueryParameter("reading_style", "long_strip")
        }.build()

        val document = pacedGet(url).parseHtml()

        return document.select("section[x-data~=scroll] > img").map { element ->
            val pageUrl = element.attrAsAbsoluteUrl("src")

            MangaPage(
                id = generateUid(pageUrl),
                url = pageUrl,
                preview = null,
                source = source,
            )
        }
    }

    override suspend fun resolveLink(resolver: LinkResolver, link: HttpUrl): Manga? {
        val mangaId = link.pathSegments[1]

        return resolver.resolveManga(this, mangaId)
    }
}