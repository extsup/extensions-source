package eu.kanade.tachiyomi.extension.id.voratoonbeta

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import keiyoushi.annotation.Source
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class VoratoonBeta : HttpSource() {

    override val supportsLatest = true

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    private val rscHeaders: Headers
        get() = headers.newBuilder().set("RSC", "1").build()

    // ============================== RSC helper ==============================

    private fun findObject(el: JsonElement, predicate: (JsonObject) -> Boolean): JsonObject? = when (el) {
        is JsonObject -> if (predicate(el)) el else el.values.firstNotNullOfOrNull { findObject(it, predicate) }
        is JsonArray -> el.firstNotNullOfOrNull { findObject(it, predicate) }
        else -> null
    }

    private fun Response.rscFind(predicate: (JsonObject) -> Boolean): JsonObject? {
        val text = use { it.body.string() }
        for (line in text.lineSequence()) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val payload = line.substring(idx + 1)
            if (!payload.startsWith("{") && !payload.startsWith("[")) continue
            val el = runCatching { json.parseToJsonElement(payload) }.getOrNull() ?: continue
            findObject(el, predicate)?.let { return it }
        }
        return null
    }

    private inline fun <reified T> JsonObject.toDto(): T = json.decodeFromJsonElement<T>(this)

    // ============================== Listing ==============================

    private fun browseRequest(page: Int, sort: String?, query: String?): Request {
        val url = "$baseUrl/browse".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            if (sort != null) addQueryParameter("sort", sort)
            if (!query.isNullOrBlank()) addQueryParameter("q", query)
        }.build()
        return GET(url, rscHeaders)
    }

    override fun popularMangaRequest(page: Int) = browseRequest(page, "popular", null)

    override fun latestUpdatesRequest(page: Int) = browseRequest(page, "new", null)

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList) = browseRequest(page, null, query)

    override fun popularMangaParse(response: Response) = parseBrowse(response)

    override fun latestUpdatesParse(response: Response) = parseBrowse(response)

    override fun searchMangaParse(response: Response) = parseBrowse(response)

    private fun parseBrowse(response: Response): MangasPage {
        val obj = response.rscFind { "series" in it && "seriesMeta" in it }
            ?: throw Exception("Daftar seri tidak ditemukan (situs mungkin berubah)")
        val dto = obj.toDto<BrowseDto>()
        val hasNext = dto.seriesMeta?.let { (it.page ?: 0) < (it.lastPage ?: 0) } ?: false
        return MangasPage(dto.series.map { it.toSManga() }, hasNext)
    }

    // ============================== Details & Chapters ==============================

    override fun getMangaUrl(manga: SManga) = "$baseUrl${manga.url}"

    override fun mangaDetailsRequest(manga: SManga) = GET("$baseUrl${manga.url}", rscHeaders)

    private var lastDebug = ""

    private fun collectObjects(el: JsonElement, predicate: (JsonObject) -> Boolean, out: MutableList<JsonObject>) {
        when (el) {
            is JsonObject -> {
                if (predicate(el)) out.add(el)
                el.values.forEach { collectObjects(it, predicate, out) }
            }
            is JsonArray -> el.forEach { collectObjects(it, predicate, out) }
            else -> {}
        }
    }

    private fun Response.rscFindAll(predicate: (JsonObject) -> Boolean): List<JsonObject> {
        val info = "code=$code url=${request.url}"
        val text = use { it.body.string() }
        lastDebug = info + " len=" + text.length + " head=" + text.take(80).replace("\n", "|")
        val out = mutableListOf<JsonObject>()
        for (line in text.lineSequence()) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val payload = line.substring(idx + 1)
            if (!payload.startsWith("{") && !payload.startsWith("[")) continue
            val el = runCatching { json.parseToJsonElement(payload) }.getOrNull() ?: continue
            collectObjects(el, predicate, out)
        }
        return out
    }

    private fun findArrays(text: String, key: String): List<JsonArray> {
        val out = mutableListOf<JsonArray>()
        val marker = "\"$key\":["
        var from = 0
        while (true) {
            val i = text.indexOf(marker, from)
            if (i < 0) break
            val start = i + marker.length - 1
            var depth = 0
            var inStr = false
            var esc = false
            var end = -1
            var j = start
            while (j < text.length) {
                val c = text[j]
                if (inStr) {
                    if (esc) {
                        esc = false
                    } else if (c == '\\') {
                        esc = true
                    } else if (c == '"') {
                        inStr = false
                    }
                } else if (c == '"') {
                    inStr = true
                } else if (c == '[') {
                    depth++
                } else if (c == ']') {
                    depth--
                    if (depth == 0) {
                        end = j
                        break
                    }
                }
                j++
            }
            if (end < 0) break
            runCatching { json.parseToJsonElement(text.substring(start, end + 1)) as? JsonArray }
                .getOrNull()?.let { out.add(it) }
            from = end + 1
        }
        return out
    }

    private fun parseDetails(response: Response): SeriesDetailsDto {
        val text = response.use { it.body.string() }
        val seriesList = findArrays(text, "series")
        val series = seriesList.firstOrNull { it.isNotEmpty() }
            ?: throw Exception("Data seri tidak ditemukan [found=${seriesList.size}] len=${text.length} code=${response.code}")
        val chapters = findArrays(text, "chapters").maxByOrNull { it.size }
            ?: JsonArray(emptyList())
        return SeriesDetailsDto(
            json.decodeFromJsonElement<List<SeriesItem>>(series),
            json.decodeFromJsonElement<List<ChapterItem>>(chapters),
        )
    }

    override fun mangaDetailsParse(response: Response): SManga {
        val dto = parseDetails(response)
        return dto.series.firstOrNull()?.toSManga()
            ?: throw Exception("Data seri kosong")
    }

    override fun chapterListRequest(manga: SManga) = GET("$baseUrl${manga.url}", rscHeaders)

    override fun chapterListParse(response: Response): List<SChapter> {
        val slug = response.request.url.pathSegments.getOrNull(1)
            ?: throw Exception("Slug seri tidak ditemukan")
        val dto = parseDetails(response)
        return dto.chapters.map { it.toSChapter(slug, dateFormat) }
            .sortedByDescending { it.chapter_number }
    }

    // ============================== Pages ==============================

    override fun getChapterUrl(chapter: SChapter) = "$baseUrl${chapter.url}"

    override fun pageListRequest(chapter: SChapter) = GET("$baseUrl${chapter.url}", rscHeaders)

    override fun pageListParse(response: Response): List<Page> {
        val chapterUrl = response.request.url.toString()
        val text = response.use { it.body.string() }
        val arrays = findArrays(text, "images")
        val best = arrays.maxByOrNull { it.size }
        val images = mutableListOf<String>()
        if (best != null) {
            for (el in best) {
                val u = if (el is JsonPrimitive) {
                    el.content
                } else if (el is JsonObject) {
                    val v = el["url"] ?: el["src"] ?: el["image"]
                    (v as? JsonPrimitive)?.content
                } else {
                    null
                }
                if (u != null && u.startsWith("http")) images.add(u)
            }
        }
        if (images.isEmpty()) {
            throw Exception("Gambar chapter kosong [images=${arrays.size}] len=${text.length} code=${response.code}")
        }
        return images.mapIndexed { i, img -> Page(i, chapterUrl, img) }
    }

    override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException()
}

