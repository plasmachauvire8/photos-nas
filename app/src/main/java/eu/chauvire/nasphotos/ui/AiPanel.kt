package eu.chauvire.nasphotos.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import eu.chauvire.nasphotos.data.GalleryItem
import eu.chauvire.nasphotos.data.Matcher
import eu.chauvire.nasphotos.data.VISION_DONE
import eu.chauvire.nasphotos.data.VISION_ERROR
import eu.chauvire.nasphotos.data.VISION_SENT
import eu.chauvire.nasphotos.data.VISION_TO_SEND
import eu.chauvire.nasphotos.data.normalizeSearch
import java.util.Locale

/** Photos de la vue selon leur état d'analyse (vidéos exclues : jamais analysées). */
private class AiStats(val done: List<GalleryItem>, val pending: Int, val errors: List<GalleryItem>, val missing: List<GalleryItem>) {
    val photos get() = done.size + pending + errors.size + missing.size
}

/**
 * Menu IA : avancement de l'analyse de la vue, recherche dans le contenu, catégories et mots-clés trouvés,
 * envoi des photos pas encore décrites.
 */
@Composable
fun AiPanel(vm: MainViewModel, all: List<GalleryItem>, count: Int, onDismiss: () -> Unit) {
    val q = vm.query
    val vision by vm.vision.collectAsState()
    val stats = remember(all, vision) {
        val done = ArrayList<GalleryItem>(); val errors = ArrayList<GalleryItem>(); val missing = ArrayList<GalleryItem>()
        var pending = 0
        for (g in all) {
            if (g.isVideo) continue
            when (vision[Matcher.key(g.name, g.size)]?.state) {
                VISION_DONE -> done += g
                VISION_TO_SEND, VISION_SENT -> pending++
                VISION_ERROR -> errors += g
                else -> missing += g
            }
        }
        AiStats(done, pending, errors, missing)
    }
    var confirmDescribe by remember { mutableStateOf(false) }

    Text("Analyse IA", style = MaterialTheme.typography.titleLarge)
    Text(
        if (!vm.visionAvailable) "Désactivée. À configurer dans Réglages du NAS › IA et journal (Gemini, Claude, OpenAI, autre…)."
        else "${stats.done.size} décrite(s) sur ${stats.photos} photo(s)" +
            (if (stats.pending > 0) " · ${stats.pending} en attente" else "") +
            (if (stats.errors.isNotEmpty()) " · ${stats.errors.size} en échec" else ""),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (vm.visionAvailable) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
        AssistChip(
            onClick = { vm.syncVision(manual = true) }, label = { Text("Actualiser") },
            leadingIcon = { Icon(Icons.Filled.Refresh, null, Modifier.size(18.dp)) },
        )
        if (stats.missing.isNotEmpty()) AssistChip(
            onClick = { confirmDescribe = true }, label = { Text("Décrire les non décrites (${stats.missing.size})") },
            leadingIcon = { Icon(Icons.Filled.AutoAwesome, null, Modifier.size(18.dp)) },
        )
        if (stats.errors.isNotEmpty()) AssistChip(
            onClick = { vm.describe(stats.errors) }, label = { Text("Réessayer les échecs (${stats.errors.size})") },
        )
    }

    // ------------------------------------------------------------ recherche dans le contenu
    SectionLabel("Rechercher")
    var text by remember { mutableStateOf(q.search) }
    val apply = { vm.query = q.copy(search = text.trim()); vm.onSearch(text) { count }; onDismiss() }
    OutlinedTextField(
        value = text, onValueChange = { text = it }, singleLine = true,
        placeholder = { Text("plage, chien, anniversaire…") },
        leadingIcon = { Icon(Icons.Filled.Search, null) },
        trailingIcon = { if (text.isNotEmpty()) IconButton(onClick = { text = "" }) { Icon(Icons.Filled.Close, "Effacer") } },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { apply() }),
        modifier = Modifier.fillMaxWidth(),
    )
    Text(
        "Tous les mots doivent apparaître (nom, dossier, description, mots-clés, texte lu), sans tenir compte des accents.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    // ------------------------------------------------------------ catégories
    val cats = remember(stats) {
        stats.done.mapNotNull { vision[Matcher.key(it.name, it.size)]?.categorie }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
    }
    if (cats.isNotEmpty()) {
        SectionLabel("Catégories")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            cats.forEach { (c, n) ->
                FilterChip(
                    selected = q.ai == c, onClick = { vm.query = q.copy(ai = if (q.ai == c) null else c) },
                    label = { Text("${c.replaceFirstChar { it.titlecase(Locale.FRENCH) }} ($n)") },
                )
            }
            if (stats.missing.isNotEmpty()) FilterChip(
                selected = q.ai == AI_NONE, onClick = { vm.query = q.copy(ai = if (q.ai == AI_NONE) null else AI_NONE) },
                label = { Text("Non décrites (${stats.missing.size})") },
            )
        }
    }

    // ------------------------------------------------------------ mots-clés (de la catégorie choisie, s'il y en a une)
    val tags = remember(stats, q.ai) {
        stats.done.mapNotNull { vision[Matcher.key(it.name, it.size)] }
            .filter { q.ai == null || q.ai == AI_NONE || it.categorie == q.ai }
            .flatMap { it.tagList }.groupingBy { it }.eachCount().entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
    }
    if (tags.isNotEmpty()) {
        SectionLabel("Mots-clés (${tags.size})")
        var find by remember { mutableStateOf("") }
        var showAll by remember { mutableStateOf(false) }
        OutlinedTextField(
            value = find, onValueChange = { find = it }, singleLine = true,
            placeholder = { Text("Chercher un mot-clé") }, modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
        )
        val needle = normalizeSearch(find.trim())
        val matching = if (needle.isEmpty()) tags else tags.filter { needle in normalizeSearch(it.key) }
        val shown = if (showAll || needle.isNotEmpty()) matching else matching.take(TAGS_SHOWN)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            // mot-clé choisi toujours visible, même hors des plus fréquents
            val selected = q.tag?.takeIf { t -> shown.none { it.key == t } }
            if (selected != null) FilterChip(selected = true, onClick = { vm.query = q.copy(tag = null) }, label = { Text("#$selected") })
            shown.forEach { (t, n) ->
                FilterChip(
                    selected = q.tag == t, onClick = { vm.query = q.copy(tag = if (q.tag == t) null else t) },
                    label = { Text("$t ($n)") },
                )
            }
            if (shown.size < matching.size) FilterChip(
                selected = false, onClick = { showAll = true }, label = { Text("Tout afficher (+${matching.size - shown.size})") },
            )
        }
        if (matching.isEmpty()) Text("Aucun mot-clé ne correspond.", style = MaterialTheme.typography.bodySmall)
    } else if (vm.visionAvailable && stats.done.isEmpty()) {
        Text(
            "Aucune photo décrite dans cette vue. Sélectionner des photos puis ✨, ou « Décrire les non décrites ».",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 12.dp),
        )
    }

    Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        TextButton(
            enabled = q.ai != null || q.tag != null || q.search.isNotEmpty(),
            onClick = { text = ""; vm.query = q.copy(ai = null, tag = null, search = "") },
        ) { Text("Effacer") }
        Spacer(Modifier.size(8.dp))
        Button(onClick = { if (text.trim() != q.search) apply() else onDismiss() }) { Text("Voir $count élément(s)") }
    }

    if (confirmDescribe) {
        // les plus récentes d'abord ; au-delà, un nouveau passage pourra prendre la suite
        val todo = stats.missing.sortedByDescending { it.dateTaken }.take(MAX_DESCRIBE)
        AlertDialog(
            onDismissRequest = { confirmDescribe = false },
            title = { Text("Décrire ${todo.size} photo(s) ?") },
            text = {
                Text(
                    "Chaque photo part réduite (1024 px) vers ${vm.aiConfig.provider.label}" +
                        (if (vm.aiConfig.model.isNotBlank()) " (${vm.aiConfig.model})" else "") +
                        ", avec votre clé d'API : quelques secondes par photo, facturées selon votre offre." +
                        if (stats.missing.size > todo.size) "\n\nLes $MAX_DESCRIBE plus récentes d'abord, sur ${stats.missing.size}." else "",
                )
            },
            confirmButton = { TextButton(onClick = { confirmDescribe = false; vm.describe(todo) }) { Text("Décrire") } },
            dismissButton = { TextButton(onClick = { confirmDescribe = false }) { Text("Annuler") } },
        )
    }
}

@Composable
private fun SectionLabel(text: String) = Text(
    text.uppercase(Locale.FRENCH), style = MaterialTheme.typography.labelMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
)

private const val TAGS_SHOWN = 40
/** Photos envoyées d'un coup par « Décrire les non décrites » (la file du serveur est bornée à 3000). */
private const val MAX_DESCRIBE = 500
