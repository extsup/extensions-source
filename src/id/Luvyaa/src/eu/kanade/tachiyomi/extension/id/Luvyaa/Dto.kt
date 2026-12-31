@file:Suppress("ktlint:standard:package-name")

package eu.kanade.tachiyomi.extension.id.Luvyaa

import kotlinx.serialization.Serializable

@Serializable
class ComicListDto(
    val data: List<ComicDto> = emptyList(),
)

@Serializable
class ComicDto(
    val publicId: String,
    val title: String = "",
    val type: String? = null,
    val status: String? = null,
    val coverPath: String? = null,
    val ratingAvg: String? = null,
    val ratingCount: Int? = null,
    val chapterCount: Int? = null,
    val viewCount: Long? = null,
    val isProject: Boolean = false,
    val isNsfw: Boolean = false,
    val updatedAt: String? = null,
    val genres: List<GenreDto> = emptyList(),
)

@Serializable
class GenreDto(
    val id: Int? = null,
    val name: String = "",
    val slug: String = "",
)

@Serializable
class ComicDetailDto(
    val data: ComicDetailDataDto,
)

@Serializable
class ComicDetailDataDto(
    val publicId: String,
    val title: String = "",
    val alternativeTitles: List<String> = emptyList(),
    val sinopsis: String? = null,
    val description: String? = null,
    val type: String? = null,
    val status: String? = null,
    val coverPath: String? = null,
    val author: String? = null,
    val artist: String? = null,
    val ratingAvg: String? = null,
    val ratingCount: Int? = null,
    val chapterCount: Int? = null,
    val viewCount: Long? = null,
    val isNsfw: Boolean = false,
    val genres: List<GenreDto> = emptyList(),
)

@Serializable
class ChapterListDto(
    val data: ChapterListDataDto,
)

@Serializable
class ChapterListDataDto(
    val items: List<ChapterDto> = emptyList(),
)

@Serializable
class ChapterDto(
    val publicId: String,
    val chapterNumber: String = "0",
    val title: String? = null,
    val isPremium: Boolean = false,
    val coinPrice: Int? = null,
    val freeAt: String? = null,
    val imageCount: Int? = null,
    val createdAt: String? = null,
)

@Serializable
class PageListDto(
    val data: PageListDataDto,
)

@Serializable
class PageListDataDto(
    val chapterPublicId: String,
    val images: List<ImageDto> = emptyList(),
)

@Serializable
class ImageDto(
    val pageNumber: Int,
    val width: Int? = null,
    val height: Int? = null,
    val eu: String? = null,
    val url: String? = null,
    // Scramble key, present on some chapters. Decoding the grid (seed
    // "<chapterId>:<page>:lv3k", v1/v2/v3 tile permutation) is not yet
    // implemented; see TODO in Luvyaa.getPageList.
    val sk: String? = null,
)
