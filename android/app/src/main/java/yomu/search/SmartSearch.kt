package yomu.search

import androidx.compose.runtime.Immutable
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import mihon.domain.manga.model.toDomainManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import yomu.reader.YomuPreferences
import yomu.web.WebSource
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.floor
import kotlin.time.Duration.Companion.seconds

enum class SmartStep { Idle, Titles, Italian, PreparingOthers, OtherLanguages, Everywhere, Web, Done }

@Immutable
data class SearchHit(
    val source: CatalogueSource,
    val manga: List<Manga>,
    val isStrong: Boolean,
    val tier: Int,
    /** How many chapters the best match has there; null when they're only counted once it's opened. */
    val chapters: Int? = null,
)

@Immutable
data class SmartSearchState(
    val query: String? = null,
    val alternatives: List<String> = emptyList(),
    val step: SmartStep = SmartStep.Idle,
    val done: Int = 0,
    val total: Int = 0,
    val hits: List<SearchHit> = emptyList(),
    val packMissing: Boolean = false,
    val facts: SeriesFacts? = null,
    val italianOnly: Boolean = false,
) {
    val showWebFallback: Boolean get() = step == SmartStep.Done && hits.none(SearchHit::isStrong)
}

/**
 * Searches Italian sources first and other languages only when the series or its chapters aren't
 * there. Sources that fail, time out or list a series without chapters are left out.
 */
