package eu.chauvire.nasphotos

import eu.chauvire.nasphotos.docs.NasDocs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NasDocsTest {
    @Test fun allerRetour() {
        // « : » dans un nom de fichier : seul le 3e champ peut en contenir
        val path = "/home/Drive/Photos/2024/05/IMG 12:30.jpg"
        assertEquals(Triple('f', 3L, path), NasDocs.parse(NasDocs.fileId(3, path)))
        assertEquals(Triple('d', 0L, "/home/Drive"), NasDocs.parse(NasDocs.dirId(0, "/home/Drive")))
    }

    @Test fun invalides() {
        assertNull(NasDocs.parse(NasDocs.ROOT))
        assertNull(NasDocs.parse("f:x:/a"))
        assertNull(NasDocs.parse("fichier:1:/a"))
    }
}
