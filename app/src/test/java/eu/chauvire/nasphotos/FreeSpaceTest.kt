package eu.chauvire.nasphotos

import eu.chauvire.nasphotos.data.FreeSpace
import eu.chauvire.nasphotos.data.LocalItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeSpaceTest {
    @Test fun defaults() {
        listOf(
            "Download/", "DCIM/Camera/", "Pictures/Screenshots/", "DCIM/Screenshots/", "Pictures/Snapchat/",
            "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/", "Pictures/Messenger/", "Pictures/Instagram/",
        ).forEach { assertTrue(it, FreeSpace.isDefault(it)) }
        listOf("Pictures/", "DCIM/OneDrive/", "Pictures/Telegram/", "").forEach { assertFalse(it, FreeSpace.isDefault(it)) }
    }

    @Test fun nouveauDossierParDefautAncienSelonChoix() {
        val folders = listOf("DCIM/Camera/", "Download/", "Pictures/Truc/")
        // Download déjà vu et décoché ; Camera jamais vu → défaut (coché)
        val init = FreeSpace.initial(folders, chosen = setOf("Pictures/Truc/"), seen = setOf("Download/", "Pictures/Truc/"))
        assertEquals(setOf("DCIM/Camera/", "Pictures/Truc/"), init)
    }

    @Test fun recentesSurPriseDeVueOuArrivee() {
        val day = 24L * 3600 * 1000
        val now = 100 * day
        fun l(taken: Long, added: Long) = LocalItem(1, "u", "a.jpg", 1, taken, "image/jpeg", "DCIM/Camera/", 1, 1, 0, added)
        assertTrue(FreeSpace.isRecent(l(now - 6 * day, 0), now, 7))
        assertFalse(FreeSpace.isRecent(l(now - 8 * day, now - 8 * day), now, 7))
        // image WhatsApp reçue hier, prise il y a longtemps
        assertTrue(FreeSpace.isRecent(l(now - 90 * day, now - day), now, 7))
        // 0 jour : rien n'est conservé
        assertFalse(FreeSpace.isRecent(l(now, now), now, 0))
    }

    @Test fun memoriseSansOublierLesAbsents() {
        val (chosen, seen) = FreeSpace.remember(
            shown = listOf("DCIM/Camera/", "Download/"), selected = setOf("Download/"),
            chosen = setOf("DCIM/Camera/", "Pictures/Absent/"), seen = setOf("Pictures/Absent/"),
        )
        assertEquals(setOf("Download/", "Pictures/Absent/"), chosen)
        assertEquals(setOf("DCIM/Camera/", "Download/", "Pictures/Absent/"), seen)
    }
}
