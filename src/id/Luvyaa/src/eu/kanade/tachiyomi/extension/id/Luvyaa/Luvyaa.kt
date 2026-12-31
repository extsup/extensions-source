@file:Suppress("ktlint:standard:package-name")

package eu.kanade.tachiyomi.extension.id.Luvyaa

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import keiyoushi.annotation.Source
import keiyoushi.utils.parseAs
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Luvyaa rebuilt their site at v7.luvyaa.co (Astro, no longer WordPress /
 * MangaThemesia). Standalone source against their JSON API, ported from
 * branch `up` to the libVersion 1.4 HttpSource API used on this branch:
 *
 * - GET /api/v1/comics?search=<q>            catalog / search
 * - GET /api/v1/comics/<publicId>            detail
 * - GET /api/v1/comics/<id>/chapters?page=N  chapter list
 * - GET /api/v1/chapters/<id>/images         page list, image URLs in the
 *   `eu` field, XOR-obfuscated (see [decodeImageUrl])
 *
 * Image requests need a Referer of the reader page, otherwise Cloudflare
 * blocks them.
 */
@Source
abstract class Luvyaa : HttpSource() {

    override val supportsLatest = true

    private val apiHeaders: Headers
        get() = headersBuilder()
            .set("Accept", "application/json")
            .build()

    // ====================== Popular / Latest / Search ======================

    override fun popularMangaRequest(page: Int): Request = comicListRequest(page, sort = "popular")

    override fun popularMangaParse(response: Response): MangasPage = comicListParse(response)

    override fun latestUpdatesRequest(page: Int): Request = comicListRequest(page, sort = "latest")