@Inject
class SmartSearch(
    private val sourceManager: SourceManager,
    private val searchPack: SearchPack,
    private val titleExpander: TitleExpander,
    private val networkToLocalManga: NetworkToLocalManga,
    private val webSource: WebSource,
    private val adultFilter: AdultFilter,
    private val gemini: GeminiSearch,
    preferences: YomuPreferences,
) {

    private val health = SourceHealth(preferences.sourceHealth)

    /** The first source that really has the series with chapters, for replacing one that's gone. */
    suspend fun firstMatch(query: String): SearchHit? {
        var state = SmartSearchState()
        run(query, stopAtFirst = true, everywhere = false) { change -> state = change(state) }
        return state.hits.firstOrNull(SearchHit::isStrong)
    }

    /** The sources with the series in Italian, or in other languages when no Italian one has it. */
    suspend fun nearestMatches(query: String): List<SearchHit> {
        var state = SmartSearchState()
        run(query, everywhere = false) { change -> state = change(state) }
        return state.hits.filter(SearchHit::isStrong)
    }

    /** Every source found with the series and its chapters, in the order a reader would want them. */
    suspend fun allMatches(query: String): List<SearchHit> {
        var state = SmartSearchState()
        run(query, everywhere = true) { change -> state = change(state) }
        return state.hits.filter(SearchHit::isStrong)
    }

    /**
     * [italianOnly] leaves other languages out. [alwaysWeb] also looks on the web and Telegram when sources
     * have the series, which with a Gemini key finds the pages search engines hide from apps.
     */
    suspend fun run(
        query: String,
        stopAtFirst: Boolean = false,
        everywhere: Boolean = true,
        italianOnly: Boolean = false,
        alwaysWeb: Boolean = false,
        update: ((SmartSearchState) -> SmartSearchState) -> Unit,
    ) {
        update {
            SmartSearchState(
                query = query,
                step = SmartStep.Titles,
                packMissing = searchPack.entries().isEmpty(),
                italianOnly = italianOnly,
            )
        }
        val expansion = titleExpander.expand(query)
        val titles = expansion.titles
        update {
            it.copy(alternatives = titles.filter { it != query }, facts = expansion.facts, step = SmartStep.Italian)
        }
        coroutineScope {
            // AniList has no count for a series still running; Wikipedia and the publishers do.
            val known = expansion.facts
            if (known != null && known.chapters == null && gemini.isAvailable && !stopAtFirst) {
                launch {
                    gemini.facts(known.title)?.let { found ->
                        val merged = known.copy(chapters = found.chapters, volumes = known.volumes ?: found.volumes)
                        update { it.copy(facts = merged) }
                    }
                }
            }
            searchSources(titles, expansion.facts, stopAtFirst, everywhere, italianOnly, alwaysWeb, update)
        }
    }

    private suspend fun searchSources(
        titles: List<String>,
        facts: SeriesFacts?,
        stopAtFirst: Boolean,
        everywhere: Boolean,
        italianOnly: Boolean,
        alwaysWeb: Boolean,
        update: ((SmartSearchState) -> SmartSearchState) -> Unit,
    ) {
        val adult = adultFilter.adultSources()
        val installed = sourceManager.getOnlineSources().filterIsInstance<CatalogueSource>()
            .filter { it.id !in adult }
        val packEntries = searchPack.entries().filter { entry -> entry.sources.none { it.id in adult } }
        val italian = (
            installed.filter { it.lang == ITALIAN } +
                searchPack.load(packEntries.filter { entry -> entry.sources.any { it.lang == ITALIAN } })
                    .filter { it.lang == ITALIAN }
            ).distinctBy(CatalogueSource::id)
            // Mangaworld has the most Italian scans, so it's asked first.
            .sortedBy { !isMangaworld(it) }
        val loadOthers = suspend {
            (
                installed.filter { it.lang in OTHER_LANGUAGES } +
                    searchPack.load(packEntries.filter { entry -> entry.sources.any { it.lang in OTHER_LANGUAGES } })
                        .filter { it.lang in OTHER_LANGUAGES }
                )
                .distinctBy(CatalogueSource::id)
                .sortedBy { OTHER_LANGUAGES.indexOf(it.lang) }
        }
        val webSearch = suspend {
            val filters = FilterList(WebSource.ItalianOnly(italianOnly))
            search(webSource, listOf(webQuery(titles, facts)), tier = 3, filters = filters)?.let { hit ->
                update { state -> state.copy(hits = (state.hits + hit).sortedWith(HIT_ORDER)) }
            }
        }

        // A reader waits for the results, so every language and the web are searched at once.
        if (alwaysWeb && everywhere && !stopAtFirst) {
            update { it.copy(step = SmartStep.Everywhere, done = 0, total = 0) }
            coroutineScope {
                launch { webSearch() }
                launch { searchTier(italian, titles.take(ITALIAN_TITLES), tier = 1, update = update, add = true) }
                if (!italianOnly) {
                    launch {
                        searchTier(
                            loadOthers(),
                            titles.take(OTHER_TITLES),
                            tier = 2,
                            stopAfter = ENOUGH_ELSEWHERE,
                            update = update,
                            add = true,
                        )
                    }
                }
            }
            update { it.copy(step = SmartStep.Done) }
            return
        }

        val firstOnly = if (stopAtFirst) 1 else null
        val inItalian =
            searchTier(italian, titles.take(ITALIAN_TITLES), tier = 1, stopAfter = firstOnly, update = update).size
        if (inItalian > 0 && !everywhere) {
            update { it.copy(step = SmartStep.Done) }
            return
        }
        if (italianOnly) {
            if (inItalian == 0) {
                update { it.copy(step = SmartStep.Web, done = 0, total = 1) }
                webSearch()
            }
            update { it.copy(step = SmartStep.Done) }
            return
        }

        update { it.copy(step = SmartStep.PreparingOthers) }
        val others = loadOthers()
        update { it.copy(step = SmartStep.OtherLanguages) }
        coroutineScope {
            // The web takes longest, so it starts now and is only shown if no extension has the series.
            val fromWeb = if (inItalian == 0) async { webSearch() } else null
            val elsewhere = searchTier(
                others,
                titles.take(OTHER_TITLES),
                tier = 2,
                stopAfter = firstOnly ?: ENOUGH_ELSEWHERE,
                update = update,
            ).size
            if (fromWeb != null && elsewhere == 0) {
                update { it.copy(step = SmartStep.Web, done = 0, total = 1) }
                fromWeb.await()
            } else {
                fromWeb?.cancel()
            }
        }
        update { it.copy(step = SmartStep.Done) }
    }

    /** The series' best known name first, which the web searches for, then the others pages may use. */
    private fun webQuery(titles: List<String>, facts: SeriesFacts?): String {
        return (listOfNotNull(facts?.title) + titles.drop(1) + titles.take(1))
            .distinctBy(TitleMatch::normalize)
            .joinToString(WebSource.ALTERNATIVES)
    }

    private suspend fun searchTier(
        sources: List<CatalogueSource>,
        titles: List<String>,
        tier: Int,
        stopAfter: Int? = null,
        update: ((SmartSearchState) -> SmartSearchState) -> Unit,
        add: Boolean = false,
    ): List<SearchHit> {
        val usable = sources.filter { health.isUsable(it.id) }
        // Tiers searched together share one count.
        update { if (add) it.copy(total = it.total + usable.size) else it.copy(done = 0, total = usable.size) }
        val strong = AtomicInteger()
        val hits = Collections.synchronizedList(ArrayList<SearchHit>())
        val gate = Semaphore(PARALLEL_SOURCES)
        coroutineScope {
            usable.forEach { source ->
                launch {
                    gate.withPermit {
                        if (stopAfter == null || strong.get() < stopAfter) {
                            val hit = search(source, titles, tier)
                            // Only a real match is worth showing, never whatever a source returns for any query.
                            if (hit != null && hit.isStrong) {
                                strong.incrementAndGet()
                                hits += hit
                                update { state -> state.copy(hits = (state.hits + hit).sortedWith(HIT_ORDER)) }
                            }
                        }
                        update { it.copy(done = it.done + 1) }
                    }
                }
            }
        }
        return hits.toList()
    }

    private suspend fun search(
        source: CatalogueSource,
        titles: List<String>,
        tier: Int,
        filters: FilterList? = null,
    ): SearchHit? {
        return try {
            val found = withTimeoutOrNull(if (source is WebSource) WEB_TIMEOUT else SEARCH_TIMEOUT) {
                titles.flatMap { title -> source.getSearchManga(1, title, filters ?: source.getFilterList()).mangas }
                    .distinctBy(SManga::url)
            }
            if (found == null) {
                health.failed(source.id)
                return null
            }
            health.worked(source.id)
            val names = titles.flatMap { it.split(WebSource.ALTERNATIVES) }
            // Many sources answer any query with their whole catalogue; only titles close to the search count.
            // The original black and white edition comes first, unless a coloured one was asked for, and fan
            // works only show when asked for.
            // Only what the reader typed says which edition they want, not the other names found for it.
            val wantsColor = TitleMatch.isColored(names.first())
            val wantsFanWorks = TitleMatch.isFanWork(names.first())
            val ranked = found.map { it to TitleMatch.score(it.title, names) }
                .filter { TitleMatch.isStrong(it.second) }
                .filter { (manga, _) -> wantsFanWorks || !TitleMatch.isFanWork(manga.title) }
                .sortedWith(
                    compareBy<Pair<SManga, Double>> { (manga, _) -> !wantsColor && TitleMatch.isColored(manga.title) }
                        .thenByDescending { it.second },
                )
                .take(CHECKED_PER_SOURCE)
            // The web source checked its pages already, and putting a whole series together takes long.
            val withChapters = if (source is WebSource) {
                ranked.map { (manga, score) -> Triple(manga, score, null) }
            } else {
                ranked.mapNotNull { (manga, score) ->
                    chapterCount(source, manga)?.let { Triple(manga, score, it) }
                }
            }
            if (withChapters.isEmpty()) return null
            val manga = networkToLocalManga(withChapters.map { (manga, _, _) -> manga.toDomainManga(source.id) })
            val best = withChapters.first()
            SearchHit(source, manga, TitleMatch.isStrong(best.second), tier, best.third)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            health.failed(source.id)
            null
        }
    }

    /**
     * How many chapters a series has there; null when it has none or is adult, since catalogues like MangaDex
     * hold both kinds of series.
     */
    private suspend fun chapterCount(source: CatalogueSource, manga: SManga): Int? {
        return try {
            withTimeoutOrNull(CHAPTERS_TIMEOUT) {
                // The same request the series page makes: some sources only filter chapters by language with details.
                val update = source.getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = true)
                if (update.chapters.isEmpty() ||
                    (adultFilter.isHiding && AdultFilter.isAdult(manga.title, update.manga.genre ?: manga.genre))
                ) {
                    return@withTimeoutOrNull null
                }
                // Several groups often post the same chapter, so chapters count by number when they have one.
                val numbers = update.chapters.map { it.chapter_number }.filter { it >= 0 }.map { floor(it) }.toSet()
                if (numbers.isEmpty()) update.chapters.size else numbers.size
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private fun isMangaworld(source: CatalogueSource) = source.name.contains("mangaworld", ignoreCase = true)

        private const val ITALIAN = "it"
        private const val ITALIAN_TITLES = 3
        private const val OTHER_TITLES = 2
        private const val PARALLEL_SOURCES = 40
        private const val CHECKED_PER_SOURCE = 4
        private const val ENOUGH_ELSEWHERE = 6
        private val SEARCH_TIMEOUT = 8.seconds
        private val WEB_TIMEOUT = 60.seconds
        private val CHAPTERS_TIMEOUT = 10.seconds

        /** Languages with plenty of releases; a reader can translate them in Studio. */
        private val OTHER_LANGUAGES =
            listOf("en", "es", "es-419", "fr", "pt-BR", "pt", "de", "ja", "ko", "zh", "zh-Hans")

        private val HIT_ORDER =
            compareBy<SearchHit>(
                { !it.isStrong },
                { it.tier },
                { !isMangaworld(it.source) },
                { OTHER_LANGUAGES.indexOf(it.source.lang) },
            )
    }
}
