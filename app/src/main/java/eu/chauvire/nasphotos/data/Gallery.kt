package eu.chauvire.nasphotos.data

import java.util.Calendar

enum class Status {
    NOT_BACKED_UP, // uniquement sur le téléphone
    BACKED_UP,     // sur le téléphone et sur le NAS
    NAS_ONLY,      // copie locale supprimée : affichée depuis le NAS
}

/** Photo ou vidéo de la MediaStore du téléphone. */
data class LocalItem(
    val id: Long,
    val uri: String,
    val name: String,
    val size: Long,
    val dateTaken: Long, // ms
    val mime: String,
    val relativePath: String,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val dateAdded: Long = 0, // ms : arrivée du fichier sur le téléphone (option « nouvelles photos seulement »)
) {
    val isVideo get() = mime.startsWith("video/")
}

data class GalleryItem(
    val key: String,
    val name: String,
    val size: Long,
    val dateTaken: Long,
    val mime: String,
    val durationMs: Long,
    val local: LocalItem?,
    val nas: NasFile?,
    val status: Status,
) {
    val isVideo get() = mime.startsWith("video/")
}

object Matcher {
    /**
     * Une photo locale est « sauvegardée » si le dossier de sauvegarde contient un fichier de même nom (casse ignorée)
     * et de même taille à l'octet près : Synology Drive envoie l'original sans le modifier.
     * Une copie envoyée sous un autre nom (voir [renamedCopies]) compte aussi.
     */
    fun key(name: String, size: Long) = "${name.lowercase()}|$size"

    /**
     * Copies envoyées sous un nom numéroté (« IMG (1).jpg ») parce que « IMG.jpg » était pris par une autre version,
     * rangées sous la clé de la photo d'origine. Sans elles, la photo serait renvoyée à chaque passage : « (2) », « (3) »…
     * Un fichier qui correspond exactement à une photo du téléphone ([localKeys]) est la copie de celle-là, pas d'une autre.
     */
    private fun renamedCopies(nas: List<NasFile>, localKeys: Set<String>): Map<String, List<NasFile>> =
        nas.mapNotNull { n ->
            val original = Layout.originalName(n.name) ?: return@mapNotNull null
            if (key(n.name, n.size) in localKeys) null else key(original, n.size) to n
        }.groupBy({ it.first }, { it.second })

    /** Copie de la photo [name] parmi les fichiers [nas] : même nom de préférence, sinon nom numéroté. */
    fun copyOf(name: String, size: Long, nas: List<NasFile>, localKeys: Set<String>): NasFile? {
        val k = key(name, size)
        return nas.firstOrNull { key(it.name, it.size) == k } ?: renamedCopies(nas, localKeys)[k]?.first()
    }

    fun merge(locals: List<LocalItem>, nas: List<NasFile>, metas: Map<String, LocalMeta>): List<GalleryItem> {
        val nasByKey = nas.groupBy { key(it.name, it.size) }
        val renamed = renamedCopies(nas, locals.mapTo(HashSet()) { key(it.name, it.size) })
        val matched = HashSet<String>()
        val out = ArrayList<GalleryItem>(locals.size + nas.size)
        for (l in locals) {
            val copies = key(l.name, l.size).let { k -> nasByKey[k] ?: renamed[k] }
            val n = copies?.first()
            copies?.forEach { matched += it.path }
            out += GalleryItem(
                key = "L${l.id}", name = l.name, size = l.size, dateTaken = l.dateTaken, mime = l.mime,
                durationMs = l.durationMs, local = l, nas = n,
                status = if (n != null) Status.BACKED_UP else Status.NOT_BACKED_UP,
            )
        }
        for (n in nas) {
            if (n.path in matched) continue
            val m = metas[n.path]
            out += GalleryItem(
                key = "N${n.path}", name = n.name, size = n.size,
                dateTaken = m?.dateTaken ?: dateFromName(n.name) ?: n.mtime * 1000,
                mime = m?.mime ?: Media.mimeOf(n.name), durationMs = m?.durationMs ?: 0,
                local = null, nas = n, status = Status.NAS_ONLY,
            )
        }
        out.sortWith(compareByDescending<GalleryItem> { it.dateTaken }.thenByDescending { it.name })
        return out
    }

    /**
     * Collection supplémentaire : uniquement le contenu du dossier du NAS. Si la photo est aussi sur le téléphone
     * (même nom et même taille), la copie locale est rattachée : elle s'affiche plus vite et peut être supprimée.
     */
    fun collectionItems(locals: List<LocalItem>, nas: List<NasFile>, metas: Map<String, LocalMeta>): List<GalleryItem> {
        val localByKey = locals.groupBy { key(it.name, it.size) }
        return nas.map { n ->
            val l = localByKey[key(n.name, n.size)]?.first()
            val m = metas[n.path]
            GalleryItem(
                key = "C${n.path}", name = n.name, size = n.size,
                dateTaken = l?.dateTaken ?: m?.dateTaken ?: dateFromName(n.name) ?: n.mtime * 1000,
                mime = l?.mime ?: m?.mime ?: Media.mimeOf(n.name), durationMs = l?.durationMs ?: m?.durationMs ?: 0,
                local = l, nas = n, status = if (l != null) Status.BACKED_UP else Status.NAS_ONLY,
            )
        }.sortedWith(compareByDescending<GalleryItem> { it.dateTaken }.thenByDescending { it.name })
    }

    /** Métadonnées à mémoriser pour chaque photo locale déjà sauvegardée (utile après sa suppression locale). */
    fun metasFor(items: List<GalleryItem>): List<LocalMeta> = items.mapNotNull { g ->
        val l = g.local ?: return@mapNotNull null
        val n = g.nas ?: return@mapNotNull null
        LocalMeta(n.path, l.dateTaken, l.relativePath, l.mime, l.width, l.height, l.durationMs)
    }

    private val NAME_DATE = Regex("""(?<!\d)(20\d{2}|19\d{2})-?(\d{2})-?(\d{2})[_\- T]?(\d{2})[.\-]?(\d{2})[.\-]?(\d{2})""")

    /** Date de prise de vue déduite du nom (IMG_20240512_143022.jpg, PXL_20240512_143022123.jpg, Screenshot_2024-05-12-14-30-22…). */
    fun dateFromName(name: String): Long? {
        val m = NAME_DATE.find(name) ?: return null
        val (y, mo, d, h, mi, s) = m.destructured
        val mon = mo.toInt(); val day = d.toInt(); val hr = h.toInt(); val min = mi.toInt(); val sec = s.toInt()
        if (mon !in 1..12 || day !in 1..31 || hr > 23 || min > 59 || sec > 59) return null
        return Calendar.getInstance().apply {
            clear(); set(y.toInt(), mon - 1, day, hr, min, sec)
        }.timeInMillis
    }
}
