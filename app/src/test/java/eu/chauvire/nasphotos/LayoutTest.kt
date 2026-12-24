package eu.chauvire.nasphotos

import eu.chauvire.nasphotos.data.Layout
import eu.chauvire.nasphotos.data.LocalItem
import eu.chauvire.nasphotos.data.Matcher
import eu.chauvire.nasphotos.data.NasFile
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

class LayoutTest {
    private fun ms(y: Int, m: Int) = Calendar.getInstance().apply { clear(); set(y, m - 1, 15, 12, 0) }.timeInMillis

    private fun local(id: Long, name: String, dir: String, date: Long) =
        LocalItem(id, "content://x/$id", name, 10L + id, date, "image/jpeg", dir, 1, 1, 0)

    private fun nas(parent: String, name: String, size: Long) = NasFile(0, "$parent/$name", parent, name, size, 0)

    @Test fun apprendLeRangementDeSynologyDrive() {
        val items = Matcher.merge(
            listOf(
                local(1, "a.jpg", "DCIM/Camera/", ms(2026, 11)),
                local(2, "b.jpg", "DCIM/Camera/", ms(2025, 3)),
                local(3, "s.png", "Pictures/Screenshots/", ms(2024, 7)),
            ),
            listOf(
                nas("/home/Drive/Photos/Camera/2026/11", "a.jpg", 11),
                nas("/home/Drive/Photos/Camera/2025/03", "b.jpg", 12),
                nas("/home/Drive/Photos/Screenshots/2024/07", "s.png", 13),
            ),
            emptyMap(),
        )
        val learned = Layout.learn(items)
        assertEquals("/home/Drive/Photos/Camera/{yyyy}/{MM}", learned["DCIM/Camera/"])
        assertEquals("/home/Drive/Photos/Screenshots/{yyyy}/{MM}", learned["Pictures/Screenshots/"])
        // dossier jamais sauvegardé : même structure, nommé d'après le dossier du téléphone
        val snap = Layout.patternFor("Pictures/Snapchat/", "/home/Drive/Photos", learned)
        assertEquals("/home/Drive/Photos/Snapchat/{yyyy}/{MM}", snap)
        assertEquals("/home/Drive/Photos/Snapchat/2023/01", Layout.resolve(snap, ms(2023, 1)))
    }

    @Test fun nomLibre() {
        assertEquals("IMG.jpg", Layout.uniqueName("IMG.jpg", setOf("autre.jpg")))
        assertEquals("IMG (2).jpg", Layout.uniqueName("IMG.jpg", setOf("img.JPG", "IMG (1).jpg")))
    }

    @Test fun nomDOrigine() {
        for (name in listOf("IMG.jpg", "a.b.png", "sans extension", "IMG (1).jpg")) {
            assertEquals(name, Layout.originalName(Layout.uniqueName(name, setOf(name))))
        }
        assertEquals("IMG.jpg", Layout.originalName("IMG (12).jpg"))
        for (name in listOf("IMG.jpg", "IMG(1).jpg", "IMG ().jpg", "IMG (été).jpg", "IMG (1)a.jpg", " (1).jpg")) {
            assertEquals(null, Layout.originalName(name))
        }
    }
}
