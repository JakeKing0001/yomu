package yomu.web

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import tachiyomi.core.common.util.system.logcat
import yomu.search.GeminiSearch
import yomu.search.TitleMatch
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.math.floor
import kotlin.time.Duration.Companion.seconds

/**
 * A built-in source that makes series out of the web: it looks up the chapters of a title on reading
 * sites no extension covers, keeps the sites where they really read, and joins what it finds there into
 * one series. Public Telegram channels that post chapters as pictures count too. Everything happens in
 * the background, with plain page requests.
 */
@Inject
@SingleIn(AppScope::class)
class WebSource(private val gemini: GeminiSearch) : HttpSource() {

    override val name = "Web e Telegram"
    override val lang = "all"
    override val baseUrl = "https://duckduckgo.com"
    override val supportsLatest = false
    override val id: Long = ID

    private val searchGate = Mutex()
    private var lastSearchAt = 0L
    private var blockedUntil = 0L

    override suspend fun getPopularManga(page: Int) = MangasPage(emptyList(), false)

    override suspend fun getLatestUpdates(page: Int) = MangasPage(emptyList(), false)

    override fun getFilterList() = FilterList(ItalianOnly())

    /** Searches only for Italian scans, and keeps only pages written in Italian. */
    class ItalianOnly(state: Boolean = false) : Filter.CheckBox("Solo italiano", state)

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        if (page > 1 || query.isBlank()) return MangasPage(emptyList(), false)
        // The search may name the series in several ways: the first is searched for, any of them is recognized.
        val titles = query.split(ALTERNATIVES).map(String::trim).filter(String::isNotEmpty)
        val name = titles.first()
        val italian = filters.filterIsInstance<ItalianOnly>().any { it.state }
        val searches = if (italian) ITALIAN_SEARCHES else ITALIAN_SEARCHES + OTHER_SEARCHES
        val telegram = if (italian) "site:t.me $name ita" else "site:t.me $name"