    override fun latestUpdatesParse(response: Response): MangasPage = comicListParse(response)

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.value ?: "latest"
        val status = filters.filterIsInstance<StatusFilter>().firstOrNull()?.value.orEmpty()
        val type = filters.filterIsInstance<TypeFilter>().firstOrNull()?.value.orEmpty()
        return comicListRequest(page, query = query, sort = sort, status = status, type = type)
    }

    override fun searchMangaParse(response: Response): MangasPage = comicListParse(response)

    private fun comicListRequest(
        page: Int,
        query: String = "",
        sort: String = "latest",
        status: String = "",
        type: String = "",
    ): Request {
        val url = "$baseUrl/api/v1/comics".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("sort", sort)
            .apply {
                if (query.isNotEmpty()) addQueryParameter("search", query)
                if (status.isNotEmpty()) addQueryParameter("status", status)
                if (type.isNotEmpty()) addQueryParameter("type", type)
            }
            .build()
        return GET(url, apiHeaders)
    }

    private fun comicListParse(response: Response): MangasPage {
        val result = response.parseAs<ComicListDto>()
        val mangas = result.data.map(::mangaFromObject)
        // The API does not expose pagination metadata in the verified
        // response; a full page is assumed to have a next page.
        return MangasPage(mangas, mangas.size >= PAGE_SIZE)
    }

    private fun mangaFromObject(obj: ComicDto): SManga = SManga.create().apply {
        title = obj.title
        url = obj.publicId
        thumbnail_url = obj.coverPath?.let(::absoluteUrl)
        status = obj.status.toStatus()
        genre = obj.genres.map { it.name }.withTypeLast().joinToString()
    }

    // ====================== Details & Chapters ======================

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/komik/${manga.url}"

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/baca/${chapter.url}"

    override fun mangaDetailsRequest(manga: SManga): Request {
        if (manga.url.contains('/')) {
            throw Exception("Migrate dari $name ke $name (ekstensi yang sama)")
        }
        return GET("$baseUrl/api/v1/comics/${manga.url}", apiHeaders)
    }

    override fun mangaDetailsParse(response: Response): SManga {
        val obj = response.parseAs<ComicDetailDto>().data
        return SManga.create().apply {
            url = obj.publicId
            title = obj.title
            thumbnail_url = obj.coverPath?.let(::absoluteUrl)
            author = obj.author.orEmpty()
            artist = obj.artist.orEmpty()
            status = obj.status.toStatus()
            description = buildString {
                (obj.sinopsis ?: obj.description)?.takeIf { it.isNotBlank() }?.let { append(it) }
                if (obj.alternativeTitles.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append("Judul alternatif: ")
                    append(obj.alternativeTitles.joinToString())
                }
            }
            genre = obj.genres.map { it.name }.withTypeLast().joinToString()
        }
    }

    override fun chapterListRequest(manga: SManga): Request {
        if (manga.url.contains('/')) {
            throw Exception("Migrate dari $name ke $name (ekstensi yang sama)")
        }
        return GET("$baseUrl/api/v1/comics/${manga.url}/chapters?page=1", apiHeaders)
    }

    override fun chapterListParse(response: Response): List<SChapter> {
        val mangaId = response.request.url.pathSegments.let { it[it.size - 2] }
        val chapters = mutableListOf<SChapter>()
        val seen = mutableSetOf<String>()

        var result = response.parseAs<ChapterListDto>()
        var page = 1
        while (true) {
            val items = result.data.items.filter { seen.add(it.publicId) }
            if (items.isEmpty()) break
            chapters.addAll(items.map(::chapterFromObject))
            page++
            result = client.newCall(
                GET("$baseUrl/api/v1/comics/$mangaId/chapters?page=$page", apiHeaders),
            ).execute().parseAs<ChapterListDto>()
        }

        return chapters
    }

    private fun chapterFromObject(obj: ChapterDto): SChapter = SChapter.create().apply {
        val locked = obj.isPremium &&
            (obj.freeAt == null || parseDate(obj.freeAt) > System.currentTimeMillis())
        name = buildString {
            append("Chapter ")
            append(obj.chapterNumber.removeSuffix(".00").removeSuffix(".0"))
            obj.title?.takeIf { it.isNotBlank() }?.let { append(" - $it") }
            if (locked) append(" \uD83D\uDD12")
        }
        chapter_number = obj.chapterNumber.toFloatOrNull() ?: 0f
        url = obj.publicId
        date_upload = parseDate(obj.createdAt)
    }

    // ====================== Page List ======================

    override fun pageListRequest(chapter: SChapter): Request {
        if (chapter.url.contains('/')) {
            throw Exception("Migrate dari $name ke $name (ekstensi yang sama)")
        }
        return GET("$baseUrl/api/v1/chapters/${chapter.url}/images", apiHeaders)
    }

    override fun pageListParse(response: Response): List<Page> {
        val chapterId = response.request.url.pathSegments.let { it[it.size - 2] }
        val result = response.parseAs<PageListDto>()

        return result.data.images
            .sortedBy { it.pageNumber }
            .mapIndexed { index, image ->
                // TODO: chapters with an `sk` scramble key serve tile-scrambled
                // images; unscrambling (seed "<chapterId>:<page>:lv3k", grid
                // v1/v2/v3) is not implemented yet, so those pages will show
                // scrambled. Chapters without `sk` are unaffected.
                val path = image.eu?.let { decodeImageUrl(it, chapterId, image.pageNumber) }
                    ?: image.url
                    ?: throw Exception("URL gambar tidak ditemukan")
                Page(index, chapterId, absoluteUrl(path))
            }
    }

    override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException()

    override fun imageRequest(page: Page): Request {
        val imageHeaders = headersBuilder()
            .set("Referer", "$baseUrl/baca/${page.url}")
            .add("Sec-Fetch-Dest", "image")
            .add("Sec-Fetch-Mode", "no-cors")
            .add("Sec-Fetch-Site", "same-origin")
            .build()
        return GET(page.imageUrl!!, imageHeaders)
    }

    /**
     * `eu` is base64url of `0x01 || path || checksum`, XORed with a keystream
     * seeded by "<chapterPublicId>:<pageNumber>:lvu1" (FNV-1a 32 followed by a
     * splitmix-style generator), ported from the site's ReaderPages bundle.
     */
    private fun decodeImageUrl(eu: String, chapterId: String, pageNumber: Int): String? {
        val raw = decodeBase64Url(eu) ?: return null
        if (raw.size < 3) return null

        var state = FNV_OFFSET
        for (ch in "$chapterId:$pageNumber:lvu1") {
            state = state xor ch.code
            state *= FNV_PRIME
        }

        val decoded = ByteArray(raw.size)
        for (i in raw.indices) {
            state += SPLITMIX_INCREMENT
            var l = state
            l = (l xor (l ushr 16)) * 2246822507u.toInt()
            l = (l xor (l ushr 13)) * 3266489909u.toInt()
            l = l xor (l ushr 16)
            decoded[i] = (raw[i].toInt() xor (l and 0xFF)).toByte()
        }

        if (decoded[0] != 1.toByte()) return null
        var checksum = 167
        for (i in 0 until decoded.size - 1) {
            checksum = checksum xor (decoded[i].toInt() and 0xFF)
            checksum = ((checksum shl 3) or (checksum ushr 5)) and 0xFF
        }
        if (decoded.last().toInt() and 0xFF != checksum) return null

        return String(decoded, 1, decoded.size - 2, Charsets.UTF_8).takeIf { it.isNotEmpty() }
    }

    private fun decodeBase64Url(value: String): ByteArray? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        if (value.any { it !in alphabet }) return null
        val out = ByteArray(value.length * 3 / 4)
        var pos = 0
        var i = 0
        while (i < value.length) {
            val a = alphabet.indexOf(value[i])
            val b = if (i + 1 < value.length) alphabet.indexOf(value[i + 1]) else -1
            val c = if (i + 2 < value.length) alphabet.indexOf(value[i + 2]) else 0
            val d = if (i + 3 < value.length) alphabet.indexOf(value[i + 3]) else 0
            if (a < 0 || b < 0 || c < 0 || d < 0) return null
            val triple = (a shl 18) or (b shl 12) or (c shl 6) or d
            if (pos < out.size) out[pos++] = (triple ushr 16).toByte()
            if (pos < out.size) out[pos++] = (triple ushr 8).toByte()
            if (pos < out.size) out[pos++] = triple.toByte()
            i += 4
        }
        return out
    }

    private fun absoluteUrl(path: String): String = if (path.startsWith("http")) path else "$baseUrl$path"

    private fun String?.toStatus(): Int = when (this?.lowercase()) {
        "ongoing" -> SManga.ONGOING
        "completed", "tamat" -> SManga.COMPLETED
        "hiatus" -> SManga.ON_HIATUS
        "cancelled", "canceled", "dibatalkan", "dropped" -> SManga.CANCELLED
        else -> SManga.UNKNOWN
    }

    private fun parseDate(value: String?): Long {
        if (value.isNullOrBlank()) return 0L
        for (pattern in DATE_PATTERNS) {
            try {
                val format = SimpleDateFormat(pattern, Locale.US)
                format.timeZone = TimeZone.getTimeZone("UTC")
                return format.parse(value)?.time ?: continue
            } catch (_: Exception) {
                // try next pattern
            }
        }
        return 0L
    }

    // ====================== Filters ======================

    override fun getFilterList(): FilterList = FilterList(
        SortFilter(),
        StatusFilter(),
        TypeFilter(),
    )

    private class SortFilter :
        Filter.Select<String>(
            "Urutkan",
            arrayOf("Terbaru", "Terpopuler", "Rating Tertinggi", "Chapter Terbanyak", "Abjad (A-Z)"),
        ) {
        val value: String
            get() = arrayOf("latest", "popular", "rating", "chapters", "title")[state]
    }

    private class StatusFilter :
        Filter.Select<String>(
            "Status",
            arrayOf("Semua", "Ongoing", "Tamat", "Hiatus", "Dibatalkan"),
        ) {
        val value: String
            get() = arrayOf("", "ongoing", "completed", "hiatus", "cancelled")[state]
    }

    private class TypeFilter :
        Filter.Select<String>(
            "Tipe",
            arrayOf("Semua", "Manhwa", "Manga", "Manhua"),
        ) {
        val value: String
            get() = arrayOf("", "manhwa", "manga", "manhua")[state]
    }

    // The API mixes the comic type (Manhwa/Manhua/...) into the genre list;
    // keep it, but move it to the end.
    private fun List<String>.withTypeLast(): List<String> {
        val types = setOf("manhwa", "manhua", "manga", "comic", "webtoon", "novel")
        return sortedBy { if (it.trim().lowercase() in types) 1 else 0 }
    }

    companion object {
        private const val PAGE_SIZE = 24
        private const val FNV_OFFSET = -2128831035 // 2166136261u
        private const val FNV_PRIME = 16777619
        private const val SPLITMIX_INCREMENT = -1640531527 // 2654435769u
        private val DATE_PATTERNS = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
        )
    }
}
