package eu.chauvire.nasphotos.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import eu.chauvire.nasphotos.data.AiConfig
import eu.chauvire.nasphotos.data.AiProvider
import eu.chauvire.nasphotos.data.JournalConfig
import kotlinx.coroutines.launch

/**
 * Réglages des services extérieurs, tous désactivés par défaut et sans adresse imposée :
 * - analyse IA des photos (fournisseur, clé, modèle) ;
 * - journal d'événements et de métriques (webhook de destination).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IntegrationsScreen(vm: MainViewModel, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("IA et journal") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Retour") } },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AiSection(vm) { block -> scope.launch { block() } }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            JournalSection(vm) { block -> scope.launch { block() } }
            Spacer(Modifier.size(24.dp))
        }
    }
}

@Composable
private fun AiSection(vm: MainViewModel, launch: (suspend () -> Unit) -> Unit) {
    val initial = vm.aiConfig
    var provider by remember { mutableStateOf(initial.provider) }
    var key by remember { mutableStateOf(initial.apiKey) }
    var model by remember { mutableStateOf(initial.model) }
    var url by remember { mutableStateOf(initial.baseUrl) }
    var result by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun config() = AiConfig(provider, key, model, url)

    Text("Analyse IA des photos", style = MaterialTheme.typography.titleMedium)
    Text(
        "Décrit les photos choisies (description, catégorie, mots-clés, texte lu) pour les retrouver par recherche. " +
            "Chaque photo part réduite (1024 px) vers le service choisi, avec votre propre clé d'API : " +
            "consultez ses conditions d'utilisation et de conservation des données. Désactivée par défaut.",
        style = MaterialTheme.typography.bodySmall,
    )
    AiProvider.entries.forEach { p ->
        Row(
            Modifier.fillMaxWidth().selectable(selected = provider == p, onClick = {
                if (provider != p) {
                    provider = p
                    // modèle proposé par défaut, modifiable
                    model = p.defaultModel
                    result = null
                }
            }),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = provider == p, onClick = null)
            Spacer(Modifier.size(8.dp))
            Text(p.label)
        }
    }
    if (provider == AiProvider.COMPATIBLE || provider == AiProvider.SELF_HOSTED) {
        OutlinedTextField(
            url, { url = it.trim() }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text(if (provider == AiProvider.COMPATIBLE) "URL de l'API (jusqu'à /v1)" else "URL du serveur") },
            placeholder = { Text(if (provider == AiProvider.COMPATIBLE) "http://192.168.1.10:11434/v1" else "https://api.exemple.fr") },
        )
    }
    if (provider != AiProvider.NONE) {
        OutlinedTextField(
            key, { key = it.trim() }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text(if (provider == AiProvider.COMPATIBLE) "Clé d'API (facultative)" else "Clé d'API") },
            visualTransformation = PasswordVisualTransformation(),
        )
    }
    if (provider != AiProvider.NONE && provider != AiProvider.SELF_HOSTED) {
        OutlinedTextField(
            model, { model = it.trim() }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text("Modèle (avec vision)") },
            placeholder = { Text(provider.defaultModel.ifEmpty { "llava, qwen2.5vl…" }) },
        )
    }
    if (provider == AiProvider.SELF_HOSTED) {
        Text(
            "File d'analyse sur votre serveur (dossier api/fastapi du projet), traitée par un worker GPU " +
                "(tools/vision_worker.py). Clé : celle de l'appli (API_KEY du serveur).",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (provider.let { it == AiProvider.COMPATIBLE || it == AiProvider.SELF_HOSTED } && url.startsWith("http://")) {
        Text("Adresse en http : la clé et les photos passent en clair. Réservé au réseau local.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    Text("Clé enregistrée chiffrée sur le téléphone (Keystore Android).", style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(enabled = !busy, onClick = { vm.saveAi(config()); result = if (vm.aiConfig.enabled || provider == AiProvider.NONE) "Enregistré" else "Enregistré, mais incomplet" }) {
            Text("Enregistrer")
        }
        OutlinedButton(enabled = !busy && config().enabled, onClick = {
            launch { busy = true; result = "Test en cours…"; result = vm.testAi(config()); busy = false }
        }) { Text("Tester") }
    }
    result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

@Composable
private fun JournalSection(vm: MainViewModel, launch: (suspend () -> Unit) -> Unit) {
    val initial = vm.journalConfig
    var enabled by remember { mutableStateOf(initial.enabled) }
    var url by remember { mutableStateOf(initial.url) }
    var headerName by remember { mutableStateOf(initial.headerName) }
    var headerValue by remember { mutableStateOf(initial.headerValue) }
    var names by remember { mutableStateOf(initial.includeNames) }
    var result by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun config() = JournalConfig(enabled, url, headerName, headerValue, names)

    Text("Journal et métriques", style = MaterialTheme.typography.titleMedium)
    Text(
        "Envoie les événements de l'appli (sauvegarde, indexation du NAS, analyse IA, écrans, durées, débits, erreurs) " +
            "par lots en POST JSON vers un webhook de votre choix (Splunk HEC derrière un relais, n8n, serveur perso…). " +
            "Jamais les photos ni les identifiants. Désactivé par défaut ; le désactiver efface ce qui n'est pas parti.",
        style = MaterialTheme.typography.bodySmall,
    )
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Envoyer le journal", Modifier.weight(1f))
        Switch(checked = enabled, onCheckedChange = { enabled = it })
    }
    OutlinedTextField(
        url, { url = it.trim() }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text("URL du webhook") }, placeholder = { Text("https://logs.exemple.fr/api/journal") },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            headerName, { headerName = it.trim() }, singleLine = true, modifier = Modifier.weight(0.4f),
            label = { Text("En-tête") },
        )
        OutlinedTextField(
            headerValue, { headerValue = it }, singleLine = true, modifier = Modifier.weight(0.6f),
            label = { Text("Valeur (facultative)") }, placeholder = { Text("Bearer …") },
            visualTransformation = PasswordVisualTransformation(),
        )
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Inclure les noms de fichiers")
            Text("Sinon : noms, dossiers et recherches remplacés par une empreinte.", style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = names, onCheckedChange = { names = it })
    }
    if (url.startsWith("http://")) {
        Text("Adresse en http : le journal passe en clair. Réservé au réseau local.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(enabled = !busy && (!enabled || url.isNotBlank()), onClick = { vm.saveJournal(config()); result = "Enregistré" }) {
            Text("Enregistrer")
        }
        OutlinedButton(enabled = !busy && url.isNotBlank(), onClick = {
            launch { busy = true; result = "Envoi…"; result = vm.testJournal(config()); busy = false }
        }) { Text("Tester") }
    }
    result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}
