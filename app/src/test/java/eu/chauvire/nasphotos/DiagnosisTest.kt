package eu.chauvire.nasphotos

import eu.chauvire.nasphotos.data.Diagnosis
import eu.chauvire.nasphotos.data.LocalItem
import eu.chauvire.nasphotos.data.Matcher
import eu.chauvire.nasphotos.data.NasFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosisTest {
    private fun local(id: Long, name: String, size: Long, dir: String, date: Long) =
        LocalItem(id, "content://x/$id", name, size, date, "image/jpeg", dir, 1, 1, 0)

    private fun nas(name: String, size: Long) = NasFile(0, "/home/Drive/Photos/$name", "/home/Drive/Photos", name, size, 0)

    private val items = Matcher.merge(
        locals = listOf(
            local(1, "a.jpg", 10, "DCIM/Camera/", 100),
            local(2, "b.jpg", 20, "DCIM/Camera/", 200),   // modifiée : taille différente
            local(3, "c.jpg", 30, "DCIM/Camera/", 300),   // plus récente que la dernière sauvegardée
            local(4, "w.jpg", 40, "WhatsApp/Media/", 50), // dossier jamais sauvegardé
            local(5, "x (1).jpg", 10, "Pictures/", 60),   // même taille que a.jpg, autre nom
        ),
        nas = listOf(nas("a.jpg", 10), nas("b.jpg", 21)),
        metas = emptyMap(),
    )

    private fun why(name: String) =
        Diagnosis.explain(items.first { it.name == name }, items, { "d$it" }, { "${it}o" }).joinToString("\n")

    @Test fun statistiquesParDossier() {
        val st = Diagnosis.folderStats(items).associateBy { it.relativePath }
        assertEquals(1, st["DCIM/Camera/"]!!.backedUp)
        assertEquals(3, st["DCIM/Camera/"]!!.total)
        assertEquals(0, st["WhatsApp/Media/"]!!.backedUp)
    }

    @Test fun bilanDossiersSuivis() {
        val sum = Diagnosis.summary(items, setOf("DCIM/Camera/"))
        assertEquals(5, sum.phoneTotal)
        assertEquals(4, sum.notBackedUp)
        assertEquals(3, sum.trackedTotal)
        assertEquals(2, sum.trackedNotBackedUp)
    }

    @Test fun raisons() {
        assertTrue(why("b.jpg"), why("b.jpg").contains("taille diffère"))
        assertTrue(why("c.jpg"), why("c.jpg").contains("Plus récente"))
        assertTrue(why("w.jpg"), why("w.jpg").contains("pas coché"))
        assertTrue(why("x (1).jpg"), why("x (1).jpg").contains("autre nom"))
    }
}
