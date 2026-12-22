package eu.chauvire.nasphotos

import eu.chauvire.nasphotos.data.AiClient
import eu.chauvire.nasphotos.data.AiPhotoException
import eu.chauvire.nasphotos.data.Journal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AiParseTest {
    @Test
    fun parsesPlainJson() {
        val r = AiClient.parse("""{"description":"Un chien sur la plage.","categorie":"animaux","tags":["chien","Plage","chien"],"texte":""}""", 10, 20)
        assertEquals("animaux", r.categorie)
        assertEquals(listOf("chien", "plage"), r.tags)
        assertEquals(10, r.inputTokens)
    }

    @Test
    fun extractsJsonFromFencedText() {
        val r = AiClient.parse("Voici :\n```json\n{\"description\":\"x\",\"categorie\":\"inconnue\",\"tags\":\"a, b\",\"texte\":\"STOP\"}\n```")
        assertEquals("autre", r.categorie) // hors liste
        assertEquals(listOf("a", "b"), r.tags)
        assertEquals("STOP", r.texte)
    }

    @Test(expected = AiPhotoException::class)
    fun rejectsTextWithoutJson() {
        AiClient.parse("Je ne peux pas décrire cette image.")
    }

    @Test
    fun schemaIsClosed() {
        val s = AiClient.jsonSchema().toString()
        assertTrue(s.contains("\"additionalProperties\":false"))
    }

    @Test
    fun fingerprintIsStableAndHidesName() {
        val a = Journal.fingerprint("IMG_2024.jpg")
        assertEquals(a, Journal.fingerprint("IMG_2024.jpg"))
        assertNotEquals(a, Journal.fingerprint("IMG_2025.jpg"))
        assertTrue(a.startsWith("h:") && !a.contains("IMG"))
    }
}