        return coroutineScope {
            val archived = async { attempt { fromArchive(titles, italian) }.orEmpty() }
            // Reading sites can be slow to answer: what they found in time is kept, and the archive's
            // results never wait for them.
            val fromSites = withTimeoutOrNull(SITES_BUDGET) {
                sitesAndChannels(searches.map { it.replace("%s", name) }, telegram, name, titles, italian)
            }.orEmpty()
            MangasPage(fromSites.take(1) + archived.await() + fromSites.drop(1), false)
        }
    }

    /** The series joined from the reading sites found, then the Telegram channels posting it. */
    private suspend fun sitesAndChannels(
        searches: List<String>,
        telegram: String,
        name: String,
        titles: List<String>,
        italian: Boolean,
    ): List<SManga> = coroutineScope {
        val gate = Semaphore(PARALLEL)
        val found = (searches + telegram).map { search -> async { webResults(search) } }.awaitAll()
        val urls = found.dropLast(1).flatten()
            .filter(::isReadingSite)
            .distinctBy { it.toHttpUrlOrNull()?.host }
            .take(MAX_SITES)
        val channels = found.last().mapNotNull(WebScraper::telegramChannel).distinct().take(MAX_CHANNELS)
        val sites = urls.map { url -> async { gate.withPermit { finding(url, titles, italian) } } }
        val posts = channels.map { channel -> async { gate.withPermit { channelSeries(channel, name) } } }
        val joined = sites.awaitAll().filterNotNull().takeIf { it.isNotEmpty() }?.let { sites ->
            SManga.create().apply {
                url = WebSeries(name, sites.map(Finding::url)).toString()
                title = name
                thumbnail_url = sites.firstNotNullOfOrNull(Finding::cover)
            }
        }
        listOfNotNull(joined) + posts.awaitAll().filterNotNull()
    }

    /** Whether a book is as long as a volume, which a single chapter never is. */
    private suspend fun isLong(book: InternetArchive.Book): Boolean {
        val listing = attempt {
            client.newCall(GET(InternetArchive.listingUrl(book), headers)).await().use { it.body.string() }
        } ?: return false
        return InternetArchive.pictureNames(listing, book).size >= VOLUME_PAGES
    }

    /** Items on the Internet Archive named like the series, each with its volumes or chapters. */
    private suspend fun fromArchive(titles: List<String>, italian: Boolean): List<SManga> {
        val text = client.newCall(GET(InternetArchive.searchUrl(titles, italian), headers)).await().use { response ->
            if (!response.isSuccessful) return emptyList()
            response.body.string()
        }
        return InternetArchive.parseSearch(text)
            .filter { TitleMatch.isStrong(TitleMatch.score(it.title, titles)) }
            .filter { !TitleMatch.isFanWork(it.title) || titles.any(TitleMatch::isFanWork) }
            .filterNot { InternetArchive.isNotTheStory(it.title) }
            .sortedBy { !InternetArchive.isManga(it.title) }
            .take(MAX_ARCHIVE_ITEMS)
            .map(::archiveManga)
    }

    private fun archiveManga(item: InternetArchive.Item) = SManga.create().apply {
        url = InternetArchive.PREFIX + item.identifier
        title = item.title
        thumbnail_url = InternetArchive.coverUrl(item.identifier)
    }

    /**
     * The series a link leads to: an Internet Archive item, a Telegram channel, or a reading site's page of the
     * series or of one of its chapters.
     */
    suspend fun fromLink(link: String): SManga? {
        val url = link.trim().let { if (it.startsWith("http")) it else "https://$it" }
        InternetArchive.identifierOf(url)?.let { identifier ->
            val text = client.newCall(GET(InternetArchive.metadataUrl(identifier), headers)).await()
                .use { it.body.string() }
            if (InternetArchive.books(identifier, text).isEmpty()) return null
            val title = InternetArchive.titleOf(text) ?: identifier
            return archiveManga(InternetArchive.Item(identifier, title))
        }
        WebScraper.telegramChannel(url)?.let { channel ->
            return channelSeries(channel, "")
        }
        val document = attempt { document(url) } ?: return null
        val series = WebScraper.series(document)
        val reads = WebScraper.pages(document).isNotEmpty() || WebScraper.chapters(document).isNotEmpty()
        if (!reads) return null
        return SManga.create().apply {
            this.url = WebSeries(series.title, listOf(url)).toString()
            title = series.title
            thumbnail_url = series.cover
        }
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        if (manga.url.startsWith(InternetArchive.PREFIX) && InternetArchive.parseBook(manga.url) == null) {
            val identifier = manga.url.removePrefix(InternetArchive.PREFIX)
            manga.initialized = true
            if (!fetchChapters) return SMangaUpdate(manga, chapters)
            val text = client.newCall(GET(InternetArchive.metadataUrl(identifier), headers)).await()
                .use { it.body.string() }
            val books = InternetArchive.books(identifier, text)
            val volumes = books.isNotEmpty() && (
                books.all { InternetArchive.isVolume(it.name) } ||
                    (books.none { InternetArchive.isChapter(it.name) } && isLong(books.first()))
                )
            val list = books.asReversed().map { book ->
                SChapter.create().apply {
                    url = book.toString()
                    val number = InternetArchive.numberOf(book.name)
                    name = when {
                        volumes && number != null -> "Volume ${number.toString().removeSuffix(".0")}"
                        number != null && !InternetArchive.isVolume(book.name) ->
                            "Capitolo ${number.toString().removeSuffix(".0")}"
                        else -> book.name
                    }
                    // A volume's number would read as a chapter's and make the series look like it misses chapters.
                    chapter_number = if (volumes || InternetArchive.isVolume(book.name)) -1f else number ?: -1f
                    scanlator = "Internet Archive"
                }
            }
            return SMangaUpdate(manga, list)
        }
        TelegramRef.parse(manga.url)?.let { telegram ->
            val posts = WebScraper.telegramPosts(document(telegram.searchUrl()))
            val list = posts.sortedByDescending { it.id }.mapIndexed { index, post ->
                SChapter.create().apply {
                    url = "https://t.me/${telegram.channel}/${post.id}"
                    name = post.text.take(MAX_NAME).ifBlank { "Post ${post.id}" }
                    chapter_number = (posts.size - index).toFloat()
                }
            }
            return SMangaUpdate(manga, if (fetchChapters) list else chapters)
        }
        val series = WebSeries.parse(manga.url) ?: WebSeries(manga.title, listOf(manga.url))
        manga.initialized = true
        return SMangaUpdate(manga, if (fetchChapters) assemble(series) else chapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        InternetArchive.parseBook(chapter.url)?.let { book ->
            val listing = client.newCall(GET(InternetArchive.listingUrl(book), headers)).await()
                .use { it.body.string() }
            val details = InternetArchive.detailsUrl(book.identifier)
            return InternetArchive.pictureNames(listing, book).mapIndexed { index, picture ->
                Page(index, details, InternetArchive.pictureUrl(book, picture))
            }
        }
        val images = if (chapter.url.toHttpUrlOrNull()?.host == "t.me") {
            WebScraper.telegramPosts(document("${chapter.url}?embed=1&mode=tme")).flatMap { it.photos }
        } else {
            WebScraper.pages(document(chapter.url))
        }
        return images.mapIndexed { index, image -> Page(index, chapter.url, image) }
    }

    override fun getMangaUrl(manga: SManga): String {
        if (manga.url.startsWith(InternetArchive.PREFIX)) {
            return InternetArchive.detailsUrl(manga.url.removePrefix(InternetArchive.PREFIX).substringBefore('/'))
        }
        return TelegramRef.parse(manga.url)?.let { "https://t.me/s/${it.channel}" }
            ?: WebSeries.parse(manga.url)?.sites?.firstOrNull()
            ?: manga.url
    }

    override fun getChapterUrl(chapter: SChapter): String {
        return InternetArchive.parseBook(chapter.url)?.let { InternetArchive.detailsUrl(it.identifier) } ?: chapter.url
    }

    override fun imageRequest(page: Page): Request {
        // Image hosts often refuse pictures requested without the page that shows them.
        return GET(page.imageUrl!!, headersBuilder().set("Referer", page.url).build())
    }

    private class Finding(val url: String, val cover: String?)

    /** A page that really is about the title and leads to chapters that read here. */
    private suspend fun finding(url: String, titles: List<String>, italian: Boolean): Finding? = attempt {
        val document = document(url)
        val series = WebScraper.series(document)
        if (!TitleMatch.isStrong(TitleMatch.score(series.title, titles))) return@attempt null
        // Pages found for an Italian search can still be in English; only Italian ones count then.
        if (italian && !WebScraper.isItalian(document)) return@attempt null
        // A coloured edition is only kept when one was searched for: the web is where the original is looked for.
        if (TitleMatch.isColored(series.title) && titles.none(TitleMatch::isColored)) return@attempt null
        val isChapter =
            WebScraper.chapterNumberOf(url, document.title()) != null && WebScraper.pages(document).isNotEmpty()
        val links = WebScraper.chapters(document)
        // Sites that draw their pages with scripts list chapters that can't be read here.
        val reads = isChapter || (links.isNotEmpty() && WebScraper.pages(document(links.last().url)).isNotEmpty())
        if (!reads) null else Finding(url, series.cover)
    }

    /**
     * The whole series from the pages found: chapters listed on each site, the best stocked site first,
     * then a web search for each number still missing.
     */
    private suspend fun assemble(series: WebSeries): List<SChapter> {
        val byNumber = LinkedHashMap<Float, WebScraper.ChapterLink>()
        val listed = series.sites.mapNotNull { site -> attempt { chaptersFrom(site) } }.filter { it.isNotEmpty() }
        val (inVolumes, inChapters) = listed.partition { links -> links.all(WebScraper.ChapterLink::isVolume) }
        // Volumes and chapters can't be mixed or compared, so volumes are only kept when no site has chapters.
        if (inChapters.isEmpty() && inVolumes.isNotEmpty()) {
            return inVolumes.maxBy { it.size }.map { link -> chapterOf(link) }
        }
        inChapters.sortedByDescending { it.size }
            .forEach { links -> links.forEach { byNumber.putIfAbsent(it.number, it) } }

        val highest = byNumber.keys.maxOrNull()?.toInt() ?: 0
        val covered = byNumber.keys.mapTo(HashSet()) { floor(it).toInt() }
        (1..highest).filter { it !in covered }.take(MAX_GAP_SEARCHES).forEach { number ->
            findChapter(series.title, number)?.let { byNumber[number.toFloat()] = it }
        }
        if (byNumber.isEmpty()) findChapter(series.title, 1)?.let { byNumber[1f] = it }

        return byNumber.values.sortedByDescending { it.number }.map(::chapterOf)
    }

    private fun chapterOf(link: WebScraper.ChapterLink) = SChapter.create().apply {
        url = link.url
        name = link.name
        // A volume's number would read as a chapter's and make the series look like it misses chapters.
        chapter_number = if (link.isVolume) -1f else link.number
        scanlator = link.url.toHttpUrlOrNull()?.host?.removePrefix("www.")
    }

    /** The chapters a page links to, plus the page itself when it is a chapter. */
    private suspend fun chaptersFrom(url: String): List<WebScraper.ChapterLink> {
        val document = document(url)
        val links = WebScraper.chapters(document).toMutableList()
        if (WebScraper.pages(document).isNotEmpty()) {
            WebScraper.chapterNumberOf(url, document.title())?.let { links += chapterLink(url, it) }
        } else if (links.isNotEmpty() && WebScraper.pages(document(links.last().url)).isEmpty()) {
            return emptyList()
        }
        return links.distinctBy { it.number }
    }

    private suspend fun findChapter(title: String, number: Int): WebScraper.ChapterLink? {
        val candidates = webResults("$title capitolo $number").filter(::isReadingSite).take(MAX_GAP_PAGES)
        return candidates.firstNotNullOfOrNull { url ->
            attempt {
                val document = document(url)
                val found = WebScraper.chapterNumberOf(url, document.title())
                val about = TitleMatch.isStrong(TitleMatch.score(WebScraper.series(document).title, listOf(title)))
                if (found != null && floor(found).toInt() == number && about &&
                    WebScraper.pages(document).isNotEmpty()
                ) {
                    chapterLink(url, found)
                } else {
                    null
                }
            }
        }
    }

    private fun chapterLink(url: String, number: Float) =
        WebScraper.ChapterLink(url, "Capitolo ${number.toString().removeSuffix(".0")}", number)

    private suspend fun channelSeries(channel: String, query: String): SManga? {
        return attempt {
            val ref = TelegramRef(channel, query)
            val posts = WebScraper.telegramPosts(document(ref.searchUrl()))
            if (posts.isEmpty()) return@attempt null
            SManga.create().apply {
                url = ref.toString()
                title = if (query.isBlank()) "@$channel" else "$query · @$channel"
                thumbnail_url = posts.maxBy { it.id }.photos.first()
            }
        }
    }

    private fun isReadingSite(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host ?: return false
        return SKIPPED_HOSTS.none { host.endsWith(it) } && !ADULT_HOST.containsMatchIn(host)
    }

    /**
     * Google through Gemini when the reader gave a key. Otherwise DuckDuckGo, which turns away bursts of
     * searches, so they go one at a time with a pause between them, and stop for a while once it answers
     * with its robot check.
     */
    private suspend fun webResults(query: String): List<String> {
        if (gemini.isAvailable) {
            gemini.pages(query).takeIf { it.isNotEmpty() }?.let { return it }
        }
        return freeResults(query)
    }

    private suspend fun freeResults(query: String): List<String> = searchGate.withLock {
        if (System.currentTimeMillis() < blockedUntil) return@withLock emptyList()
        val wait = lastSearchAt + SEARCH_GAP_MS - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        try {
            var blocked = 0
            val found = ENGINES.firstNotNullOfOrNull { engine ->
                val url = engine.toHttpUrl().newBuilder().addQueryParameter("q", query).build()
                attempt {
                    client.newCall(GET(url, headers)).await().use { response ->
                        if (response.code in BLOCKED_CODES) blocked++
                        if (response.code != 200) null else WebScraper.searchResults(response.body.string())
                    }
                }?.takeIf { it.isNotEmpty() }
            }
            if (blocked == ENGINES.size) blockedUntil = System.currentTimeMillis() + BLOCKED_PAUSE_MS
            found.orEmpty()
        } finally {
            lastSearchAt = System.currentTimeMillis()
        }
    }

    private suspend fun document(url: String) = client.newCall(GET(url, headers)).await().use { response ->
        if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
        WebScraper.parse(response.body.string(), response.request.url.toString())
    }

    private suspend fun <T> attempt(block: suspend () -> T?): T? {
        return try {
            withTimeoutOrNull(PAGE_TIMEOUT) { block() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.DEBUG, e) { "Web source skipped a page" }
            null
        }
    }

    /** A series put together from several sites: its title, and the pages where its chapters were found. */
    data class WebSeries(val title: String, val sites: List<String>) {
        override fun toString() = PREFIX + (listOf(URLEncoder.encode(title, "UTF-8")) + sites).joinToString("|")

        companion object {
            private const val PREFIX = "web:"

            fun parse(url: String): WebSeries? {
                if (!url.startsWith(PREFIX)) return null
                val parts = url.removePrefix(PREFIX).split('|')
                return WebSeries(URLDecoder.decode(parts.first(), "UTF-8"), parts.drop(1).filter(String::isNotEmpty))
            }
        }
    }

    /** A Telegram "series": the posts of one channel that match the searched title. */
    private data class TelegramRef(val channel: String, val query: String) {
        fun searchUrl() = "https://t.me/s/$channel".toHttpUrl().newBuilder()
            .apply { if (query.isNotBlank()) addQueryParameter("q", query) }
            .build()
            .toString()

        override fun toString() = "$PREFIX$channel|$query"

        companion object {
            const val PREFIX = "tg:"

            fun parse(url: String): TelegramRef? {
                if (!url.startsWith(PREFIX)) return null
                val (channel, query) = url.removePrefix(PREFIX).split('|', limit = 2).takeIf { it.size == 2 }
                    ?: return null
                return TelegramRef(channel, query)
            }
        }
    }

    companion object {
        /** Fixed, so series found on the web keep working across installs and backups. */
        const val ID = 4_891_270_117_303_402_841L

        /** Joins the names a series may go by into one search. */
        const val ALTERNATIVES = " || "
        private const val MAX_SITES = 10
        private const val MAX_CHANNELS = 3
        private const val MAX_GAP_SEARCHES = 5
        private const val MAX_GAP_PAGES = 3
        private const val PARALLEL = 4
        private const val MAX_NAME = 80
        private const val SEARCH_GAP_MS = 2_500L
        private const val BLOCKED_PAUSE_MS = 10 * 60_000L
        private val BLOCKED_CODES = setOf(202, 403, 429)
        private val PAGE_TIMEOUT = 15.seconds
        private val ENGINES = listOf("https://html.duckduckgo.com/html/", "https://lite.duckduckgo.com/lite/")

        /** What a reader would type to find the first chapter, in Italian and in English. */
        private val ITALIAN_SEARCHES = listOf("%s scan ita", "%s scan ita capitolo 1")
        private val OTHER_SEARCHES = listOf("%s chapter 1", "%s manga")
        private const val MAX_ARCHIVE_ITEMS = 6

        /** Under the time the search waits for the web, so what was found in time still shows. */
        private val SITES_BUDGET = 45.seconds

        /** Chapters run to a few dozen pages; a book this long is a volume. */
        private const val VOLUME_PAGES = 80

        private val ADULT_HOST = Regex("""hentai|porn|xxx|rule34|sex|adult|manhwa18|18\+""", RegexOption.IGNORE_CASE)

        /** Sites about manga that don't host chapters, and catalogues Yomu already searches through extensions. */
        private val SKIPPED_HOSTS = listOf(
            "wikipedia.org", "myanimelist.net", "anilist.co", "mangaupdates.com", "fandom.com", "reddit.com",
            "youtube.com", "amazon.com", "amazon.it", "goodreads.com", "imdb.com", "twitter.com", "x.com",
            "facebook.com", "instagram.com", "tiktok.com", "novelupdates.com", "anime-planet.com", "t.me",
            "mangadex.org", "webtoons.com", "animeclick.it", "pinterest.com", "google.com", "bing.com",
            "duckduckgo.com", "wiktionary.org", "linkedin.com", "threads.net", "primevideo.com", "netflix.com",
            "crunchyroll.com", "disneyplus.com", "justwatch.com", "imdb.it",
        )
    }
}
