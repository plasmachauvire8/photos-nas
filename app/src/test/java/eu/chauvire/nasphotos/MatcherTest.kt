package eu.chauvire.nasphotos

import eu.chauvire.nasphotos.data.LocalItem
import eu.chauvire.nasphotos.data.LocalMeta
import eu.chauvire.nasphotos.data.Matcher
import eu.chauvire.nasphotos.data.NasFile
import eu.chauvire.nasphotos.data.Status
import eu.chauvire.nasphotos.nas.SynologyClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class MatcherTest {
    private fun local(id: Long, name: String, size: Long, date: Long = 1000L) =
        LocalItem(id, "content://media/external/images/media/$id", name, size, date, "image/jpeg", "DCIM/Camera/", 4000, 3000, 0)

    private fun nas(name: String, size: Long, dir: String = "/home/Drive/Photos") =
        NasFile(0, "$dir/$name", dir, name, size, 1_700_000_000)

    @Test fun statusSelonNomEtTaille() {
        val items = Matcher.merge(
            locals = listOf(local(1, "IMG_1.jpg", 100), local(2, "IMG_2.jpg", 200), local(3, "IMG_3.jpg", 300)),
            nas = listOf(nas("img_1.JPG", 100), nas("IMG_2.jpg", 999), nas("IMG_9.jpg", 900)),
            metas = emptyMap(),
        )
        fun st(name: String, local: Boolean) = items.single { it.name == name && (it.local != null) == local }.status
        assertEquals(Status.BACKED_UP, st("IMG_1.jpg", true))        // casse ignorée
        assertEquals(Status.NOT_BACKED_UP, st("IMG_2.jpg", true))    // taille différente : pas sauvegardée
        assertEquals(Status.NAS_ONLY, st("IMG_2.jpg", false))
        assertEquals(Status.NOT_BACKED_UP, st("IMG_3.jpg", true))
        assertEquals(Status.NAS_ONLY, st("IMG_9.jpg", false))
        assertEquals(5, items.size)
    }

    @Test fun nasSeulUtiliseLesMetadonneesMemorisees() {
        val n = nas("IMG_5.jpg", 50)
        val meta = LocalMeta(n.path, 123456789L, "DCIM/Camera/", "image/jpeg", 1, 1, 0)
        val g = Matcher.merge(emptyList(), listOf(n), mapOf(n.path to meta)).single()
        assertEquals(123456789L, g.dateTaken)
    }

    @Test fun doublonLocalNeCreePasDeNasSeul() {
        val items = Matcher.merge(
            listOf(local(1, "a.jpg", 10), local(2, "a.jpg", 10)), listOf(nas("a.jpg", 10)), emptyMap(),
        )
        assertEquals(2, items.size)
        assertTrue(items.all { it.status == Status.BACKED_UP })
    }

    /** Photo retouchée après sauvegarde : sa nouvelle version, envoyée en « (1) », ne doit plus jamais repartir. */
    @Test fun copieRenommeeReconnue() {
        val old = nas("IMG_1.jpg", 90)
        val items = Matcher.merge(listOf(local(1, "IMG_1.jpg", 100)), listOf(old, nas("IMG_1 (1).JPG", 100)), emptyMap())
        val phone = items.single { it.local != null }
        assertEquals(Status.BACKED_UP, phone.status)
        assertEquals("/home/Drive/Photos/IMG_1 (1).JPG", phone.nas!!.path) // c'est cette copie qui est revérifiée avant suppression
        assertEquals(old.path, items.single { it.local == null }.nas!!.path) // l'ancienne version reste visible
        // retouchée encore une fois : à envoyer
        val again = Matcher.merge(listOf(local(1, "IMG_1.jpg", 110)), listOf(old, nas("IMG_1 (1).jpg", 100)), emptyMap())
        assertEquals(Status.NOT_BACKED_UP, again.single { it.local != null }.status)
    }

    /** « a (1).jpg » du téléphone et « a.jpg » du téléphone sont deux photos : une copie de l'une ne vaut pas pour l'autre. */
    @Test fun copieDUneAutrePhotoNonAttribuee() {
        val locals = listOf(local(1, "a.jpg", 10), local(2, "a (1).jpg", 10))
        val files = listOf(nas("a (1).jpg", 10))
        val status = Matcher.merge(locals, files, emptyMap()).associate { it.name to it.status }
        assertEquals(mapOf("a.jpg" to Status.NOT_BACKED_UP, "a (1).jpg" to Status.BACKED_UP), status)
        val keys = locals.map { Matcher.key(it.name, it.size) }.toSet()
        assertNull(Matcher.copyOf("a.jpg", 10, files, keys))
        assertEquals("a (1).jpg", Matcher.copyOf("a.jpg", 10, files, emptySet())?.name)
        assertEquals("a.jpg", Matcher.copyOf("a.jpg", 10, files + nas("a.jpg", 10), emptySet())?.name) // même nom d'abord
    }

    @Test fun collectionRattacheLaCopieLocale() {
        val items = Matcher.collectionItems(
            listOf(local(1, "a.jpg", 10, date = 5L)), listOf(nas("a.jpg", 10, "/photo/Famille"), nas("b.jpg", 20, "/photo/Famille")),
            emptyMap(),
        ).associateBy { it.name }
        assertEquals(Status.BACKED_UP, items["a.jpg"]!!.status)
        assertEquals(5L, items["a.jpg"]!!.dateTaken)
        assertEquals(Status.NAS_ONLY, items["b.jpg"]!!.status)
    }

    @Test fun dateDepuisLeNom() {
        val c = Calendar.getInstance().apply { timeInMillis = Matcher.dateFromName("PXL_20240512_143022123.jpg")!! }
        assertEquals(2024, c.get(Calendar.YEAR)); assertEquals(Calendar.MAY, c.get(Calendar.MONTH))
        assertEquals(12, c.get(Calendar.DAY_OF_MONTH)); assertEquals(14, c.get(Calendar.HOUR_OF_DAY))
        assertTrue(Matcher.dateFromName("Screenshot_2024-05-12-14-30-22-123_com.app.jpg") != null)
        assertNull(Matcher.dateFromName("IMG_1234.HEIC"))
    }

    @Test fun analyseReponsesFileStation() {
        val ok = SynologyClient.parseBody(
            """{"data":{"files":[{"isdir":false,"name":"a.jpg","path":"/home/Drive/a.jpg",
               "additional":{"size":1234,"time":{"atime":1,"crtime":2,"ctime":3,"mtime":4}}}],"offset":0,"total":1},"success":true}"""
        )
        assertTrue(ok.success)
        val e = SynologyClient.entry((ok.data!!["files"] as kotlinx.serialization.json.JsonArray)[0] as kotlinx.serialization.json.JsonObject)
        assertEquals(1234L, e.size); assertEquals(4L, e.mtime); assertEquals("/home/Drive/a.jpg", e.path)
        val err = SynologyClient.parseBody("""{"error":{"code":119},"success":false}""")
        assertEquals(119, err.errorCode)
    }
}
