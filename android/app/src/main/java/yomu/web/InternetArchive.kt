package yomu.web

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLEncoder

/**
 * Series kept on the Internet Archive. An item holds one or more books, a volume or a chapter each, and the
 * archive turns every book into page pictures that read one at a time, without downloading the whole file.
 */
object InternetArchive {

    const val PREFIX = "ia:"

    data class Item(val identifier: String, val title: String)

    /** A book of an item: [name] is the file name its pictures are kept under. */
    data class Book(val identifier: String, val name: String) {
        override fun toString() = "$PREFIX$identifier/$name"
    }

    /** Items titled with any of [names]: uploaders rarely use the official one. */
    fun searchUrl(names: List<String>, italian: Boolean): String {
        val language = if (italian) " AND language:(ita OR italian OR italiano)" else ""
        val titles = names.joinToString(" OR ") { "title:(${it.replace(QUERY_SYNTAX, " ")})" }
        // Only items with page pictures read here; lending-library books only read borrowed, in the archive.
        val query = "($titles) AND mediatype:(texts)$language AND format:(\"Single Page Processed JP2 ZIP\")" +
            " AND -collection:(inlibrary OR printdisabled OR lendinglibrary)"
        return "https://archive.org/advancedsearch.php".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("fl[]", "identifier")
            .addQueryParameter("fl[]", "title")
            .addQueryParameter("rows", "30")
            // The most read uploads are most often the complete, readable ones.
            .addQueryParameter("sort[]", "downloads desc")
            .addQueryParameter("output", "json")
            .build()
            .toString()
    }

    fun parseSearch(text: String): List<Item> {
        val docs = (
            ((Json.parseToJsonElement(text) as? JsonObject)?.get("response") as? JsonObject)?.get("docs")
                as? JsonArray
            ).orEmpty()
        return docs.mapNotNull { doc ->
            val fields = doc as? JsonObject ?: return@mapNotNull null
            val identifier = fields.text("identifier") ?: return@mapNotNull null
            Item(identifier, fields.text("title") ?: identifier)
        }
    }

    fun titleOf(metadata: String): String? {
        val fields = (Json.parseToJsonElement(metadata) as? JsonObject)?.get("metadata") as? JsonObject
        return fields?.text("title")
    }

    /** Artbooks, game manuals, magazines and the like, named after the series but not the story itself. */
    fun isNotTheStory(title: String) = NOT_THE_STORY.containsMatchIn(title)

    fun isManga(title: String) = MANGA.containsMatchIn(title)

    fun metadataUrl(identifier: String) = "https://archive.org/metadata/$identifier"

    fun detailsUrl(identifier: String) = "https://archive.org/details/$identifier"

    fun coverUrl(identifier: String) = "https://archive.org/services/img/$identifier"

    /** The item's books that have page pictures, in reading order. */
    fun books(identifier: String, metadata: String): List<Book> {
        val files = ((Json.parseToJsonElement(metadata) as? JsonObject)?.get("files") as? JsonArray).orEmpty()
        return files.mapNotNull { file -> (file as? JsonObject)?.text("name") }
            .filter { it.endsWith(PICTURES) }
            .map { it.removeSuffix(PICTURES) }
            .sortedWith(compareBy<String> { numberOf(it) ?: Float.MAX_VALUE }.thenBy { it })
            .map { Book(identifier, it) }
    }

    fun parseBook(url: String): Book? {
        if (!url.startsWith(PREFIX)) return null
        val rest = url.removePrefix(PREFIX)
        val slash = rest.indexOf('/')
        if (slash <= 0 || slash == rest.lastIndex) return null
        return Book(rest.substring(0, slash), rest.substring(slash + 1))
    }

    /** The volume or chapter number in a book's name, like "Sailor Moon [Volume 01]". */
    fun numberOf(name: String): Float? {
        val marked = NUMBER_MARK.find(name)?.groupValues?.get(1)
        return (marked ?: LAST_NUMBER.findAll(name).lastOrNull()?.value)?.toFloatOrNull()
    }

    fun isVolume(name: String) = VOLUME.containsMatchIn(name) && !isChapter(name)

    fun isChapter(name: String) = CHAPTER.containsMatchIn(name)

    /** Where the archive lists the pictures inside a book. */
    fun listingUrl(book: Book) = "https://archive.org/download/${book.identifier}/${encode(book.name + PICTURES)}/"

    fun pictureNames(listing: String, book: Book): List<String> {
        val folder = Regex.escape("${book.name}_jp2/")
        return Regex("""$folder([^"<>/]+?_\d{4}\.jp2)""").findAll(listing).map { it.groupValues[1] }
            .distinct()
            .sorted()
            .toList()
    }

    fun pictureUrl(book: Book, picture: String): String {
        val path = "${book.identifier}/${book.name}$PICTURES/${book.name}_jp2/$picture"
        return "https://iiif.archive.org/image/iiif/3/${encode(path)}/full/max/0/default.jpg"
    }

    /** The item a link to the archive points to. */
    fun identifierOf(link: String): String? {
        val url = link.toHttpUrlOrNull() ?: return null
        if (!url.host.endsWith("archive.org")) return null
        val segments = url.pathSegments
        val at = segments.indexOfFirst { it == "details" || it == "download" }
        return segments.getOrNull(at + 1)?.takeIf { at >= 0 && it.isNotBlank() }
    }

    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8").replace("+", "%20")

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    private const val PICTURES = "_jp2.zip"
    private val QUERY_SYNTAX = Regex("""[():"\[\]{}^~*?\\/]""")
    private val NUMBER_MARK =
        Regex("""\b(?:vol(?:ume)?|tomo|v|cap(?:itolo)?|ch(?:apter)?|n)\.?\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val VOLUME = Regex("""\b(?:vol(?:ume)?|tomo|tankobon)\.?\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val NOT_THE_STORY = Regex(
        """\b(?:art ?book|illustration|manuale?|manual|instructions?|instrucciones|binder|role playing|rpg|""" +
            """guide|guida|album|magazine?|magazyn|revista|rivista|poster|transcripts?|box|cart|famicom|game ?boy|""" +
            """fan ?book|calendar|calendario)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val MANGA =
        Regex("""\b(?:manga|fumetto|fumetti|scan|vol(?:ume)?s?|tomo|capitoli|chapters?)\b""", RegexOption.IGNORE_CASE)
    private val CHAPTER =
        Regex("""\b(?:cap(?:itolo)?|ch(?:apter|ap)?|episodio|episode)\.?\s*\d""", RegexOption.IGNORE_CASE)
    private val LAST_NUMBER = Regex("""\d+(?:\.\d+)?""")
}
