package eu.kanade.tachiyomi.extension.id.cosmicscansid

import android.util.LruCache
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonRequestBody
import okhttp3.HttpUrl.Builder
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import rx.Observable
import java.io.IOException
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class CosmicScansID : HttpSource() {

    override val supportsLatest = true

    private val apiUrl = "https://cdncid.csmcscns.id/v1/manga"

    private val imageEndpoint = "$apiUrl/img/r".toHttpUrl()

    private val imageSessions = LruCache<String, ImageSession>(16)

    private val cursorCache = mutableMapOf<String, String>()

    private val lastPage = mutableMapOf<String, Int>()

    override val client: OkHttpClient = network.client.newBuilder()
        .addInterceptor(::imageInterceptor)
        .rateLimit(3, 1.seconds)
        .build()

    override fun headersBuilder() = super.headersBuilder()
        .set("Origin", baseUrl)
        .set("Referer", "$baseUrl/")

    // URL compat: handle old "/manga/slug" and new "/series/slug"
    private fun SManga.slug(): String = url
        .removePrefix("/manga/")
        .removePrefix("/series/")
        .trimEnd('/')

    // Popular
    override fun popularMangaRequest(page: Int): Request {
        val key = "popular"
        lastPage[key] = page
        val url = "$apiUrl/filter".toHttpUrl().newBuilder()
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .addQueryParameter("order_by", "popular")
            .addCursor(key, page)
            .build()
        return GET(url, headers)
    }

    override fun popularMangaParse(response: Response): MangasPage = parseMangaPage(response, "popular")

    // Latest
    override fun latestUpdatesRequest(page: Int): Request {
        val key = "update"
        lastPage[key] = page
        val url = "$apiUrl/filter".toHttpUrl().newBuilder()
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .addQueryParameter("order_by", "update")
            .addCursor(key, page)
            .build()
        return GET(url, headers)
    }

    override fun latestUpdatesParse(response: Response): MangasPage = parseMangaPage(response, "update")

    // Search
    override fun fetchSearchManga(
        page: Int,
        query: String,
        filters: FilterList,
    ): Observable<MangasPage> {
        if (query.isBlank() && !filters.hasActiveFilters() && page > 1) {
            return Observable.just(MangasPage(emptyList(), false))
        }
        return super.fetchSearchManga(page, query, filters)
            .map { mangasPage ->
                val clientFilters = filters.buildClientFilters()
                if (clientFilters.isEmpty()) {
                    mangasPage
                } else {
                    val filtered = mangasPage.mangas.filter { manga ->
                        clientFilters.all { predicate -> predicate(manga) }
                    }
                    MangasPage(filtered, mangasPage.hasNextPage)
                }
            }
    }

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val endpoint = when {
            query.isNotBlank() -> "search"
            filters.firstInstanceOrNull<ProjectFilter>()?.state == 1 -> "latestProject"
            else -> "filter"
        }
        val key = searchKey(query, filters, endpoint)
        lastPage[key] = page
        val url = "$apiUrl/$endpoint".toHttpUrl().newBuilder()
            .addQueryParameter("limit", PAGE_SIZE.toString())
            .apply {
                if (query.isNotBlank()) addQueryParameter("q", query)
                if (endpoint == "filter") addOrderFilter(filters)
                if (endpoint != "search") addCursor(key, page)
            }
            .build()
        return GET(url, headers)
    }

    override fun searchMangaParse(response: Response): MangasPage {
        val query = response.request.url.queryParameter("q").orEmpty()
        val path = response.request.url.encodedPath.substringAfterLast('/')
        val key = when (path) {
            "filter", "latestProject" -> searchKeyFromUrl(response, path)
            else -> searchKey(query, FilterList(), "search")
        }
        return parseMangaPage(response, key)
    }

    // Details
    override fun getMangaUrl(manga: SManga): String = "$baseUrl/series/${manga.slug()}"

    override fun mangaDetailsRequest(manga: SManga): Request {
        val slug = manga.slug()
        return GET("$apiUrl/mangaDetail/$slug", headers)
    }

    override fun mangaDetailsParse(response: Response): SManga = response.parseAs<MangaDetailResponse>().data.toSMangaDetails()

    // Chapters
    override fun chapterListRequest(manga: SManga): Request = mangaDetailsRequest(manga)

    override fun chapterListParse(response: Response): List<SChapter> = response.parseAs<MangaDetailResponse>().data.chapters.orEmpty()
        .filter { it.slug?.isNotBlank() == true && it.redirectLink.isNullOrBlank() }
        .map { it.toSChapter() }

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/chapter/${chapter.url.substringAfterLast('/')}"

    // Pages
    override fun pageListRequest(chapter: SChapter): Request {
        val slug = chapter.url.substringAfterLast('/')
        return GET("$apiUrl/readingPage/$slug", headers)
    }

    override fun pageListParse(response: Response): List<Page> {
        val slug = response.request.url.pathSegments.last()
        val data = response.parseAs<ReadingPageResponse>().data
        if (!data.redirectLink.isNullOrBlank()) return emptyList()
        return List(imageSession(slug).pageCount) { Page(it, imageUrl = "$imageEndpoint#$slug:$it") }
    }

    override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException()

    // Page urls stay stable; the short-lived token is minted per request
    private fun imageInterceptor(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val target = request.url.fragment
        if (target == null ||
            request.url.host != imageEndpoint.host ||
            request.url.encodedPath != imageEndpoint.encodedPath
        ) {
            return chain.proceed(request)
        }
        val slug = target.substringBeforeLast(':')
        val index = target.substringAfterLast(':').toInt()

        val session = imageSession(slug)
        val response = chain.proceed(request.newBuilder().url(session.imageUrl(slug, index)).build())
        if (response.code != 403) return response

        response.close()
        val renewed = imageSession(slug, rejected = session)
        return chain.proceed(request.newBuilder().url(renewed.imageUrl(slug, index)).build())
    }

    private fun ImageSession.imageUrl(slug: String, index: Int): String = "$apiUrl/img/r/${token(slug, index)}"

    // One session per chapter like the site's reader
    @Synchronized
    private fun imageSession(slug: String, rejected: ImageSession? = null): ImageSession {
        imageSessions.get(slug)?.takeIf { it !== rejected }?.let { return it }

        try {
            val config = client.newCall(GET("$apiUrl/img/config", headers)).execute()
                .parseAs<ImageConfigResponse>().data
            // "dev-bypass" is the site reader's token while protection is off
            val token = if (config.protectionEnabled) {
                solveTurnstile(baseUrl, config.turnstileSiteKey, slug.replace(INVALID_CDATA, "_").take(255))
            } else {
                "dev-bypass"
            }
            val keys = ImageSessionKeys()
            val body = ImageSessionRequest(token, slug, keys.publicKey, keys.deviceKey).toJsonRequestBody()
            val sealed = client.newCall(POST("$apiUrl/img/session", headers, body)).execute()
                .parseAs<ImageSessionResponse>().data
            return keys.open(sealed).also { imageSessions.put(slug, it) }
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException(e.message, e)
        }
    }

    // Filters
    override fun getFilterList() = getCosmicScansIDFilterList()

    // Utilities
    private fun parseMangaPage(response: Response, key: String): MangasPage {
        val result = response.parseAs<MangaListResponse>()
        val page = lastPage[key] ?: 1
        if (!result.cursor?.nextCursor.isNullOrBlank()) {
            cursorCache["$key:${page + 1}"] = result.cursor?.nextCursor.orEmpty()
        }
        return MangasPage(result.data.map { it.toSManga() }, result.cursor?.hasNext == true)
    }

    private fun Builder.addCursor(key: String, page: Int): Builder = apply {
        if (page > 1) {
            cursorCache["$key:$page"]?.takeIf { it.isNotBlank() }
                ?.let { addQueryParameter("after", it) }
        }
    }

    private fun Builder.addOrderFilter(filters: FilterList): Builder = apply {
        filters.firstInstanceOrNull<OrderFilter>()?.value
            ?.takeIf { it.isNotBlank() }
            ?.let { addQueryParameter("order_by", it) }
    }

    private fun FilterList.buildClientFilters(): List<(SManga) -> Boolean> {
        val predicates = mutableListOf<(SManga) -> Boolean>()

        firstInstanceOrNull<StatusFilter>()?.value?.takeIf { it.isNotBlank() }?.let { status ->
            predicates += { manga ->
                manga.status == when (status.lowercase(Locale.ROOT)) {
                    "ongoing" -> SManga.ONGOING
                    "completed", "complete" -> SManga.COMPLETED
                    "hiatus" -> SManga.ON_HIATUS
                    else -> SManga.UNKNOWN
                }
            }
        }

        firstInstanceOrNull<TypeFilter>()?.value?.takeIf { it.isNotBlank() }?.let { type ->
            predicates += { manga ->
                manga.description?.contains("Type: $type", ignoreCase = true) == true
            }
        }

        val selectedGenres = firstInstanceOrNull<GenreFilter>()?.state
            ?.filter { it.state }
            ?.map { it.genre }
            ?: emptyList()
        if (selectedGenres.isNotEmpty()) {
            predicates += { manga ->
                val mangaGenres = manga.genre.orEmpty()
                selectedGenres.all { selected ->
                    mangaGenres.contains(selected, ignoreCase = true)
                }
            }
        }

        return predicates
    }

    private fun FilterList.hasActiveFilters(): Boolean = firstInstanceOrNull<OrderFilter>()?.state != 0 ||
        firstInstanceOrNull<StatusFilter>()?.state != 0 ||
        firstInstanceOrNull<TypeFilter>()?.state != 0 ||
        firstInstanceOrNull<ProjectFilter>()?.state == 1 ||
        firstInstanceOrNull<GenreFilter>()?.state.orEmpty().any { it.state }

    private fun searchKey(query: String, filters: FilterList, endpoint: String): String = listOf(
        endpoint,
        query,
        filters.firstInstanceOrNull<OrderFilter>()?.value.orEmpty(),
        filters.firstInstanceOrNull<StatusFilter>()?.value.orEmpty(),
        filters.firstInstanceOrNull<TypeFilter>()?.value.orEmpty(),
        filters.firstInstanceOrNull<ProjectFilter>()?.state?.toString().orEmpty(),
        filters.firstInstanceOrNull<GenreFilter>()?.state.orEmpty()
            .filter { it.state }.joinToString(",") { it.genre },
    ).joinToString(":")

    private fun searchKeyFromUrl(response: Response, endpoint: String): String {
        val url = response.request.url
        return listOf(
            endpoint,
            "",
            url.queryParameter("order_by").orEmpty(),
            "",
            "",
            if (endpoint == "latestProject") "1" else "0",
            "",
        ).joinToString(":")
    }

    companion object {
        private const val PAGE_SIZE = 24
        private val INVALID_CDATA = Regex("[^A-Za-z0-9_-]")
    }
}
