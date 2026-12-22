package eu.chauvire.nasphotos

import eu.chauvire.nasphotos.data.LocalItem
import eu.chauvire.nasphotos.data.Matcher
import eu.chauvire.nasphotos.data.NasFile
import eu.chauvire.nasphotos.data.VISION_DONE
import eu.chauvire.nasphotos.data.VISION_SENT
import eu.chauvire.nasphotos.data.VisionIndex
import eu.chauvire.nasphotos.data.VisionRow
import eu.chauvire.nasphotos.ui.AI_NONE
import eu.chauvire.nasphotos.ui.Filter
import eu.chauvire.nasphotos.ui.GalleryQuery
import eu.chauvire.nasphotos.ui.Grouping
import eu.chauvire.nasphotos.ui.MediaType
import eu.chauvire.nasphotos.ui.Period
import eu.chauvire.nasphotos.ui.Sort
import eu.chauvire.nasphotos.ui.applyQuery
import eu.chauvire.nasphotos.ui.sections
import org.junit.Assert.assertEquals
import org.junit.Test

class GalleryQueryTest {
    private val day = 24L * 3600 * 1000
    private val now = 1_000 * day

    private fun local(id: Long, name: String, size: Long, dir: String, date: Long, mime: String = "image/jpeg") =
        LocalItem(id, "content://x/$id", name, size, date, mime, dir, 1, 1, 0)

    private val items = Matcher.merge(
        locals = listOf(
            local(1, "a.jpg", 10, "DCIM/Camera/", now - 2 * day),
            local(2, "clip.mp4", 500, "DCIM/Camera/", now - 40 * day, "video/mp4"),
            local(3, "IMG-WA0001.jpg", 30, "WhatsApp/Media/", now - 3 * day),
        ),
        nas = listOf(NasFile(0, "/home/Drive/Photos/a.jpg", "/home/Drive/Photos", "a.jpg", 10, 0)),
        metas = emptyMap(),
    )

    private fun names(q: GalleryQuery, sort: Sort = Sort.DATE_DESC) = applyQuery(items, q, sort, now).map { it.name }

    @Test fun rechercheEtCategoriesIA() {
        val v = VisionIndex(listOf(
            VisionRow(Matcher.key("a.jpg", 10), VISION_DONE, description = "Un chien sur la plage en été",
                categorie = "animaux", tags = "chien, plage, été"),
            VisionRow(Matcher.key("IMG-WA0001.jpg", 30), VISION_SENT),
        ))
        fun n(q: GalleryQuery) = applyQuery(items, q, Sort.DATE_DESC, now, v).map { it.name }
        // contenu, sans accents ni casse, tous les mots requis (mélange nom de dossier + contenu possible)
        assertEquals(listOf("a.jpg"), n(GalleryQuery(search = "CHIEN ete")))
        assertEquals(listOf("a.jpg"), n(GalleryQuery(search = "camera plage")))
        assertEquals(emptyList<String>(), n(GalleryQuery(search = "chien chat")))
        assertEquals(listOf("a.jpg"), n(GalleryQuery(ai = "animaux")))
        // mot-clé exact (menu IA) : « plag » n'est pas un mot-clé
        assertEquals(listOf("a.jpg"), n(GalleryQuery(tag = "plage")))
        assertEquals(emptyList<String>(), n(GalleryQuery(tag = "plag")))
        // non décrites : en attente comprise, vidéos exclues (jamais analysées)
        assertEquals(listOf("IMG-WA0001.jpg"), n(GalleryQuery(ai = AI_NONE)))
    }

    @Test fun filtres() {
        assertEquals(listOf("IMG-WA0001.jpg", "clip.mp4"), names(GalleryQuery(status = Filter.NOT_BACKED_UP)))
        assertEquals(listOf("clip.mp4"), names(GalleryQuery(type = MediaType.VIDEOS)))
        assertEquals(listOf("a.jpg", "IMG-WA0001.jpg"), names(GalleryQuery(period = Period.WEEK)))
        assertEquals(listOf("IMG-WA0001.jpg"), names(GalleryQuery(folder = "WhatsApp/Media/")))
        // recherche sur le nom ou le dossier, sans casse
        assertEquals(listOf("IMG-WA0001.jpg"), names(GalleryQuery(search = "whatsapp")))
        assertEquals(listOf("clip.mp4"), names(GalleryQuery(search = "CLIP")))
    }

    @Test fun tris() {
        assertEquals(listOf("clip.mp4", "IMG-WA0001.jpg", "a.jpg"), names(GalleryQuery(), Sort.DATE_ASC))
        assertEquals(listOf("clip.mp4", "IMG-WA0001.jpg", "a.jpg"), names(GalleryQuery(), Sort.SIZE))
        assertEquals(listOf("a.jpg", "clip.mp4", "IMG-WA0001.jpg"), names(GalleryQuery(), Sort.NAME))
    }

    @Test fun compteEtLibelles() {
        val q = GalleryQuery(status = Filter.NOT_BACKED_UP, type = MediaType.VIDEOS, search = "x")
        assertEquals(2, q.activeCount)
        assertEquals(listOf("Non sauvegardées", "Vidéos", "« x »"), q.labels())
    }

    @Test fun sectionsGardentLIndexPlat() {
        val list = applyQuery(items, GalleryQuery(), Sort.DATE_DESC, now)
        val none = sections(list, Grouping.NONE)
        assertEquals(1, none.size)
        assertEquals(null, none[0].first)
        val byDay = sections(list, Grouping.DAY)
        assertEquals(3, byDay.size)
        assertEquals(listOf(0, 1, 2), byDay.flatMap { s -> s.second.map { it.index } })
    }
}
