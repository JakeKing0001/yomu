package yomu.search

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SeriesSearchTest {

    @Test
    fun `a short name finds the long titles it is part of`() {
        val part7 = "JoJo no Kimyou na Bouken Part 7: Steel Ball Run"
        assertTrue(TitleMatch.isStrong(TitleMatch.score(part7, listOf("jojo"))))
        assertTrue(TitleMatch.isStrong(TitleMatch.score("Le Bizzarre Avventure di JoJo", listOf("JoJo"))))
        assertFalse(TitleMatch.isStrong(TitleMatch.score("Jojolion Fan Book", listOf("jojo"))))
        assertFalse(TitleMatch.isStrong(TitleMatch.score("One Punch-Man", listOf("one"))))
    }

    @Test
    fun `coloured editions are told apart from the original`() {
        assertTrue(TitleMatch.isColored("JoJo's Bizarre Adventure Part 7 - Steel Ball Run (Official Colored)"))
        assertTrue(TitleMatch.isColored("One Piece a colori"))
        assertFalse(TitleMatch.isColored("JoJo's Bizarre Adventure Part 7 - Steel Ball Run"))
    }

    @Test
    fun `a subtitle of several words matches the full title it comes from`() {
        val full = listOf("JoJo no Kimyou na Bouken: Steel Ball Run")
        assertTrue(TitleMatch.isStrong(TitleMatch.score("Steel Ball Run", full)))
        assertTrue(TitleMatch.isStrong(TitleMatch.score("Le Bizzarre Avventure di JoJo: Steel Ball Run", full)))
        assertTrue(TitleMatch.isFanWork("Toradora - Tiger no Pants Doujinshi"))
        assertTrue(TitleMatch.isFanWork("Sailor Moon dj - Friends"))
        assertTrue(TitleMatch.isFanWork("Sailor Moon - Your Eyes Only (Doujishi)"))
        assertFalse(TitleMatch.isFanWork("Bishoujo Senshi Sailor Moon"))
        assertFalse(TitleMatch.isStrong(TitleMatch.score("Bouken", full)))
    }

    @Test
    fun `a part number picks the most popular manga named as that part`() {
        val answer = """
            {"data":{
              "match":{"media":[
                {"type":"MANGA","popularity":11,"title":{"romaji":"JoJo no Shi"},"synonyms":[]}
              ]},
              "popular":{"media":[
                {"type":"MANGA","popularity":107826,"chapters":96,"volumes":24,"status":"FINISHED",
                 "title":{"romaji":"JoJo no Kimyou na Bouken: Steel Ball Run",
                          "english":"JoJo's Bizarre Adventure: Part 7—Steel Ball Run"},
                 "synonyms":[],"coverImage":{"large":"https://img/sbr.jpg"}},
                {"type":"MANGA","popularity":73854,"title":{"romaji":"JoJo no Kimyou na Bouken: Stone Ocean",
                 "english":"JoJo's Bizarre Adventure Part 6: Stone Ocean"},"synonyms":[]}
              ]}
            }}
        """.trimIndent()

        val found = TitleExpander.findAniList(answer, "jojo parte 7")!!

        assertEquals("JoJo no Kimyou na Bouken: Steel Ball Run", found.titles.first())
        assertEquals(
            SeriesFacts("JoJo no Kimyou na Bouken: Steel Ball Run", 96, 24, true, "https://img/sbr.jpg"),
            found.facts,
        )
    }

    @Test
    fun `a name AniList only half knows brings no facts`() {
        val answer = """
            {"data":{"match":{"media":[{"type":"MANGA","title":{"romaji":"JoJo no Shi"},"synonyms":[]}]}}}
        """.trimIndent()

        assertNull(TitleExpander.findAniList(answer, "jojo"))
    }

    @Test
    fun `Gemini answers give the pages Google found and the counts it read`() {
        val answer = """
            {"candidates":[{
              "content":{"parts":[
                {"text":"https://www.mangaworld.cx/manga/123/steel-ball-run.\nhttps://t.me/s/jojoita"}
              ]},
              "groundingMetadata":{"groundingChunks":[
                {"web":{"uri":"https://vertexaisearch.cloud.google.com/grounding-api-redirect/abc",
                        "title":"mangaworld.cx"}}
              ]}
            }]}
        """.trimIndent()

        val (text, sources) = GeminiSearch.parseAnswer(answer)!!

        assertEquals(listOf("https://vertexaisearch.cloud.google.com/grounding-api-redirect/abc"), sources)
        assertEquals(
            listOf("https://www.mangaworld.cx/manga/123/steel-ball-run", "https://t.me/s/jojoita"),
            GeminiSearch.urlsIn(text),
        )
        assertEquals(
            SeriesFacts("Steel Ball Run", 95, 24, true, null),
            GeminiSearch.parseFacts(
                "```json\n{\"chapters\": 95, \"volumes\": 24, \"finished\": true}\n```",
                "Steel Ball Run",
            ),
        )
        assertNull(GeminiSearch.parseFacts("{\"chapters\": null, \"volumes\": null}", "Steel Ball Run"))
    }
}
