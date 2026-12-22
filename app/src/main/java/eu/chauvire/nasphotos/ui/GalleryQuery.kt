package eu.chauvire.nasphotos.ui

import eu.chauvire.nasphotos.data.GalleryItem
import eu.chauvire.nasphotos.data.Matcher
import eu.chauvire.nasphotos.data.VISION_DONE
import eu.chauvire.nasphotos.data.VisionIndex
import eu.chauvire.nasphotos.data.normalizeSearch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

enum class MediaType(val label: String) { ALL("Tout"), PHOTOS("Photos"), VIDEOS("Vidéos") }

enum class Period(val label: String, val days: Int) {
    ALL("Toutes dates", 0), WEEK("7 jours", 7), MONTH("30 jours", 30), YEAR("12 mois", 365),
}

enum class Sort(val label: String) {
    DATE_DESC("Plus récentes d'abord"), DATE_ASC("Plus anciennes d'abord"), SIZE("Plus lourdes d'abord"), NAME("Nom (A → Z)");
    val byDate get() = this == DATE_DESC || this == DATE_ASC
}

enum class Grouping(val label: String) { DAY("Jour"), MONTH("Mois"), YEAR("Année"), NONE("Aucun") }

enum class ViewMode(val label: String) { GRID("Grille"), LIST("Liste") }

/** Filtres de la galerie (non mémorisés : on repart de « tout » à chaque ouverture). */
data class GalleryQuery(
    val status: Filter = Filter.ALL,
    val type: MediaType = MediaType.ALL,
    val folder: String? = null, // RELATIVE_PATH d'un dossier du téléphone
    val period: Period = Period.ALL,
    val search: String = "",
    /** Analyse IA : null = tout, [AI_NONE] = photos pas encore décrites, sinon une catégorie. */
    val ai: String? = null,
    /** Mot-clé exact trouvé par l'IA (menu IA). */
    val tag: String? = null,
) {
    /** Filtres actifs (pastille du bouton « Filtrer »), recherche non comprise. */
    val activeCount get() = listOf(status != Filter.ALL, type != MediaType.ALL, folder != null, period != Period.ALL, ai != null, tag != null).count { it }

    /** Libellés des filtres actifs (sous-titre de la barre du haut). */
    fun labels(): List<String> = buildList {
        if (status != Filter.ALL) add(status.label)
        if (type != MediaType.ALL) add(type.label)
        folder?.let { add(folderLabel(it)) }
        if (period != Period.ALL) add(period.label)
        ai?.let { add(if (it == AI_NONE) "Non décrites" else it.replaceFirstChar(Char::titlecase)) }
        tag?.let { add("#$it") }
        if (search.isNotBlank()) add("« ${search.trim()} »")
    }

    /** Mots recherchés, sans accents ni casse : chacun doit apparaître (nom, dossier ou description par l'IA). */
    private val terms = normalizeSearch(search).split(' ').filter { it.isNotBlank() }

    fun accepts(g: GalleryItem, now: Long, vision: VisionIndex = VisionIndex.EMPTY): Boolean {
        if (!status.accepts(g)) return false
        if (type == MediaType.PHOTOS && g.isVideo || type == MediaType.VIDEOS && !g.isVideo) return false
        if (folder != null && g.local?.relativePath != folder) return false
        if (period != Period.ALL && g.dateTaken < now - period.days * DAY_MS) return false
        if (ai != null || tag != null || terms.isNotEmpty()) {
            val v = vision[Matcher.key(g.name, g.size)]?.takeIf { it.state == VISION_DONE }
            if (ai == AI_NONE && (v != null || g.isVideo)) return false
            if (ai != null && ai != AI_NONE && v?.categorie != ai) return false
            if (tag != null && v?.tagList?.contains(tag) != true) return false
            if (terms.isNotEmpty()) {
                val text = normalizeSearch("${g.name} ${g.local?.relativePath.orEmpty()} ${g.nas?.path.orEmpty()}") +
                    " " + vision.text(Matcher.key(g.name, g.size)).orEmpty()
                if (terms.any { it !in text }) return false
            }
        }
        return true
    }
}

const val AI_NONE = "\u0000aucune"

/** Réglages d'affichage, mémorisés. */
data class DisplayPrefs(
    val sort: Sort = Sort.DATE_DESC,
    val grouping: Grouping = Grouping.MONTH,
    val mode: ViewMode = ViewMode.GRID,
    val columns: Int = 4,
) {
    /** Regroupement réellement appliqué : seulement avec un tri par date. */
    val effectiveGrouping get() = if (sort.byDate) grouping else Grouping.NONE
}

private const val DAY_MS = 24L * 3600 * 1000

fun folderLabel(relativePath: String) = relativePath.trimEnd('/').substringAfterLast('/').ifEmpty { "racine" }

/** Liste affichée : filtrée puis triée (la galerie arrive triée par date décroissante). */
fun applyQuery(all: List<GalleryItem>, q: GalleryQuery, sort: Sort, now: Long, vision: VisionIndex = VisionIndex.EMPTY): List<GalleryItem> {
    val l = all.filter { q.accepts(it, now, vision) }
    return when (sort) {
        Sort.DATE_DESC -> l.sortedByDescending { it.dateTaken }
        Sort.DATE_ASC -> l.sortedBy { it.dateTaken }
        Sort.SIZE -> l.sortedByDescending { it.size }
        Sort.NAME -> l.sortedBy { it.name.lowercase() }
    }
}

private val dayFmt = SimpleDateFormat("EEEE d MMMM yyyy", Locale.FRENCH)

/** En-tête de section d'une date ; null = pas d'en-têtes. */
fun groupLabel(ms: Long, g: Grouping): String? = when (g) {
    Grouping.DAY -> dayFmt.format(Date(ms)).replaceFirstChar { it.titlecase(Locale.FRENCH) }
    Grouping.MONTH -> monthLabel(ms)
    Grouping.YEAR -> Calendar.getInstance().apply { timeInMillis = ms }.get(Calendar.YEAR).toString()
    Grouping.NONE -> null
}

/**
 * Sections consécutives de la liste (titre, éléments avec leur index dans la liste plate, qui sert à ouvrir
 * la visionneuse au bon endroit). Liste triée par date : chaque section est d'un seul tenant.
 */
fun sections(list: List<GalleryItem>, g: Grouping): List<Pair<String?, List<IndexedValue<GalleryItem>>>> {
    if (g == Grouping.NONE) return listOf(null to list.withIndex().toList())
    val out = ArrayList<Pair<String?, MutableList<IndexedValue<GalleryItem>>>>()
    for (iv in list.withIndex()) {
        val label = groupLabel(iv.value.dateTaken, g)
        if (out.isEmpty() || out.last().first != label) out += label to mutableListOf()
        out.last().second += iv
    }
    return out
}
