package eu.chauvire.nasphotos.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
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
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import eu.chauvire.nasphotos.data.Layout
import eu.chauvire.nasphotos.data.TASK_FAILED
import eu.chauvire.nasphotos.data.TASK_RUNNING
import eu.chauvire.nasphotos.data.UploadTask

/** File d'envoi vers le NAS : en cours, en attente, en échec. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueScreen(vm: MainViewModel, onBack: () -> Unit) {
    val tasks by vm.tasks.collectAsState()
    val progress by vm.repo.uploadProgress.collectAsState()
    val all by vm.items.collectAsState()
    // dossier de destination de chaque tâche, selon le rangement appris
    val patterns = remember(all, tasks) { vm.repo.destinationPatterns(all.orEmpty(), tasks.map { it.relativePath }.distinct()) }
    // en cours d'abord, puis en attente, puis échecs
    val sorted = remember(tasks) {
        tasks.sortedWith(compareBy<UploadTask> { if (it.state == TASK_RUNNING) 0 else if (it.state == TASK_FAILED) 2 else 1 }.thenBy { it.queuedAt })
    }
    val failed = tasks.count { it.state == TASK_FAILED }
    val pending = tasks.size - failed
    var confirmCancel by remember { mutableStateOf(false) }
    if (confirmCancel) CancelQueueDialog(vm, tasks.size) { confirmCancel = false }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("File d'attente")
                        Text(
                            "$pending à envoyer · $failed en échec",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Retour") } },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = vm::backupNow, enabled = tasks.isNotEmpty()) { Text("Lancer maintenant") }
                OutlinedButton(onClick = { confirmCancel = true }, enabled = tasks.isNotEmpty()) { Text("Tout annuler") }
                if (failed > 0) {
                    OutlinedButton(onClick = vm::retryFailed) { Text("Réessayer les échecs") }
                    OutlinedButton(onClick = vm::clearFailed) { Text("Oublier les échecs") }
                }
            }
            if (tasks.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Rien en attente d'envoi", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                return@Column
            }
            LazyColumn(Modifier.fillMaxSize()) {
                items(sorted, key = { it.localId }) { t ->
                    val dest = patterns[t.relativePath]?.first?.let { Layout.resolve(it, t.dateTaken) }
                    val p = progress?.takeIf { t.state == TASK_RUNNING && it.name == t.name }
                    TaskRow(t, dest, p?.fraction, onRemove = { vm.removeTask(t) })
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun TaskRow(t: UploadTask, dest: String?, fraction: Float?, onRemove: () -> Unit) {
    val ctx = LocalContext.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        AsyncImage(
            model = remember(t.uri) { ImageRequest.Builder(ctx).data(Uri.parse(t.uri)).size(160).build() },
            contentDescription = t.name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(56.dp).background(Color(0xFF22262A)),
        )
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(t.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${t.relativePath.trimEnd('/').ifEmpty { "(racine)" }} · ${sizeLabel(t.size)}" + if (t.auto) " · auto" else "",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            dest?.let {
                Text("→ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            when (t.state) {
                TASK_RUNNING -> {
                    Text("Envoi en cours" + (fraction?.let { " · ${(it * 100).toInt()} %" } ?: ""),
                        style = MaterialTheme.typography.bodySmall, color = ColorNasOnly)
                    if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().padding(top = 2.dp))
                    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 2.dp))
                }
                TASK_FAILED -> Text(
                    "Échec (${t.attempts} essai(s)) : ${t.error ?: "erreur"}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                )
                else -> Text("En attente", style = MaterialTheme.typography.bodySmall)
            }
        }
        IconButton(onClick = onRemove) { Icon(Icons.Filled.Close, "Retirer de la file") }
    }
}

/** Confirmation de « Tout annuler » : vide la file, coupe l'envoi en cours, et au choix suspend la sauvegarde auto. */
@Composable
fun CancelQueueDialog(vm: MainViewModel, count: Int, onDismiss: () -> Unit) {
    val auto = vm.backup.enabled
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Tout annuler ?") },
        text = {
            Text(
                "Retire les $count photo(s) de la file et coupe l'envoi en cours. Rien n'est supprimé du téléphone ni du NAS." +
                    if (auto) "\n\nLa sauvegarde automatique est active : elle remettra les photos non sauvegardées " +
                        "en file à son prochain passage, sauf si elle est suspendue." else ""
            )
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                if (auto) TextButton(onClick = { vm.cancelAll(pauseAuto = true); onDismiss() }) {
                    Text("Vider et suspendre l'auto")
                }
                TextButton(onClick = { vm.cancelAll(pauseAuto = false); onDismiss() }) { Text("Vider la file") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Garder") } },
    )
}
