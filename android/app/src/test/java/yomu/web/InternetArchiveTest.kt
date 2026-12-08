package yomu.web

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InternetArchiveTest {

    @Test
    fun `an item's books are its picture archives, in volume order`() {
        val metadata = """
            {"metadata":{"title":"Pretty Guardian Sailor Moon Manga Ita"},"files":[
              {"name":"Sailor Moon [Volume 02]_jp2.zip"},
              {"name":"Sailor Moon [Volume 02].pdf"},
              {"name":"Sailor Moon [Volume 10]_jp2.zip"},
              {"name":"Sailor Moon [Volume 01]_jp2.zip"}
            ]}
        """.trimIndent()

        val books = InternetArchive.books("sm-ita", metadata)

        assertEquals(
            listOf("Sailor Moon [Volume 01]", "Sailor Moon [Volume 02]", "Sailor Moon [Volume 10]"),
            books.map { it.name },
        )
        assertEquals("Pretty Guardian Sailor Moon Manga Ita", InternetArchive.titleOf(metadata))
        assertEquals(books[1], InternetArchive.parseBook(books[1].toString()))
        assertNull(InternetArchive.parseBook("ia:sm-ita"))
    }

    @Test
    fun `a book's pictures read one at a time from the archive's image service`() {
        val book = InternetArchive.Book("sm-ita", "Sailor Moon [Volume 01]")
        val listing = """
            <a href="//archive.org/download/sm-ita/x/Sailor Moon [Volume 01]_jp2/Sailor Moon [Volume 01]_0001.jp2">a</a>
            <a href="//archive.org/download/sm-ita/x/Sailor Moon [Volume 01]_jp2/Sailor Moon [Volume 01]_0000.jp2">b</a>
        """.trimIndent()

        val pictures = InternetArchive.pictureNames(listing, book)

        assertEquals(listOf("Sailor Moon [Volume 01]_0000.jp2", "Sailor Moon [Volume 01]_0001.jp2"), pictures)
        assertEquals(
            "https://iiif.archive.org/image/iiif/3/sm-ita%2FSailor%20Moon%20%5BVolume%2001%5D_jp2.zip%2F" +
                "Sailor%20Moon%20%5BVolume%2001%5D_jp2%2FSailor%20Moon%20%5BVolume%2001%5D_0000.jp2" +
                "/full/max/0/default.jpg",
            InternetArchive.pictureUrl(book, pictures.first()),
        )
        assertEquals(1f, InternetArchive.numberOf("Sailor Moon [Volume 01]"))
        assertTrue(InternetArchive.isVolume("Sailor Moon [Volume 01]"))
        assertFalse(InternetArchive.isVolume("One Piece cap. 12"))
        assertTrue(InternetArchive.isChapter("One Piece cap. 12"))
        assertFalse(InternetArchive.isVolume("Vol. 3 Cap. 20"))
        assertEquals(12f, InternetArchive.numberOf("One Piece cap. 12"))
    }

    @Test
    fun `items named after the series that aren't the story are left out`() {
        assertTrue(InternetArchive.isNotTheStory("Sailor Moon Artbook Vol01"))
        assertTrue(InternetArchive.isNotTheStory("3DO Manual: Bishoujo Senshi Sailor Moon S (1995)"))
        assertFalse(InternetArchive.isNotTheStory("Pretty Guardian Sailor Moon Manga Ita"))
        assertTrue(InternetArchive.isManga("Pretty Guardian Sailor Moon Manga Ita"))
    }

    @Test
    fun `links to an item are recognized`() {
        assertEquals("sm-ita", InternetArchive.identifierOf("https://archive.org/details/sm-ita/page/n5"))
        assertNull(InternetArchive.identifierOf("https://example.com/details/sm-ita"))
    }

    @Test
    fun `pages tell their language by declaration or by their words`() {
        assertTrue(
            WebScraper.isItalian(WebScraper.parse("<html lang=\"it-IT\"><body>Chapter</body></html>", "https://a.it")),
        )
        assertTrue(
            WebScraper.isItalian(
                WebScraper.parse("<html><body>Leggi il capitolo 3 della serie</body></html>", "https://a.it"),
            ),
        )
        assertFalse(
            WebScraper.isItalian(
                WebScraper.parse(
                    "<html lang=\"en\"><body>Read the latest chapter of this series</body></html>",
                    "https://a.com",
                ),
            ),
        )
    }
}
