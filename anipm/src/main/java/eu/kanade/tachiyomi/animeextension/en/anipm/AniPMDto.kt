package eu.kanade.tachiyomi.animeextension.en.anipm

import kotlinx.serialization.Serializable

@Serializable
data class PagedListDto(
    val items: List<AnimeItemDto> = emptyList(),
    val hasNextPage: Boolean = false,
)

@Serializable
data class SearchResponseDto(
    val items: List<AnimeItemDto> = emptyList(),
)

@Serializable
data class AnimeItemDto(
    val id: Long = 0,
    val source: String = "settlar",
    val anilistId: String? = null,
    val title: String = "",
    val poster: String? = null,
    val synopsis: String? = null,
    val genres: List<String> = emptyList(),
    val studios: List<String> = emptyList(),
    val status: String? = null,
    val episodes: List<EpisodeDto> = emptyList(),
)

@Serializable
data class EpisodeDto(
    val number: Float = 0f,
    val title: String? = null,
    val aired: String? = null,
    val sub: Boolean = false,
    val dub: Boolean = false,
)

@Serializable
data class PlaybackBootstrapDto(
    val settlarSelection: String? = null,
    val availability: AvailabilityDto? = null,
    val anipmPackages: AnipmPackagesDto? = null,
    val core: AnimeItemDto? = null,
)

@Serializable
data class AvailabilityDto(
    val sub: Boolean = false,
    val dub: Boolean = false,
)

@Serializable
data class AnipmPackagesDto(
    val episodes: Map<String, PackageEpDto> = emptyMap(),
)

@Serializable
data class PackageEpDto(
    val sub: Boolean = false,
    val dub: Boolean = false,
    val subhard: Boolean = false,
    val dubhard: Boolean = false,
)

@Serializable
data class SettlarSessionDto(
    val embedUrl: String? = null,
    val provider: String? = null,
)

@Serializable
data class SettlarStreamDto(
    val source: String? = null,
    val subtitles: List<SettlarSubtitleDto> = emptyList(),
)

@Serializable
data class SettlarSubtitleDto(
    val label: String? = null,
    val url: String? = null,
)

@Serializable
data class BetaServerDto(
    val available: Boolean = false,
    val origin: String? = null,
    val path: String? = null,
    val episodes: List<Int> = emptyList(),
)

@Serializable
data class FacetsDto(
    val genres: List<FacetItemDto> = emptyList(),
    val studios: List<FacetItemDto> = emptyList(),
    val tags: List<FacetItemDto> = emptyList(),
    val dubLanguages: List<FacetItemDto> = emptyList(),
)

@Serializable
data class FacetItemDto(
    val name: String = "",
    val count: Int = 0,
)
