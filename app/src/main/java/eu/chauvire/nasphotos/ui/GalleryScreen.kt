package eu.chauvire.nasphotos.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhonelinkErase
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.BottomAppBarDefaults
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.layout.width
import eu.chauvire.nasphotos.data.FreeSpace
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.HorizontalDivider
import eu.chauvire.nasphotos.data.BACKUP_COLLECTION
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.QueryStats
import eu.chauvire.nasphotos.data.Diagnosis
import eu.chauvire.nasphotos.data.FolderStat
import eu.chauvire.nasphotos.data.GalleryItem
import eu.chauvire.nasphotos.data.TASK_FAILED
import eu.chauvire.nasphotos.data.TASK_RUNNING
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.AutoAwesome
import eu.chauvire.nasphotos.data.Status

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(
    vm: MainViewModel,
    gridState: LazyGridState,
    listState: LazyListState,
    snackbar: SnackbarHostState,
    onOpen: (index: Int) -> Unit,
    onSettings: () -> Unit,
    onBackup: () -> Unit,
    onQueue: () -> Unit,
) {
    val all by vm.items.collectAsState()
    val current by vm.collection.collectAsState()
    val collections by vm.collections.collectAsState()
    val backupView = current == BACKUP_COLLECTION
    val tasks by vm.tasks.collectAsState()
    val taskStates = remember(tasks) { tasks.associate { it.localId to it.state } }
    val upload by vm.repo.uploadProgress.collectAsState()
    var picker by remember { mutableStateOf(false) }
    val vision by vm.vision.collectAsState()
    val list = remember(all, vm.query, vm.display.sort, vision) { vm.visible(all, vision) }
    val selecting = vm.selection.isNotEmpty()
    var menu by remember { mutableStateOf(false) }
    var freeSpace by remember { mutableStateOf<List<GalleryItem>?>(null) }
    var analysis by remember { mutableStateOf(false) }
    var panel by remember { mutableStateOf<Panel?>(null) }
    var searching by remember { mutableStateOf(vm.query.search.isNotEmpty()) }
    val bottomScroll = BottomAppBarDefaults.exitAlwaysScrollBehavior()
    val closeSearch = { searching = false; vm.query = vm.query.copy(search = "") }
    BackHandler(enabled = searching && !selecting) { closeSearch() }

    Scaffold(
        modifier = Modifier.nestedScroll(bottomScroll.nestedScrollConnection),
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (!selecting) GalleryBottomBar(
                vm, bottomScroll, searching,
                onPanel = { panel = it },
                onSearch = { if (searching) closeSearch() else { searching = true; vm.syncVision() } },
            )
        },
        topBar = {
            if (selecting) {
                val sel = vm.selectedItems()
                TopAppBar(
                    navigationIcon = { IconButton(onClick = vm::clearSelection) { Icon(Icons.Filled.Close, "Annuler") } },
                    title = { Text("${vm.selection.size} sélectionnée(s)") },
                    actions = {
                        IconButton(onClick = { vm.selectAll(list) }) { Icon(Icons.Filled.SelectAll, "Tout sélectionner") }
                        val sharing = vm.sharing
                        if (sharing != null) CircularProgressIndicator(
                            progress = { sharing }, strokeWidth = 2.dp, modifier = Modifier.padding(12.dp).size(24.dp),
                        )
                        else IconButton(onClick = { vm.share(sel) }) { Icon(Icons.Filled.Share, "Partager") }
                        if (vm.visionAvailable && sel.any { !it.isVideo }) {
                            IconButton(onClick = { vm.describe(sel) }) { Icon(Icons.Filled.AutoAwesome, "Décrire avec l'IA") }
                        }
                        if (sel.any { it.status == Status.NOT_BACKED_UP }) {
                            IconButton(onClick = { vm.upload(sel) }) { Icon(Icons.Filled.CloudUpload, "Envoyer vers le NAS") }
                        }
                        if (sel.any { it.status == Status.NAS_ONLY }) {
                            IconButton(onClick = { vm.restore(sel) }) { Icon(Icons.Filled.Download, "Remettre sur le téléphone") }
                        }
                        if (sel.any { it.status == Status.BACKED_UP }) {
                            IconButton(onClick = { vm.deleteLocal(sel) }) { Icon(Icons.Filled.PhonelinkErase, "Supprimer la copie locale") }
                        }
                    },
                )
            } else if (searching) {
                // recherche par nom de fichier ou de dossier
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                TopAppBar(
                    navigationIcon = { IconButton(onClick = closeSearch) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Fermer la recherche") } },
                    title = {
                        TextField(
                            value = vm.query.search,
                            onValueChange = { s ->
                                vm.query = vm.query.copy(search = s)
                                vm.onSearch(s) { vm.visible(all, vision).size }
                            },
                            placeholder = { Text(if (vm.visionAvailable) "Nom, dossier, contenu…" else "Nom, dossier…") },
                            singleLine = true,
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                            ),
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                        )
                    },
                    actions = {
                        Text("${list.size}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(end = 8.dp))
                        if (vm.query.search.isNotEmpty()) IconButton(onClick = { vm.query = vm.query.copy(search = "") }) {
                            Icon(Icons.Filled.Close, "Effacer")
                        }
                    },
                )
            } else {
                TopAppBar(
                    title = {
                        // titre = sélecteur de vue : téléphone + sauvegarde, ou une collection du NAS
                        Column(Modifier.clickable { picker = true }) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    if (backupView) "Photos NAS" else collections.firstOrNull { it.id == current }?.name ?: "Collection",
                                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                                )
                                Icon(Icons.Filled.ArrowDropDown, "Changer de collection")
                            }
                            all?.let { a ->
                                val up = a.count { it.status == Status.BACKED_UP }
                                val nas = a.count { it.status == Status.NAS_ONLY }
                                val active = vm.query.labels()
                                Text(
                                    // filtres actifs : ils remplacent le bilan
                                    if (active.isNotEmpty()) (active + "${list.size}").joinToString(" · ")
                                    else if (backupView) "$up sauvegardées · $nas NAS seul"
                                    else "${a.size} photos · $up aussi sur le téléphone",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (active.isNotEmpty()) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            DropdownMenu(expanded = picker, onDismissRequest = { picker = false }) {
                                DropdownMenuItem(
                                    text = { Text("Téléphone et sauvegarde") },
                                    leadingIcon = { Icon(Icons.Filled.PhoneAndroid, null) },
                                    trailingIcon = { if (backupView) Icon(Icons.Filled.Check, null) },
                                    onClick = { picker = false; vm.openCollection(BACKUP_COLLECTION) },
                                )
                                collections.forEach { c ->
                                    DropdownMenuItem(
                                        text = { Text(c.name) },
                                        leadingIcon = { Icon(Icons.Filled.PhotoLibrary, null) },
                                        trailingIcon = { if (current == c.id) Icon(Icons.Filled.Check, null) },
                                        onClick = { picker = false; vm.openCollection(c.id) },
                                    )
                                }
                                HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text("Gérer les collections…") },
                                    leadingIcon = { Icon(Icons.Filled.Settings, null) },
                                    onClick = { picker = false; onSettings() },
                                )
                            }
                        }
                    },
                    actions = {
                        if (vm.scanning) CircularProgressIndicator(Modifier.size(24.dp).padding(2.dp), strokeWidth = 2.dp)
                        else IconButton(onClick = { vm.refresh() }) { Icon(Icons.Filled.Refresh, "Actualiser") }
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "Menu") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Libérer de l'espace") }, onClick = {
                                menu = false
                                freeSpace = all.orEmpty().filter { it.status == Status.BACKED_UP }.distinctBy { it.local!!.id }
                            })
                            DropdownMenuItem(
                                text = { Text("File d'attente" + if (tasks.isNotEmpty()) " (${tasks.size})" else "") },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.List, null) },
                                onClick = { menu = false; onQueue() },
                            )
                            DropdownMenuItem(
                                text = { Text("Sauvegarde automatique") },
                                leadingIcon = { Icon(Icons.Filled.CloudUpload, null) },
                                onClick = { menu = false; onBackup() },
                            )
                            if (backupView) DropdownMenuItem(
                                text = { Text("Analyse par dossier") },
                                leadingIcon = { Icon(Icons.Filled.QueryStats, null) },
                                onClick = { menu = false; analysis = true },
                            )
                            DropdownMenuItem(text = { Text(if (backupView) "Réindexer la sauvegarde" else "Réindexer la collection") }, onClick = { menu = false; vm.refresh(full = true) })
                            DropdownMenuItem(
                                text = { Text("Réglages du NAS") },
                                leadingIcon = { Icon(Icons.Filled.Settings, null) },
                                onClick = { menu = false; onSettings() },
                            )
                        }
                    },
                )
            }
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (backupView && !searching && vm.query.activeCount == 0) all?.let { a ->
                val folders = vm.backup.folders
                val sum = remember(a, folders) { Diagnosis.summary(a, folders) }
                Column(Modifier.clickable(onClick = onBackup).padding(horizontal = 12.dp, vertical = 2.dp)) {
                    if (folders.isNotEmpty()) Text(
                        "Dossiers à sauvegarder : ${sum.trackedNotBackedUp} non sauvegardées sur ${sum.trackedTotal}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (sum.trackedNotBackedUp > 0) ColorNotBackedUp else ColorBackedUp,
                    )
                    Text(
                        "Tout le téléphone : ${sum.notBackedUp} non sauvegardées sur ${sum.phoneTotal}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            upload?.let { p ->
                Text(
                    "Envoi vers le NAS : ${p.name} (${(p.fraction * 100).toInt()} %) · ${p.remaining} restante(s)",
                    style = MaterialTheme.typography.bodySmall, color = ColorNasOnly,
                    modifier = Modifier.clickable(onClick = onQueue).padding(horizontal = 12.dp, vertical = 2.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (vision.pending > 0) {
                // descriptions en attente : toucher pour récupérer celles qui sont prêtes
                Text(
                    "Analyse IA : ${vision.pending} photo(s) en attente · toucher pour actualiser",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.clickable { vm.syncVision(manual = true) }.padding(horizontal = 12.dp, vertical = 2.dp),
                )
            }
            vm.scanMessage?.let {
                Text(
                    it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            PullToRefreshBox(isRefreshing = vm.scanning, onRefresh = { vm.refresh() }, modifier = Modifier.fillMaxSize()) {
                if (all == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                } else if (list.isEmpty()) {
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Aucune photo")
                        if (vm.query != GalleryQuery()) TextButton(onClick = { closeSearch(); vm.query = GalleryQuery() }) {
                            Text("Retirer les filtres")
                        }
                    }
                } else if (vm.display.mode == ViewMode.LIST) {
                    GalleryList(vm, list, listState, taskStates, onOpen)
                } else {
                    Grid(vm, list, gridState, taskStates, onOpen)
                }
            }
        }
    }

    if (analysis) {
        FolderAnalysisDialog(
            stats = remember(all) { Diagnosis.folderStats(all.orEmpty()) },
            onDismiss = { analysis = false },
            onPick = { folder ->
                analysis = false
                vm.query = GalleryQuery(folder = folder)
            },
        )
    }

    panel?.let { p ->
        GalleryPanel(p, vm, all.orEmpty(), backupView, list.size, onDismiss = { panel = null })
    }

    freeSpace?.let { candidates ->
        FreeSpaceDialog(
            vm, candidates,
            onDismiss = { freeSpace = null },
            onConfirm = { toDelete, folders, selected, keep, days ->
                freeSpace = null
                vm.freeSpace(toDelete, folders, selected, keep, days)
            },
        )
    }
}

/** Dossier proposé dans « Libérer de l'espace » : copies supprimables et récentes conservées. */
private class FreeFolder(val path: String, val deletable: List<GalleryItem>, val kept: Int) {
    val bytes = deletable.sumOf { it.size }
}

/** « Libérer de l'espace » : copies locales sauvegardées, à supprimer dossier par dossier. */
@Composable
private fun FreeSpaceDialog(
    vm: MainViewModel,
    candidates: List<GalleryItem>,
    onDismiss: () -> Unit,
    onConfirm: (toDelete: List<GalleryItem>, folders: List<String>, selected: Set<String>, keepRecent: Boolean, keepDays: Int) -> Unit,
) {
    val (keep0, days0) = remember { vm.freeSpaceKeep() }
    var keepRecent by remember { mutableStateOf(keep0) }
    var daysText by remember { mutableStateOf(days0.toString()) }
    val days = daysText.toIntOrNull()?.coerceIn(0, 3650) ?: 0
    val now = remember { System.currentTimeMillis() }

    // tous les dossiers restent listés (choix mémorisé stable), les plus lourds d'abord
    val groups = remember(candidates, keepRecent, days) {
        candidates.groupBy { it.local!!.relativePath }
            .map { (path, l) ->
                val (recent, old) = l.partition { keepRecent && FreeSpace.isRecent(it.local!!, now, days) }
                FreeFolder(path, old, recent.size)
            }
            .sortedWith(compareByDescending<FreeFolder> { it.bytes }.thenBy { it.path })
    }
    // ordre figé à l'ouverture : les lignes ne sautent pas quand on change le nombre de jours
    val folders = remember(candidates) { groups.map { it.path } }
    val byPath = groups.associateBy { it.path }
    var selected by remember(folders) { mutableStateOf(vm.freeSpaceInitial(folders)) }
    val chosen = folders.filter { it in selected }.mapNotNull { byPath[it] }
    val toDelete = chosen.flatMap { it.deletable }
    val bytes = chosen.sumOf { it.bytes }
    val kept = chosen.sumOf { it.kept }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Libérer de l'espace") },
        text = {
            if (folders.isEmpty()) Text("Aucune photo sauvegardée à supprimer du téléphone.")
            else LazyColumn(Modifier.heightIn(max = 480.dp)) {
                item {
                    Text(
                        "Dossiers dont les photos et vidéos sont déjà sur le NAS. Chaque fichier est revérifié " +
                            "sur le NAS avant suppression ; elles resteront visibles ici depuis le NAS.\n\n" +
                            "Les dossiers d'applis de synchronisation (Drive, OneDrive…) sont à laisser décochés : " +
                            "elles retéléchargeraient les fichiers supprimés.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    // copie locale gardée pour partager depuis les autres applis (WhatsApp, mail…)
                    Row(
                        Modifier.fillMaxWidth().clickable { keepRecent = !keepRecent },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = keepRecent, onCheckedChange = null, modifier = Modifier.padding(end = 8.dp))
                        Text("Conserver les photos et vidéos récentes")
                    }
                    if (keepRecent) Row(
                        Modifier.padding(start = 32.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("des")
                        OutlinedTextField(
                            value = daysText,
                            onValueChange = { v -> daysText = v.filter(Char::isDigit).take(4) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.width(80.dp),
                        )
                        Text("derniers jours")
                    }
                    if (keepRecent && kept > 0) Text(
                        "$kept récente(s) gardée(s) sur le téléphone dans les dossiers cochés",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 32.dp),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { selected = folders.toSet() }) { Text("Tout cocher") }
                        TextButton(onClick = { selected = emptySet() }) { Text("Tout décocher") }
                    }
                }
                items(folders.size) { i ->
                    val path = folders[i]
                    val g = byPath[path] ?: return@items
                    val on = path in selected
                    Row(
                        Modifier.fillMaxWidth().clickable { selected = if (on) selected - path else selected + path },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = on, onCheckedChange = null, modifier = Modifier.padding(end = 8.dp))
                        Column(Modifier.padding(vertical = 6.dp)) {
                            Text(path.trimEnd('/').ifEmpty { "(racine)" }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                "${g.deletable.size} · ${sizeLabel(g.bytes)}" +
                                    if (g.kept > 0) " · ${g.kept} récente(s) conservée(s)" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = toDelete.isNotEmpty(),
                onClick = { onConfirm(toDelete, folders, selected, keepRecent, days) },
            ) {
                Text(if (toDelete.isNotEmpty()) "Supprimer ${toDelete.size} (${sizeLabel(bytes)})" else "Supprimer du téléphone")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Annuler") }
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Grid(
    vm: MainViewModel,
    list: List<GalleryItem>,
    state: LazyGridState,
    taskStates: Map<Long, Int>,
    onOpen: (Int) -> Unit,
) {
    // en-têtes (jour / mois / année) : index de la liste plate conservé pour ouvrir la visionneuse au bon endroit
    val grouping = vm.display.effectiveGrouping
    val sections = remember(list, grouping) { sections(list, grouping) }
    LazyVerticalGrid(
        columns = GridCells.Fixed(vm.display.columns),
        state = state,
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        sections.forEach { (month, entries) ->
            if (month != null) item(key = "h$month", span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    month, style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(start = 10.dp, top = 14.dp, bottom = 6.dp),
                )
            }
            items(entries, key = { it.value.key }) { (index, g) ->
                Cell(
                    vm, g,
                    selected = g.key in vm.selection,
                    progress = vm.restoring[g.key],
                    uploadState = g.local?.let { taskStates[it.id] },
                    onClick = { if (vm.selection.isNotEmpty()) vm.toggle(g) else onOpen(index) },
                    onLongClick = { vm.toggle(g) },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Cell(
    vm: MainViewModel,
    g: GalleryItem,
    selected: Boolean,
    progress: Float?,
    uploadState: Int?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val ctx = LocalContext.current
    // Miniature NAS impossible (HEIC sans pack média sur le NAS…) : repli sur l'original réduit
    var useOriginal by remember(g.key) { mutableStateOf(false) }
    Box(
        Modifier
            .aspectRatio(1f)
            .background(Color(0xFF22262A))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        AsyncImage(
            model = remember(g.key, useOriginal) { thumbRequest(ctx, vm.client, g, useOriginal) },
            contentDescription = g.name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().then(if (selected) Modifier.padding(10.dp) else Modifier),
            onError = { if (g.local == null && !useOriginal && !g.isVideo) useOriginal = true },
        )
        if (g.status == Status.NAS_ONLY) {
            // légère atténuation : la photo n'est plus sur le téléphone
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.15f)))
        }
        if (g.isVideo) {
            Row(Modifier.align(Alignment.TopEnd).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (g.durationMs > 0) Text(durationLabel(g.durationMs), color = Color.White, fontSize = 11.sp)
                Icon(Icons.Filled.PlayCircle, null, tint = Color.White, modifier = Modifier.size(16.dp))
            }
        }
        when (uploadState) {
            null -> StatusBadge(g.status, Modifier.align(Alignment.BottomEnd).padding(4.dp), size = 14.dp)
            TASK_FAILED -> Icon(
                Icons.Filled.ErrorOutline, "Échec de l'envoi", tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape).padding(3.dp).size(14.dp),
            )
            TASK_RUNNING -> CircularProgressIndicator(
                Modifier.align(Alignment.BottomEnd).padding(6.dp).size(16.dp), strokeWidth = 2.dp, color = ColorNasOnly,
            )
            else -> Icon(
                Icons.Filled.CloudUpload, "En file d'envoi", tint = ColorNasOnly,
                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape).padding(3.dp).size(14.dp),
            )
        }
        if (progress != null) {
            CircularProgressIndicator(progress = { progress }, modifier = Modifier.align(Alignment.Center).size(36.dp))
        }
        if (selected) {
            Icon(
                Icons.Filled.CheckCircle, "Sélectionnée", tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.align(Alignment.TopStart).padding(4.dp).background(Color.White, CircleShape)
                    .border(1.dp, Color.White, CircleShape),
            )
        }
    }
}

/** Bilan par dossier du téléphone : repère d'un coup les dossiers que Synology Drive ne sauvegarde pas. */
@Composable
private fun FolderAnalysisDialog(stats: List<FolderStat>, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sauvegarde par dossier") },
        text = {
            LazyColumn(Modifier.heightIn(max = 480.dp)) {
                item {
                    Text(
                        "Dossiers du téléphone, les moins sauvegardés en premier. Toucher un dossier pour n'afficher que ses photos.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
                items(stats.size) { i ->
                    val st = stats[i]
                    val color = when {
                        st.backedUp == st.total -> ColorBackedUp
                        st.backedUp == 0 -> ColorNotBackedUp
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                    Column(Modifier.fillMaxWidth().clickable { onPick(st.relativePath) }.padding(vertical = 8.dp)) {
                        Text(st.relativePath.trimEnd('/').ifEmpty { "(racine)" }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            when {
                                st.backedUp == 0 ->
                                    "Aucune sauvegardée sur ${st.total} · ${sizeLabel(st.notBackedUpBytes)} : dossier non coché dans Synology Drive ?"
                                st.backedUp == st.total -> "Tout est sauvegardé (${st.total})"
                                else -> "${st.backedUp} sauvegardées sur ${st.total} · ${st.notBackedUp} manquantes (${sizeLabel(st.notBackedUpBytes)})"
                            },
                            style = MaterialTheme.typography.bodySmall, color = color,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Fermer") } },
    )
}
