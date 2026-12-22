package eu.chauvire.nasphotos.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import eu.chauvire.nasphotos.backup.BackgroundHealth
import eu.chauvire.nasphotos.data.Diagnosis
import eu.chauvire.nasphotos.data.TASK_FAILED

/** Sauvegarde gérée par l'appli : options (comme Synology Drive), file d'envoi, échecs. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupScreen(vm: MainViewModel, onBack: () -> Unit, onQueue: () -> Unit) {
    val b = vm.backup
    val all by vm.items.collectAsState()
    val tasks by vm.tasks.collectAsState()
    val progress by vm.repo.uploadProgress.collectAsState()
    val stats = remember(all) { Diagnosis.folderStats(all.orEmpty()) }
    val folders = remember(stats, b.folders) { (stats.map { it.relativePath } + b.folders).distinct() }
    val patterns = remember(all, folders) { vm.repo.destinationPatterns(all.orEmpty(), folders) }
    val failed = tasks.filter { it.state == TASK_FAILED }
    val ctx = LocalContext.current
    // état des autorisations d'arrière-plan, relu à chaque retour sur l'écran (après un passage dans les réglages)
    var health by remember { mutableStateOf(BackgroundHealth.state(ctx)) }
    LifecycleResumeEffect(Unit) {
        health = BackgroundHealth.state(ctx)
        onPauseOrDispose { }
    }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        health = BackgroundHealth.state(ctx)
    }
    val pending = tasks.size - failed.size
    var confirmCancel by remember { mutableStateOf(false) }
    if (confirmCancel) CancelQueueDialog(vm, tasks.size) { confirmCancel = false }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Sauvegarde automatique") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Retour") } },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val uploads = vm.client.config.uploads
            if (!uploads) Text(
                "Compte ${vm.client.config.account} en consultation seule : réactiver « Sauvegarde vers ce compte » " +
                    "dans les réglages du NAS pour sauvegarder.",
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
            )
            SwitchRow("Sauvegarder depuis cette appli", b.enabled, enabled = uploads) {
                vm.saveBackup(b.copy(enabled = it))
                // à l'activation : demande directe de l'exemption batterie (sinon Android rationne la sauvegarde)
                if (it && !health.ignoringBatteryOptimizations) {
                    runCatching { ctx.startActivity(BackgroundHealth.batteryOptimizationIntent(ctx)) }
                }
            }
            Text(
                "Envoie les nouvelles photos vers le dossier de sauvegarde, même appli fermée, dans le même rangement que " +
                    "Synology Drive. Désactiver la sauvegarde de photos de Synology Drive pour éviter les doublons. " +
                    "Le compte DSM doit avoir le droit d'écriture sur le dossier de sauvegarde.",
                style = MaterialTheme.typography.bodySmall,
            )

            // --- fonctionnement en arrière-plan ---
            if (b.enabled) {
                HealthPanel(
                    health,
                    onBattery = {
                        runCatching { ctx.startActivity(BackgroundHealth.batteryOptimizationIntent(ctx)) }
                            .onFailure { ctx.startActivity(BackgroundHealth.appDetailsIntent(ctx)) }
                    },
                    onAppDetails = { ctx.startActivity(BackgroundHealth.appDetailsIntent(ctx)) },
                    onNotifications = {
                        if (Build.VERSION.SDK_INT >= 33) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else ctx.startActivity(BackgroundHealth.notificationSettingsIntent(ctx))
                    },
                    onOem = { BackgroundHealth.openOemAutostart(ctx) },
                )
            }

            // --- état ---
            progress?.let { p ->
                Text("Envoi : ${p.name} · ${p.remaining} restante(s)", style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth())
            }
            Text(
                buildString {
                    append("En file : $pending")
                    if (failed.isNotEmpty()) append(" · échecs : ${failed.size}")
                    if (vm.repo.settings.lastBackupRun > 0) {
                        append("\nDernier passage : ${dateLabel(vm.repo.settings.lastBackupRun)} — ${vm.repo.settings.lastBackupMessage}")
                    }
                },
                style = MaterialTheme.typography.bodySmall,
            )
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = vm::backupNow) { Text("Lancer maintenant") }
                OutlinedButton(onClick = onQueue) { Text("Voir la file") }
                if (tasks.isNotEmpty()) OutlinedButton(onClick = { confirmCancel = true }) { Text("Tout annuler") }
                if (failed.isNotEmpty()) OutlinedButton(onClick = vm::retryFailed) { Text("Réessayer les échecs") }
            }
            failed.take(20).forEach { t ->
                Text("✗ ${t.relativePath}${t.name} : ${t.error ?: "erreur"}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            }
            if (failed.isNotEmpty()) OutlinedButton(onClick = vm::clearFailed) { Text("Oublier les échecs") }

            HorizontalDivider()
            Text("Dossiers du téléphone à sauvegarder", style = MaterialTheme.typography.titleSmall)
            Text(
                "Destination déduite de ce que Synology Drive a déjà rangé sur le NAS ({yyyy} = année, {MM} = mois de prise de vue).",
                style = MaterialTheme.typography.bodySmall,
            )
            folders.forEach { f ->
                val st = stats.firstOrNull { it.relativePath == f }
                val (pattern, learned) = patterns[f] ?: ("" to false)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = f in b.folders, onCheckedChange = { on ->
                        vm.saveBackup(b.copy(folders = if (on) b.folders + f else b.folders - f))
                    })
                    Column(Modifier.weight(1f)) {
                        Text(f.trimEnd('/').ifEmpty { "(racine)" })
                        if (st != null) {
                            Text("${st.total} fichiers · ${st.notBackedUp} non sauvegardés",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Text("→ $pattern" + if (learned) "" else " (par défaut)",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            HorizontalDivider()
            SwitchRow("Inclure les vidéos", b.videos) { vm.saveBackup(b.copy(videos = it)) }
            SwitchRow("Sauvegarder aussi les photos déjà présentes", b.includeExisting) {
                vm.saveBackup(b.copy(includeExisting = it))
            }
            if (!b.includeExisting && b.since > 0) {
                Text("Seulement les photos arrivées après le ${dateLabel(b.since)}", style = MaterialTheme.typography.bodySmall)
            }
            SwitchRow("Wi-Fi uniquement", b.wifiOnly) { vm.saveBackup(b.copy(wifiOnly = it)) }
            SwitchRow("Seulement pendant la charge", b.chargingOnly) { vm.saveBackup(b.copy(chargingOnly = it)) }

            HorizontalDivider()
            Text("Journal des envois (webhook) : Réglages du NAS › IA et journal. Désactivé par défaut.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.size(24.dp))
        }
    }
}

@Composable
private fun HealthPanel(
    h: BackgroundHealth.State,
    onBattery: () -> Unit,
    onAppDetails: () -> Unit,
    onNotifications: () -> Unit,
    onOem: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Fonctionnement en arrière-plan", style = MaterialTheme.typography.titleSmall)
        HealthRow(
            ok = h.ignoringBatteryOptimizations,
            text = if (h.ignoringBatteryOptimizations) "Batterie : sans restriction"
            else "Batterie optimisée : Android peut retarder ou couper la sauvegarde",
            action = "Autoriser", onAction = onBattery,
        )
        if (h.backgroundRestricted) {
            HealthRow(false, "Activité en arrière-plan « Restreinte » : la sauvegarde ne tourne pas appli fermée",
                "Réglages", onAppDetails)
        }
        HealthRow(
            ok = h.notificationsAllowed,
            text = if (h.notificationsAllowed) "Notifications autorisées (progression des envois)"
            else "Notifications refusées : pas de suivi des envois ni d'alerte en cas de problème",
            action = "Autoriser", onAction = onNotifications,
        )
        h.standbyBucket?.let { Text("Mise en veille Android : $it", style = MaterialTheme.typography.bodySmall) }
        Text(
            "Démarrage automatique : la sauvegarde reprend seule après un redémarrage du téléphone." +
                if (BackgroundHealth.aggressiveOem) " Sur ${Build.MANUFACTURER}, autoriser aussi l'appli dans " +
                    "« Démarrage automatique » / « Applis protégées », sinon le système peut la bloquer." else "",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(onClick = onOem) { Text("Démarrage automatique (réglage du constructeur)") }
        Text(
            "Ne pas « Forcer l'arrêt » de l'appli : Android annule alors ses tâches jusqu'à sa prochaine ouverture.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun HealthRow(ok: Boolean, text: String, action: String, onAction: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (ok) "✓" else "!", color = if (ok) ColorBackedUp else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(end = 8.dp))
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        if (!ok) TextButton(onClick = onAction) { Text(action) }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}
