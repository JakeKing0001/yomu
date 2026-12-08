package yomu.search

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.extension.ExtensionManager
import mihon.domain.extension.model.ContentWarning
import yomu.reader.YomuPreferences

/** Keeps hentai and adult-only sources out of searches and listings unless the reader turns them on. */
@Inject
@SingleIn(AppScope::class)
class AdultFilter(
    private val preferences: YomuPreferences,
    private val extensionManager: ExtensionManager,
    private val searchPack: SearchPack,
) {

    val isHiding: Boolean get() = !preferences.showAdult.get()

    /** Sources of extensions marked adult-only, installed or kept for searching. */
    suspend fun adultSources(): Set<Long> {
        if (!isHiding) return emptySet()
        val installed = extensionManager.getLoadedExtensions()
            .filter { it.contentWarning == ContentWarning.NSFW }
            .flatMap { extension -> extension.sources.map { it.id } }
        val packed = searchPack.entries().filter(PackEntry::isAdult).flatMap { entry -> entry.sources.map { it.id } }
        return (installed + packed).toHashSet()
    }

    fun hides(title: String, genre: List<String>?): Boolean {
        return isHiding && isAdult(title, genre?.joinToString(", "))
    }

    companion object {
        private val ADULT_GENRE =
            Regex("""\b(hentai|adult|smut|erotica|pornographic|18\+|r-18)""", RegexOption.IGNORE_CASE)
        private val ADULT_TITLE = Regex("""\b(hentai|porn[oa]?|xxx|r-?18|nsfw)\b|\(18\+\)""", RegexOption.IGNORE_CASE)

        fun isAdultGenre(genre: String?): Boolean = genre != null && ADULT_GENRE.containsMatchIn(genre)

        fun isAdult(title: String, genre: String?): Boolean = isAdultGenre(genre) || ADULT_TITLE.containsMatchIn(title)
    }
}
