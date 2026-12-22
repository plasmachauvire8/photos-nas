package eu.chauvire.nasphotos.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.BottomAppBarScrollBehavior
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import eu.chauvire.nasphotos.data.GalleryItem
import eu.chauvire.nasphotos.data.Matcher
import eu.chauvire.nasphotos.data.VISION_DONE
import androidx.compose.runtime.collectAsState
import eu.chauvire.nasphotos.data.TASK_FAILED
import eu.chauvire.nasphotos.data.TASK_RUNNING
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Panneau du bas ouvert depuis la barre d'actions. */
enum class Panel { FILTER, SORT, DISPLAY, AI }

/** Barre d'actions du bas (au pouce) : se cache en faisant défiler vers le bas, revient en remontant. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryBottomBar(
    vm: MainViewModel,
    scrollBehavior: BottomAppBarScrollBehavior,
    searching: Boolean,
    onPanel: (Panel) -> Unit,
    onSearch: () -> Unit,
) {
    val n = vm.query.activeCount
    BottomAppBar(scrollBehavior = scrollBehavior, contentPadding = PaddingValues(0.dp)) {
        NavigationBarItem(
            selected = n > 0, onClick = { onPanel(Panel.FILTER) },
            icon = { BadgedBox(badge = { if (n > 0) Badge { Text("$n") } }) { Icon(Icons.Filled.FilterList, null) } },
            label = { Text("Filtrer") },
        )
        NavigationBarItem(
            selected = vm.display.sort != Sort.DATE_DESC, onClick = { onPanel(Panel.SORT) },
            icon = { Icon(Icons.AutoMirrored.Filled.Sort, null) }, label = { Text("Trier") },
        )
        NavigationBarItem(
            selected = false, onClick = { onPanel(Panel.DISPLAY) },
            icon = { Icon(Icons.Filled.GridView, null) }, label = { Text("Affichage") },
        )
        NavigationBarItem(
            selected = searching || vm.query.search.isNotBlank(), onClick = onSearch,
            icon = { Icon(Icons.Filled.Search, null) }, label = { Text("Rechercher") },
        )
        if (vm.visionAvailable) {
            // pastille : photos en attente de description
            val pending = vm.vision.collectAsState().value.pending
            NavigationBarItem(
                selected = vm.query.ai != null || vm.query.tag != null, onClick = { onPanel(Panel.AI) },
                icon = { BadgedBox(badge = { if (pending > 0) Badge { Text("$pending") } }) { Icon(Icons.Filled.AutoAwesome, null) } },
                label = { Text("IA") },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryPanel(panel: Panel, vm: MainViewModel, all: List<GalleryItem>, backupView: Boolean, count: Int, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 16.dp),
        ) {
            when (panel) {
                Panel.FILTER -> FilterPanel(vm, all, backupView, count, onDismiss)
                Panel.SORT -> SortPanel(vm, onDismiss)
                Panel.DISPLAY -> DisplayPanel(vm)
                Panel.AI -> AiPanel(vm, all, count, onDismiss)
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) = Text(
    text.uppercase(Locale.FRENCH), style = MaterialTheme.typography.labelMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 14.dp, bottom = 4.dp),
)

@Composable
private fun <T> ChoiceChips(options: List<T>, selected: T, label: (T) -> String, enabled: Boolean = true, onPick: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { o ->
            FilterChip(selected = o == selected, enabled = enabled, onClick = { onPick(o) }, label = { Text(label(o)) })
        }
    }
}

@Composable
private fun FilterPanel(vm: MainViewModel, all: List<GalleryItem>, backupView: Boolean, count: Int, onDismiss: () -> Unit) {
    val q = vm.query
    Text("Filtres", style = MaterialTheme.typography.titleLarge)
    SectionTitle("État")
    // dans une collection, tout est sur le NAS : « non sauvegardées » n'a pas de sens
    ChoiceChips(Filter.entries.filter { backupView || it != Filter.NOT_BACKED_UP }, q.status, { it.label }) {
        vm.query = q.copy(status = it)
    }
    SectionTitle("Type")
    ChoiceChips(MediaType.entries, q.type, { it.label }) { vm.query = q.copy(type = it) }
    SectionTitle("Période")
    ChoiceChips(Period.entries, q.period, { it.label }) { vm.query = q.copy(period = it) }

    // catégories trouvées par l'IA, les plus fournies d'abord (comptées sur les photos de cette vue)
    val vision by vm.vision.collectAsState()
    val cats = remember(all, vision) {
        all.mapNotNull { g -> vision[Matcher.key(g.name, g.size)]?.takeIf { it.state == VISION_DONE }?.categorie }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }
    }
    if (cats.isNotEmpty() || q.ai != null) {
        SectionTitle("Contenu (IA)")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = q.ai == null, onClick = { vm.query = q.copy(ai = null) }, label = { Text("Tout") })
            cats.forEach { (c, n) ->
                FilterChip(
                    selected = q.ai == c, onClick = { vm.query = q.copy(ai = c) },
                    label = { Text("${c.replaceFirstChar(Char::titlecase)} ($n)") },
                )
            }
            FilterChip(selected = q.ai == AI_NONE, onClick = { vm.query = q.copy(ai = AI_NONE) }, label = { Text("Non décrites") })
        }
    }

    // dossiers du téléphone, les plus fournis d'abord
    val folders = remember(all) {
        all.mapNotNull { it.local?.relativePath }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
    }
    if (folders.isNotEmpty()) {
        SectionTitle("Dossier du téléphone")
        var more by remember { mutableStateOf(false) }
        val shown = if (more || folders.size <= 8) folders else folders.take(7)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected = q.folder == null, onClick = { vm.query = q.copy(folder = null) }, label = { Text("Tous") })
            (shown + listOfNotNull(q.folder?.takeIf { it !in shown })).forEach { f ->
                FilterChip(selected = q.folder == f, onClick = { vm.query = q.copy(folder = f) }, label = { Text(folderLabel(f)) })
            }
            if (shown.size < folders.size) {
                FilterChip(selected = false, onClick = { more = true }, label = { Text("+ ${folders.size - shown.size}") })
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.End) {
        TextButton(enabled = q.activeCount > 0, onClick = { vm.query = GalleryQuery(search = q.search) }) { Text("Effacer") }
        Spacer(Modifier.size(8.dp))
        Button(onClick = onDismiss) { Text("Voir $count élément(s)") }
    }
}

@Composable
private fun SortPanel(vm: MainViewModel, onDismiss: () -> Unit) {
    Text("Trier", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 6.dp))
    Sort.entries.forEach { s ->
        Row(
            Modifier.fillMaxWidth().clickable { vm.updateDisplay(vm.display.copy(sort = s)); onDismiss() }.padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = vm.display.sort == s, onClick = null, modifier = Modifier.padding(12.dp))
            Text(s.label)
        }
    }
}

@Composable
private fun DisplayPanel(vm: MainViewModel) {
    val d = vm.display
    Text("Affichage", style = MaterialTheme.typography.titleLarge)
    SectionTitle("Vue")
    ChoiceChips(ViewMode.entries, d.mode, { it.label }) { vm.updateDisplay(d.copy(mode = it)) }
    if (d.mode == ViewMode.GRID) {
        SectionTitle("Colonnes")
        ChoiceChips(listOf(3, 4, 5, 6), d.columns, { "$it" }) { vm.updateDisplay(d.copy(columns = it)) }
    }
    SectionTitle("Regrouper par")
    ChoiceChips(Grouping.entries, d.grouping, { it.label }, enabled = d.sort.byDate) { vm.updateDisplay(d.copy(grouping = it)) }
    if (!d.sort.byDate) Text(
        "Regroupement disponible avec le tri par date.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

// ------------------------------------------------------------------ vue liste

private val shortDate = SimpleDateFormat("d MMM yyyy, HH:mm", Locale.FRENCH)

/** Vue liste : miniature, nom, taille, dossier, date, état. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GalleryList(
    vm: MainViewModel,
    list: List<GalleryItem>,
    state: LazyListState,
    taskStates: Map<Long, Int>,
    onOpen: (Int) -> Unit,
) {
    val ctx = LocalContext.current
    val sections = remember(list, vm.display.effectiveGrouping) { sections(list, vm.display.effectiveGrouping) }
    LazyColumn(state = state, modifier = Modifier.fillMaxSize()) {
        sections.forEach { (label, entries) ->
            if (label != null) item(key = "h$label") {
                Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 12.dp, top = 14.dp, bottom = 4.dp))
            }
            items(entries, key = { it.value.key }) { (index, g) ->
                val selected = g.key in vm.selection
                Row(
                    Modifier.fillMaxWidth()
                        .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                        .combinedClickable(
                            onClick = { if (vm.selection.isNotEmpty()) vm.toggle(g) else onOpen(index) },
                            onLongClick = { vm.toggle(g) },
                        )
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(56.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFF22262A))) {
                        AsyncImage(
                            model = remember(g.key) { thumbRequest(ctx, vm.client, g) }, contentDescription = null,
                            contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                        )
                        if (selected) Icon(
                            Icons.Filled.CheckCircle, "Sélectionnée", tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.align(Alignment.Center).background(Color.White, RoundedCornerShape(50)),
                        )
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(g.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                        val where = g.local?.let { folderLabel(it.relativePath) } ?: g.nas?.parent?.substringAfterLast('/') ?: ""
                        Text(
                            listOfNotNull(
                                sizeLabel(g.size), where.ifEmpty { null },
                                if (g.isVideo && g.durationMs > 0) durationLabel(g.durationMs) else null,
                            ).joinToString(" · "),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            shortDate.format(Date(g.dateTaken)),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val progress = vm.restoring[g.key]
                    when {
                        progress != null -> CircularProgressIndicator(progress = { progress }, modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                        else -> when (g.local?.let { taskStates[it.id] }) {
                            null -> StatusBadge(g.status, size = 16.dp)
                            TASK_FAILED -> Icon(Icons.Filled.ErrorOutline, "Échec de l'envoi", tint = MaterialTheme.colorScheme.error)
                            TASK_RUNNING -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = ColorNasOnly)
                            else -> Icon(Icons.Filled.CloudUpload, "En file d'envoi", tint = ColorNasOnly)
                        }
                    }
                }
            }
        }
        // place pour la barre du bas
        item { Spacer(Modifier.navigationBarsPadding().size(8.dp)) }
    }
}
