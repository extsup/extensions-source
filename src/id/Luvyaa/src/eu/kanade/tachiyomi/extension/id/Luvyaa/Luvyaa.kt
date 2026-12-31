@file:Suppress("ktlint:standard:package-name")

package eu.kanade.tachiyomi.extension.id.Luvyaa

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.comicTypeLanguage
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.tryParse
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Luvyaa rebuilt their site at v7.luvyaa.co (Astro, no longer WordPress /
 * MangaThemesia). This is a standalone source against their JSON API:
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
abstract class Luvyaa : KeiSource() {

    private val apiHeaders: Headers
        get() = headersBuilder()
            .set("Accept", "application/json")
            .build()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(3)

    // ====================== Popular / Latest / Search ======================

    override suspend fun getPopularMangaList(page: Int): MangasPage = getComicList(page, sort = "popular")

    override suspend fun getLatestMangaList(page: Int): MangasPage = getComicList(page, sort = "latest")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val sort = filters.firstInstanceOrNull<SortFilter>()?.value ?: "latest"
        val status = filters.firstInstanceOrNull<StatusFilter>()?.value.orEmpty()
        val type = filters.firstInstanceOrNull<TypeFilter>()?.value.orEmpty()
        return getComicList(page, query = query, sort = sort, status = status, type = type)
    }

    private suspend fun getComicList(
        page: Int,
        query: String = "",
        sort: String = "latest",
        status: String = "",
        type: String = "",
    ): MangasPage {
        val url = "$baseUrl/api/v1/comics".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("sort", sort)
            .apply {
                if (query.isNotEmpty()) addQueryParameter("search", query)
                if (status.isNotEmpty()) addQueryParameter("status", status)
                if (type.isNotEmpty()) addQueryParameter("type", type)
            }
            .build()

        val result = client.get(url, apiHeaders, Fetch.XHR).parseAs<ComicListDto>()
        val mangas = result.data.map(::mangaFromObject)
        // The API does not expose pagination metadata in the verified
        // response; a full page is assumed to have a next page.
        return MangasPage(mangas, mangas.size >= PAGE_SIZE)
    }

    private fun mangaFromObject(obj: ComicDto): SManga = SManga.create().apply {
        title = obj.title
        url = obj.publicId
        thumbnailUrl = obj.coverPath?.let(::absoluteUrl)
        status = obj.status.toStatus()
        genres = obj.genres.map { it.name }.withTypeLast()
        originalLanguage = comicTypeLanguage(obj.type)
    }

    // ====================== Details & Chapters ======================

    override fun getMangaUrl(manga: SManga): String = "$baseUrl/komik/${manga.url}"

    override fun getChapterUrl(chapter: SChapter): String = "$baseUrl/baca/${chapter.url}"

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val host = url.host
        if (host != "luvyaa.co" && !host.endsWith(".luvyaa.co")) return null
        if (url.pathSegments.firstOrNull() != "komik") return null
        val id = url.pathSegments.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null

        val manga = SManga.create().apply { this.url = id }
        return getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga()
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (manga.url.contains('/')) {
            throw Exception("Migrate dari $name ke $name (ekstensi yang sama)")
        }
        return SMangaUpdate(
            manga = { if (fetchDetails) fetchMangaDetails(manga) else manga },
            chapters = { if (fetchChapters) fetchChapterList(manga) else chapters },
        )
    }

    private suspend fun fetchMangaDetails(manga: SManga): SManga {
        val result = client.get("$baseUrl/api/v1/comics/${manga.url}", apiHeaders, Fetch.XHR)
            .parseAs<ComicDetailDto>()
        val obj = result.data

        return manga.apply {
            obj.title.takeIf { it.isNotBlank() }?.let { title = it }
            obj.coverPath?.let { thumbnailUrl = absoluteUrl(it) }
            author = obj.author.orEmpty()
            artist = obj.artist.orEmpty()
            status = obj.status.toStatus()
            altTitles = obj.alternativeTitles
            rating = SManga.Rating.of(
                obj.ratingAvg?.toDoubleOrNull()?.takeIf { it > 0 }
                    ?.let { String.format(Locale.US, "%.1f", it).toDouble() },
                max = 10,
                votes = obj.ratingCount?.takeIf { it > 0 },
            )
            description = MarkdownDescription.Builder()
                .description(obj.sinopsis ?: obj.description)
                .build()
            stats = SManga.Stats(views = obj.viewCount)
            genres = obj.genres.map { it.name }.withTypeLast()
            originalLanguage = comicTypeLanguage(obj.type)
        }
    }

    private suspend fun fetchChapterList(manga: SManga): List<SChapter> {
        val chapters = mutableListOf<SChapter>()
        val seen = mutableSetOf<String>()
        var page = 1

        while (true) {
            val result = client.get(
                "$baseUrl/api/v1/comics/${manga.url}/chapters?page=$page",
                apiHeaders,
                Fetch.XHR,
            ).parseAs<ChapterListDto>()

            val items = result.data.items.filter { seen.add(it.publicId) }
            if (items.isEmpty()) break
            chapters.addAll(items.map(::chapterFromObject))
            page++
        }

        return chapters
    }

    private fun chapterFromObject(obj: ChapterDto): SChapter = SChapter.create().apply {
        val number = obj.chapterNumber.toFloatOrNull() ?: 0f
        val locked = obj.isPremium &&
            (obj.freeAt == null || Instant.tryParse(obj.freeAt) > Clock.System.now().toEpochMilliseconds())
        name = buildString {
            append("Chapter ")
            append(obj.chapterNumber.removeSuffix(".00").removeSuffix(".0"))
            obj.title?.takeIf { it.isNotBlank() }?.let { append(" - $it") }
            if (locked) append(" \uD83D\uDD12")
        }
        this.number = number
        url = obj.publicId
        dateUpload = Instant.tryParse(obj.createdAt)
        if (locked) contentAccess = SChapter.ContentAccess.Locked
    }

    // ====================== Page List ======================

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        if (chapter.url.contains('/')) {
            throw Exception("Migrate dari $name ke $name (ekstensi yang sama)")
        }

        val result = client.get("$baseUrl/api/v1/chapters/${chapter.url}/images", apiHeaders, Fetch.XHR)
            .parseAs<PageListDto>()

        return result.data.images
            .sortedBy { it.pageNumber }
            .mapIndexed { index, image ->
                // TODO: chapters with an `sk` scramble key serve tile-scrambled
                // images; unscrambling (seed "<chapterId>:<page>:lv3k", grid
                // v1/v2/v3) is not implemented yet, so those pages will show
                // scrambled. Chapters without `sk` are unaffected.
                val path = image.eu?.let { decodeImageUrl(it, chapter.url, image.pageNumber) }
                    ?: image.url
                    ?: throw Exception("URL gambar tidak ditemukan")
                Page(index, url = chapter.url, imageUrl = absoluteUrl(path))
            }
    }

    override fun getImageRequest(page: Page): Request {
        val imageHeaders = headersBuilder()
            .set("Referer", "$baseUrl/baca/${page.url}")
            .add("Sec-Fetch-Dest", "image")
            .add("Sec-Fetch-Mode", "no-cors")
            .add("Sec-Fetch-Site", "same-origin")
            .build()

        return Request.Builder()
            .url(page.imageUrl!!)
            .headers(imageHeaders)
            .get()
            .build()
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

    private fun String?.toStatus(): SManga.Status = when (this?.lowercase()) {
        "ongoing" -> SManga.Status.ONGOING
        "completed", "tamat" -> SManga.Status.COMPLETED
        "hiatus" -> SManga.Status.ON_HIATUS
        "cancelled", "canceled", "dibatalkan", "dropped" -> SManga.Status.CANCELLED
        else -> SManga.Status.UNKNOWN
    }

    // ====================== Filters ======================

    override fun getFilterList(data: kotlinx.serialization.json.JsonElement?): FilterList = FilterList(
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
    }
}
