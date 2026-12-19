package eu.kanade.tachiyomi.animeextension.en.anipm

import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.AnimeSourceFactory

class AniPMFactory : AnimeSourceFactory {
    override fun createSources(): List<AnimeSource> = listOf(
        AniPM(),
        ReAnime(),
    )
}