// ============================== DTO ==============================

@Serializable
class BrowseDto(
    val series: List<SeriesItem>,
    val seriesMeta: Meta? = null,
)

@Serializable
class Meta(val page: Int? = null, val lastPage: Int? = null)

@Serializable
class SeriesDetailsDto(
    val series: List<SeriesItem>,
    val chapters: List<ChapterItem>,
)

@Serializable
class ChapterPageDto(val chapter: ChapterItem)

@Serializable
class SeriesItem(
    private val id: Int? = null,
    private val data: SeriesData,
) {
    fun toSManga(): SManga = SManga.create().apply {
        url = "/series/${data.slug ?: id}"
        title = data.title
        thumbnail_url = data.coverImage
        author = data.author
        description = data.synopsis
        genre = data.genres?.joinToString { it.data.name }
        status = when (data.status?.lowercase()) {
            "ongoing", "on going" -> SManga.ONGOING
            "completed", "complete" -> SManga.COMPLETED
            "hiatus" -> SManga.ON_HIATUS
            "cancelled", "canceled" -> SManga.CANCELLED
            else -> SManga.UNKNOWN
        }
        initialized = true
    }
}

@Serializable
class SeriesData(
    val slug: String? = null,
    val title: String,
    val author: String? = null,
    val status: String? = null,
    val synopsis: String? = null,
    val coverImage: String? = null,
    val genres: List<GenreData>? = null,
)

@Serializable
class GenreData(val data: GenreInfo)

@Serializable
class GenreInfo(val name: String)

@Serializable
class ChapterItem(
    val data: ChapterData,
    private val createdAt: String? = null,
    private val updatedAt: String? = null,
    private val chapterIndex: Float? = null,
) {
    fun toSChapter(seriesSlug: String, fmt: SimpleDateFormat): SChapter = SChapter.create().apply {
        val index = data.index ?: chapterIndex ?: 0f
        val formatted = index.toString().removeSuffix(".0")
        url = "/series/$seriesSlug/chapter/$formatted"
        name = if (data.title.isNullOrBlank()) "Chapter $formatted" else "Chapter $formatted: ${data.title}"
        chapter_number = index
        val date = (createdAt ?: updatedAt).orEmpty().take(19)
        date_upload = runCatching { fmt.parse(date)?.time }.getOrNull() ?: 0L
    }
}

@Serializable
class ChapterData(
    val index: Float? = null,
    val title: String? = null,
    val images: List<String>? = null,
)
