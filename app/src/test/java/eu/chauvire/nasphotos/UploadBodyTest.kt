package eu.chauvire.nasphotos

import eu.chauvire.nasphotos.nas.UploadBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class UploadBodyTest {
    private fun body(data: ByteArray, size: Long = data.size.toLong()) = UploadBody(
        listOf("path" to "/home/Drive/PhotoBackup/2026/10", "create_parents" to "true"),
        "IMG \"1\".jpg", "image/jpeg", size, { data.inputStream() }, {}, boundary = "XX",
    )

    @Test
    fun formatCommeCurl() {
        val data = "abc".toByteArray()
        val b = body(data)
        val out = Buffer().also { b.writeTo(it) }.readUtf8()
        val expected = "--XX\r\nContent-Disposition: form-data; name=\"path\"\r\n\r\n/home/Drive/PhotoBackup/2026/10\r\n" +
            "--XX\r\nContent-Disposition: form-data; name=\"create_parents\"\r\n\r\ntrue\r\n" +
            "--XX\r\nContent-Disposition: form-data; name=\"file\"; filename=\"IMG %221%22.jpg\"\r\n" +
            "Content-Type: image/jpeg\r\n\r\nabc\r\n--XX--\r\n"
        assertEquals(expected, out)
        assertEquals(out.toByteArray().size.toLong(), b.contentLength()) // longueur annoncée = octets écrits
        assertFalse(out.contains("Content-Length")) // pas d'en-tête par partie (cause des 401)
        assertFalse(out.contains("name=\"api\"")) // paramètres d'API seulement dans l'URL
    }

    @Test
    fun tailleDifferenteRefusee() {
        assertThrows(IOException::class.java) { body("abcd".toByteArray(), size = 3).writeTo(Buffer()) }
        assertThrows(IOException::class.java) { body("ab".toByteArray(), size = 3).writeTo(Buffer()) }
    }
}
