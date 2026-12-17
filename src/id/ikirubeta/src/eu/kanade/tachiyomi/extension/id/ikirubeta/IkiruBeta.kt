package eu.kanade.tachiyomi.extension.id.ikirubeta

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.asObservableSuccess
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import rx.Observable
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class IkiruBeta : HttpSource() {

    override val supportsLatest = true

    override fun headersBuilder() = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    override val client: OkHttpClient = network.client.newBuilder()
        .rateLimit(4)
        .build()

    private val dateFormats = arrayOf(
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US),
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US),
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US),
    )

    init {
        dateFormats.forEach { it.timeZone = TimeZone.getTimeZone("UTC") }
    }

    private fun normalizeIso(value: String): String = value.trim()
        .replace(Regex("Z$"), "+0000")
        .replace(Regex("([+-]\\d{2}):(\\d{2})$"), "\$1\$2")

    private fun parseDate(value: String?): Long {
        if (value.isNullOrBlank()) return 0L
        for (format in dateFormats) {
            try {
                val date = format.parse(normalizeIso(value))
                if (date != null) return date.time
            } catch (_: Exception) {
            }
        }
        return 0L
    }

    // ============================== Popular ===============================

    override fun popularMangaRequest(page: Int): Request {
        val url = seriesListUrl(page)
            .addQueryParameter("sort", "popular")
            .build()
        return GET(url, headers)
    }

    override fun popularMangaParse(response: Response): MangasPage = parseSeriesList(response)

    // ============================== Latest ================================

    override fun latestUpdatesRequest(page: Int): Request {
        val url = seriesListUrl(page)
            .addQueryParameter("sort", "update")
            .build()
        return GET(url, headers)
    }

    override fun latestUpdatesParse(response: Response): MangasPage = parseSeriesList(response)

    // ============================== Search ================================

    override fun fetchSearchManga(page: Int, query: String, filters: FilterList): Observable<MangasPage> = if (query.startsWith("https://") || query.startsWith("http://")) {
        deepLink(query)
    } else {
        super.fetchSearchManga(page, query, filters)
    }

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val builder = seriesListUrl(page)
        if (query.isNotBlank()) {
            builder.addQueryParameter("q", query.trim())
        }
        return GET(builder.build(), headers)
    }

    override fun searchMangaParse(response: Response): MangasPage = parseSeriesList(response)

    override fun getFilterList() = FilterList()

    private fun seriesListUrl(page: Int) = "$baseUrl/api/v1/series".toHttpUrl()
        .newBuilder()
        .addQueryParameter("page", page.toString())

    private fun parseSeriesList(response: Response): MangasPage {
        val root = JSONObject(response.body!!.string())
        checkSuccess(root)
        val data = root.optJSONArray("data") ?: JSONArray()
        val mangas = ArrayList<SManga>()

        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            mangas.add(item.toSManga())
        }

        val pagination = root.optJSONObject("pagination")
        val hasNextPage = pagination?.optBoolean("hasNextPage", false) ?: false
        return MangasPage(mangas, hasNextPage)
    }

    // ============================== Details ===============================

    private fun mangaSlug(manga: SManga): String {
        val raw = manga.url.trim()
        if (raw.startsWith("{")) {
            return JSONObject(raw).optString("slug")
        }
        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            val segments = raw.toHttpUrl().pathSegments
            return if (segments.size > 1) segments[1] else raw
        }
        return raw.removePrefix("/manga/").removePrefix("/").trim('/')
    }

    override fun getMangaUrl(manga: SManga): String {
        val url = "$baseUrl/series".toHttpUrl().newBuilder()
            .addPathSegment(mangaSlug(manga))
            .build()
        return url.toString()
    }

    override fun mangaDetailsRequest(manga: SManga): Request {
        val url = "$baseUrl/api/v1/series".toHttpUrl().newBuilder()
            .addPathSegment(mangaSlug(manga))
            .build()
        return GET(url, headers)
    }

    override fun mangaDetailsParse(response: Response): SManga {
        val root = JSONObject(response.body!!.string())
        checkSuccess(root)
        return root.getJSONObject("data").toSManga()
    }

    private fun JSONObject.toSManga(): SManga {
        val slug = optString("slug")
        val title = optString("title")
        val synopsis = optString("synopsis")
        val altTitles = optJSONArray("altTitles").toStringList()
            .filterNot { it.trim().equals(title.trim(), true) }

        val description = StringBuilder()
        if (synopsis.isNotBlank()) {
            description.append(Jsoup.parseBodyFragment(synopsis, baseUrl).text())
        }
        if (altTitles.isNotEmpty()) {
            if (description.isNotEmpty()) description.append("\n\n")
            description.append("Judul alternatif: ")
            description.append(altTitles.joinToString(", "))
        }

        val genres = optJSONArray("genreNames").toStringList()
        val result = SManga.create()
        result.url = slug
        result.title = title
        result.description = description.toString()
        result.thumbnail_url = optString("coverUrl").takeIf { it.isNotBlank() }

        val authorValue = optString("author")
        val artistValue = optString("artist")
        result.author = authorValue.takeIf { it.isNotBlank() }
        result.artist = artistValue.takeIf { it.isNotBlank() }
        result.genre = genres.joinToString().takeIf { it.isNotBlank() }

        val mangaStatus = optString("status")
        result.status = when {
            mangaStatus.equals("ongoing", true) -> SManga.ONGOING
            mangaStatus.equals("completed", true) -> SManga.COMPLETED
            mangaStatus.equals("hiatus", true) -> SManga.ON_HIATUS
            mangaStatus.equals("cancelled", true) -> SManga.CANCELLED
            else -> SManga.UNKNOWN
        }
        result.initialized = true
        return result
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val values = ArrayList<String>()
        for (i in 0 until length()) {
            val value = optString(i)
            if (value.isNotBlank()) values.add(value)
        }
        return values
    }

    // ============================== Chapters ==============================

    override fun chapterListRequest(manga: SManga): Request {
        val url = "$baseUrl/api/v1/series".toHttpUrl().newBuilder()
            .addPathSegment(mangaSlug(manga))
            .build()
        return GET(url, headers)
    }

    override fun chapterListParse(response: Response): List<SChapter> {
        val root = JSONObject(response.body!!.string())
        checkSuccess(root)
        val data = root.getJSONObject("data")
        val slug = data.optString("slug")
        val chapters = data.optJSONArray("chapters") ?: JSONArray()
        val result = ArrayList<SChapter>()

        for (i in 0 until chapters.length()) {
            val item = chapters.optJSONObject(i) ?: continue
            val number = item.optString("chapterNumber")
            if (number.isBlank()) continue

            val chapter = SChapter.create()
            chapter.url = "/manga/$slug/chapter-${number.removeSuffix(".0")}"
            chapter.name = cleanChapterName(number, item.optString("title"))
            chapter.chapter_number = number.toFloatOrNull() ?: -1f
            chapter.date_upload = parseDate(item.optString("publishedAt"))
            result.add(chapter)
        }
        return result
    }

    private fun cleanChapterName(number: String, title: String): String {
        val regex = Regex("(Chapter\\s*[\\d.]+(?:\\s*[:\\-].*)?)", RegexOption.IGNORE_CASE)
        val matches = regex.findAll(title).toList()
        if (matches.isEmpty()) return "Chapter ${number.removeSuffix(".0")}"
        val matched = matches.last().value
        return if (matched.startsWith("chapter", true)) {
            "Chapter" + matched.substring(7)
        } else {
            matched
        }
    }

    override fun getChapterUrl(chapter: SChapter): String {
        val key = parseChapterKey(chapter.url)
        return "$baseUrl/series".toHttpUrl().newBuilder()
            .addPathSegment(key.first)
            .addPathSegment("chapter")
            .addPathSegment(key.second)
            .build()
            .toString()
    }

    // ============================== Pages ==================================

    override fun pageListRequest(chapter: SChapter): Request {
        val key = parseChapterKey(chapter.url)
        val url = "$baseUrl/api/v1/series".toHttpUrl().newBuilder()
            .addPathSegment(key.first)
            .addPathSegment("chapters")
            .addPathSegment(key.second)
            .build()
        return GET(url, headers)
    }

    override fun pageListParse(response: Response): List<Page> {
        val root = JSONObject(response.body!!.string())
        checkSuccess(root)
        val data = root.getJSONObject("data")
        val pages = data.optJSONArray("pages") ?: JSONArray()
        val pageItems = ArrayList<JSONObject>()

        for (i in 0 until pages.length()) {
            val item = pages.optJSONObject(i) ?: continue
            pageItems.add(item)
        }

        pageItems.sortBy { it.optInt("pageNumber", 0) }
        val result = ArrayList<Page>()
        for (i in pageItems.indices) {
            val imageUrl = pageItems[i].optString("imageUrl")
            if (imageUrl.isNotBlank()) {
                result.add(Page(result.size, imageUrl = imageUrl))
            }
        }
        return result
    }

    override fun imageUrlParse(response: Response): String = ""

    // ============================== Helpers ===============================

    private fun parseChapterKey(url: String): Pair<String, String> {
        val regex = Regex("/manga/([^/]+)/chapter-([\\d.]+)/?$")
        val match = regex.find(url)
            ?: throw Exception("Refresh the chapter list")
        return Pair(match.groupValues[1], match.groupValues[2])
    }

    private fun checkSuccess(root: JSONObject) {
        if (!root.optBoolean("success", false)) {
            throw Exception(if (root.optString("message").isNotBlank()) root.optString("message") else "Request failed")
        }
        if (root.isNull("data")) {
            throw Exception("Empty response data")
        }
    }

    private fun deepLink(url: String): Observable<MangasPage> {
        try {
            val httpUrl = url.toHttpUrl()
            if (!httpUrl.host.endsWith("ikiru.wtf")) {
                return Observable.error(Exception("Unsupported url"))
            }

            val segments = httpUrl.pathSegments
            if (segments.size < 2 || (segments[0] != "manga" && segments[0] != "series")) {
                return Observable.error(Exception("Unsupported url"))
            }

            val requestUrl = "$baseUrl/api/v1/series".toHttpUrl().newBuilder()
                .addPathSegment(segments[1])
                .build()

            return client.newCall(GET(requestUrl, headers))
                .asObservableSuccess()
                .map { response ->
                    val root = JSONObject(response.body!!.string())
                    checkSuccess(root)
                    MangasPage(listOf(root.getJSONObject("data").toSManga()), false)
                }
        } catch (e: Exception) {
            return Observable.error(e)
        }
    }
}
