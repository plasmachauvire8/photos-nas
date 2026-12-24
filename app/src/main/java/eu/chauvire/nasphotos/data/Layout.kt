package eu.chauvire.nasphotos.data

import java.util.Calendar

/**
 * Rangement des photos sur le NAS, appris sur ce que Synology Drive a déjà sauvegardé.
 *
 * Un modèle est un chemin du NAS où {yyyy}, {MM} et {M} sont remplacés par l'année / le mois de prise de vue,
 * ex. « /home/Drive/Photos/Camera/{yyyy}/{MM} ». Il est appris pour chaque dossier du téléphone.
 */
object Layout {
    private val SUFFIXES = listOf(
        "/%04d/%02d" to "/{yyyy}/{MM}",
        "/%04d-%02d" to "/{yyyy}-{MM}",
        "/%04d/%d" to "/{yyyy}/{M}",
        "/%04d" to "/{yyyy}",
    )

    private fun ym(ms: Long) = Calendar.getInstance().apply { timeInMillis = ms }
        .let { it.get(Calendar.YEAR) to it.get(Calendar.MONTH) + 1 }

    /** Modèle déduit d'une photo sauvegardée : son dossier NAS où l'année / le mois redeviennent des variables. */
    fun patternOf(nasParent: String, dateTaken: Long): String {
        val (y, m) = ym(dateTaken)
        for ((fmt, token) in SUFFIXES) {
            val suffix = if (fmt.count { it == '%' } == 2) fmt.format(y, m) else fmt.format(y)
            if (nasParent.endsWith(suffix)) return nasParent.removeSuffix(suffix) + token
        }
        return nasParent
    }

    /** Modèle le plus fréquent pour chaque dossier du téléphone (clé : RELATIVE_PATH, ex. « DCIM/Camera/ »). */
    fun learn(items: List<GalleryItem>): Map<String, String> =
        items.filter { it.status == Status.BACKED_UP && it.local != null && it.nas != null }
            .groupBy { it.local!!.relativePath }
            .mapValues { (_, list) ->
                list.groupingBy { patternOf(it.nas!!.parent, it.local!!.dateTaken) }.eachCount()
                    .maxByOrNull { it.value }!!.key
            }

    /**
     * Modèle pour un dossier jamais sauvegardé : même structure que les dossiers déjà appris
     * (<racine>/<nom du dossier>/{yyyy}/{MM} par défaut).
     */
    fun defaultPattern(localFolder: String, root: String, learned: Map<String, String>): String {
        val album = localFolder.trimEnd('/').substringAfterLast('/').ifEmpty { "Divers" }
        val tail = learned.values.mapNotNull { p -> SUFFIXES.map { it.second }.firstOrNull { p.endsWith(it) } }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: "/{yyyy}/{MM}"
        return root.trimEnd('/') + "/" + album + tail
    }

    fun patternFor(localFolder: String, root: String, learned: Map<String, String>) =
        learned[localFolder] ?: defaultPattern(localFolder, root, learned)

    fun resolve(pattern: String, dateTaken: Long): String {
        val (y, m) = ym(dateTaken)
        return pattern.replace("{yyyy}", "%04d".format(y)).replace("{MM}", "%02d".format(m)).replace("{M}", "$m")
    }

    /** Nom libre dans le dossier : « IMG.jpg » → « IMG (1).jpg », comme Synology Drive en cas de conflit. */
    fun uniqueName(name: String, taken: Set<String>): String {
        val lower = taken.map { it.lowercase() }.toSet()
        if (name.lowercase() !in lower) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot)
        val ext = name.substring(dot)
        var i = 1
        while ("$base ($i)$ext".lowercase() in lower) i++
        return "$base ($i)$ext"
    }

    /** Inverse de [uniqueName] : « IMG (1).jpg » → « IMG.jpg » ; null si le nom ne porte pas ce numéro. */
    fun originalName(name: String): String? {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot)
        if (!base.endsWith(')')) return null
        val open = base.lastIndexOf(" (").takeIf { it > 0 } ?: return null
        val number = base.substring(open + 2, base.length - 1)
        if (number.isEmpty() || !number.all { it in '0'..'9' }) return null
        return base.substring(0, open) + name.substring(dot)
    }
}
