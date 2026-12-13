package eu.kanade.tachiyomi.extension.id.shinigamibeta

import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import rx.Observable

@Source
abstract class ShinigamiBeta :
    HttpSource(),
    ConfigurableSource {

    private val apiUrl = "https://api.shinigami.io"

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    private val resizeUrl: String
        get() = preferences.getString("pref_resize_url", "")!!

    override val client = network.client.newBuilder()
        .rateLimit(3)
        .build()

    private val apiHeaders: Headers
        get() = headersBuilder()
            .add("Accept", "application/json")
            .add("DNT", "1")
            .add("Sec-GPC", "1")
            .build()

    // ============================== Popular ===============================

    private fun mangaListRequest(page: Int, sort: String) = GET(
        "$apiUrl/v1/manga/list".toHttpUrl().newBuilder()
            .addQueryParameter("offset", ((page - 1) * 30).toString())
            .addQueryParameter("limit", "30")
            .addQueryParameter("sort", sort)
            .build(),
        apiHeaders,
    )

    override fun popularMangaRequest(page: Int) = mangaListRequest(page, "popularity")

    override fun latestUpdatesRequest(page: Int) = mangaListRequest(page, "latest")

    override fun popularMangaParse(response: Response): MangasPage {
        val root = response.parseAs<JsonObject>()
        val meta = root["meta"]?.jsonObject
        val rawData = root["data"]!!.jsonArray
        val bw = blackWhiteIds()
        val mangas = rawData.mapNotNull { el ->
            val obj = el.jsonObject
            val taxonomy = obj["taxonomy"]?.jsonObject
            val genres = taxonomy?.get("Genre")?.jsonArray
                ?.map { it.jsonObject["slug"]!!.jsonPrimitive.content.lowercase() }
                ?: emptyList()
            val formats = taxonomy?.get("Format")?.jsonArray
                ?.map { it.jsonObject["slug"]!!.jsonPrimitive.content.lowercase() }
                ?: emptyList()
            val subformats = taxonomy?.get("Subformat")?.jsonArray
                ?.map { it.jsonObject["slug"]!!.jsonPrimitive.content.lowercase() }
                ?: emptyList()
            if ((genres + formats + subformats).any { it in BLACKLISTED_GENRES }) return@mapNotNull null
            if (obj["manga_id"]!!.jsonPrimitive.content in bw) return@mapNotNull null
            SManga.create().apply {
                title = obj["title"]?.jsonPrimitive?.content ?: obj["manga_id"]!!.jsonPrimitive.content
                thumbnail_url = obj["cover_image_url"]?.jsonPrimitive?.content
                url = obj["manga_id"]!!.jsonPrimitive.content
            }
        }
        val hasNext = meta?.get("has_next")?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
        return MangasPage(mangas, hasNext)
    }

    // ============================== Black & White filter ==============================

    private val bwLock = Any()

    @Volatile private var bwIds: Set<String>? = null

    @Volatile private var bwLoadedAt = 0L

    private fun blackWhiteIds(): Set<String> {
        val now = System.currentTimeMillis()
        if (bwIds == null) {
            bwIds = preferences.getStringSet(PREF_BW_IDS, null)?.toSet()
            bwLoadedAt = preferences.getLong(PREF_BW_TIME, 0L)
        }
        bwIds?.let { if (now - bwLoadedAt < BW_TTL_MS) return it }
        synchronized(bwLock) {
            bwIds?.let { if (now - bwLoadedAt < BW_TTL_MS) return it }
            val ids = mutableSetOf<String>()
            var offset = 0
            var ok = true
            try {
                while (offset < 5000) {
                    val url = "$apiUrl/v1/manga/list".toHttpUrl().newBuilder()
                        .addQueryParameter("offset", offset.toString())
                        .addQueryParameter("limit", "100")
                        .addQueryParameter("subformat", "black-white")
                        .build()
                    val root = client.newCall(GET(url, apiHeaders)).execute()
                        .use { it.parseAs<JsonObject>() }
                    val data = root["data"]?.jsonArray ?: break
                    if (data.isEmpty()) break
                    data.forEach { el ->
                        el.jsonObject["manga_id"]?.jsonPrimitive?.content?.let(ids::add)
                    }
                    val hasNext = root["meta"]?.jsonObject?.get("has_next")
                        ?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                    if (!hasNext) break
                    offset += data.size
                }
            } catch (_: Exception) {
                ok = false
            }
            if (ok) {
                bwIds = ids
                bwLoadedAt = now
                preferences.edit()
                    .putStringSet(PREF_BW_IDS, ids)
                    .putLong(PREF_BW_TIME, now)
                    .apply()
            } else {
                if (bwIds == null) bwIds = ids
                bwLoadedAt = now - BW_TTL_MS + BW_RETRY_MS
            }
            return bwIds ?: ids
        }
    }

    override fun latestUpdatesParse(response: Response) = popularMangaParse(response)

    // ============================== Search ================================

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val url = "$apiUrl/v1/manga/list".toHttpUrl().newBuilder()
            .addQueryParameter("offset", ((page - 1) * 30).toString())
            .addQueryParameter("limit", "30")
        if (query.isNotEmpty()) url.addQueryParameter("q", query)
        return GET(url.build(), apiHeaders)
    }

    override fun searchMangaParse(response: Response) = popularMangaParse(response)

    override fun fetchSearchManga(page: Int, query: String, filters: FilterList): Observable<MangasPage> {
        if (query.startsWith("https://")) {
            val url = query.toHttpUrlOrNull()
            if (url != null && url.host == baseUrl.toHttpUrl().host) {
                val mangaId = url.pathSegments.lastOrNull()
                if (!mangaId.isNullOrBlank()) {
                    val manga = SManga.create().apply {
                        this.url = mangaId
                        initialized = false
                    }
                    return fetchMangaDetails(manga)
                        .map { MangasPage(listOf(it.apply { this.url = mangaId }), false) }
                }
                throw Exception("Unsupported url")
            }
        }
        return super.fetchSearchManga(page, query, filters)
    }

    override fun getFilterList() = FilterList()

    // ============================== Details ===============================

    override fun getMangaUrl(manga: SManga) = "$baseUrl/series/${manga.url}"

    override fun mangaDetailsRequest(manga: SManga): Request {
        if (manga.url.startsWith("/series/")) throw Exception("Migrate dari $name ke $name (ekstensi yang sama)")
        return GET("$apiUrl/v1/manga/detail/${manga.url}", apiHeaders)
    }

    override fun mangaDetailsParse(response: Response): SManga {
        val dto = response.parseAs<JsonObject>()["data"]!!.jsonObject
        val taxonomy = dto["taxonomy"]?.jsonObject ?: JsonObject(emptyMap())

        fun taxNames(key: String) = taxonomy[key]?.jsonArray
            ?.joinToString { it.jsonObject["name"]!!.jsonPrimitive.content }
            .orEmpty()

        return SManga.create().apply {
            title = dto["title"]?.jsonPrimitive?.content.orEmpty()
            thumbnail_url = dto["cover_image_url"]?.jsonPrimitive?.content
            author = taxNames("Author")
            artist = taxNames("Artist")
            status = when (dto["status"]?.jsonPrimitive?.intOrNull) {
                1 -> SManga.ONGOING
                2 -> SManga.COMPLETED
                3 -> SManga.ON_HIATUS
                else -> SManga.UNKNOWN
            }
            val altTitle = dto["alternative_title"]?.jsonPrimitive?.content
            description = buildString {
                append(
                    dto["description"]?.jsonPrimitive?.content
                        ?.replace("&#x20;", "")
                        ?.replace(descCleanStars, "")
                        ?.replace(descCleanTags, "$1")
                        ?.replace(descCleanNewlines, "\n")
                        ?.trim()
                        .orEmpty(),
                )
                if (!altTitle.isNullOrBlank()) append("\n\nAlt title: $altTitle")
            }
            genre = listOf(taxNames("Genre"), taxNames("Format"))
                .filter { it.isNotBlank() }
                .joinToString()
        }
    }

    // ============================== Chapters ==============================

    override fun fetchChapterList(manga: SManga): Observable<List<SChapter>> = Observable.fromCallable {
        if (manga.url.startsWith("/series/")) throw Exception("Migrate dari $name ke $name (ekstensi yang sama)")

        val chapters = mutableListOf<SChapter>()
        var cursor: String? = null
        val seenCursors = mutableSetOf<String>()

        while (true) {
            val url = "$apiUrl/v1/chapter/${manga.url}/list".toHttpUrl().newBuilder()
                .addQueryParameter("limit", "100")
                .apply { cursor?.let { addQueryParameter("cursor", it) } }
                .build()

            val root = client.newCall(GET(url, apiHeaders)).execute().use { it.parseAs<JsonObject>() }
            chapters += root["data"]!!.jsonArray.map { chapterFromJson(it.jsonObject) }

            val meta = root["meta"]?.jsonObject
            val hasNext = meta?.get("has_next")?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
            cursor = meta?.get("next_cursor")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

            if (!hasNext || cursor == null || !seenCursors.add(cursor)) break
        }

        chapters
    }

    override fun chapterListRequest(manga: SManga) = GET("$apiUrl/v1/chapter/${manga.url}/list", apiHeaders)

    override fun chapterListParse(response: Response): List<SChapter> = response.parseAs<JsonObject>()["data"]!!.jsonArray.map { chapterFromJson(it.jsonObject) }

    private val dateFormat = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.ENGLISH)
        .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }

    private fun chapterFromJson(obj: JsonObject): SChapter = SChapter.create().apply {
        date_upload = try {
            synchronized(dateFormat) { dateFormat.parse(obj["release_date"]?.jsonPrimitive?.content ?: "") }?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
        val num = obj["chapter_number"]?.jsonPrimitive?.doubleOrNull
            ?.toString()?.removeSuffix(".0") ?: ""
        val title = obj["chapter_title"]?.jsonPrimitive?.content
        name = "Chapter $num${if (!title.isNullOrBlank()) " $title" else ""}".trim()
        url = obj["chapter_id"]!!.jsonPrimitive.content
    }

    // ============================== Pages =================================

    override fun getChapterUrl(chapter: SChapter) = "https://s1.shinigami.mx/chapter/${chapter.url}#mode=strip"

    override fun pageListRequest(chapter: SChapter): Request {
        if (chapter.url.startsWith("/series/")) throw Exception("Migrate dari $name ke $name (ekstensi yang sama)")
        return GET("$apiUrl/v1/chapter/detail/${chapter.url}", apiHeaders)
    }

    override fun pageListParse(response: Response): List<Page> {
        val data = response.parseAs<JsonObject>()["data"]!!.jsonObject
        val baseImgUrl = data["base_url"]!!.jsonPrimitive.content
        val chapter = data["chapter"]!!.jsonObject
        val path = chapter["path"]!!.jsonPrimitive.content
        return chapter["data"]!!.jsonArray
            .map { it.jsonPrimitive.content }
            .filter { (it.split("-").firstOrNull()?.toIntOrNull() ?: 0) !in 90..999 }
            .mapIndexed { index, imageName ->
                val originalUrl = "$baseImgUrl$path$imageName"
                Page(index, imageUrl = resizeUrl.takeIf { it.isNotBlank() }?.let { "$it$originalUrl" } ?: originalUrl)
            }
    }

    override fun imageUrlParse(response: Response) = ""

    override fun imageRequest(page: Page) = GET(
        page.imageUrl!!,
        headersBuilder()
            .add("Accept", "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8")
            .add("DNT", "1")
            .add("Referer", "$baseUrl/")
            .add("Sec-GPC", "1")
            .build(),
    )

    // ============================== Preferences ===========================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = "pref_resize_url"
            title = "URL Resize"
            summary = "URL Resize. Kosongkan untuk nonaktifkan."
            dialogTitle = "Masukkan prefix URL resize"
            dialogMessage = "Contoh: https://resize.example.com?url="
        }.also(screen::addPreference)
    }

    companion object {
        private const val PREF_BW_IDS = "pref_bw_ids"
        private const val PREF_BW_TIME = "pref_bw_time"
        private const val BW_TTL_MS = 7 * 24 * 60 * 60 * 1000L
        private const val BW_RETRY_MS = 10 * 60 * 1000L

        private val descCleanStars = Regex("""[\\*]+""")
        private val descCleanTags = Regex("<([^>]+)>")
        private val descCleanNewlines = Regex("""\n{2,}""")

        private val BLACKLISTED_GENRES = setOf(
            "josei-genre",
            "smut",
            "gender-bender",
            "boys-love",
            "bl",
            "yaoi",
            "yuri",
            "girls-love",
            "shounen-ai",
            "shoujo-ai",
            "shoujo",
            "sports",
            "black-white",
        )
    }
}
