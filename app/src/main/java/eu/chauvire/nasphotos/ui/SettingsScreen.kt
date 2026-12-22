package eu.chauvire.nasphotos.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.runtime.collectAsState
import eu.chauvire.nasphotos.data.Collection
import eu.chauvire.nasphotos.data.NasConfig
import eu.chauvire.nasphotos.nas.NasEntry
import eu.chauvire.nasphotos.nas.OtpRequiredException
import eu.chauvire.nasphotos.nas.SynologyClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: MainViewModel, onBack: () -> Unit, onIntegrations: () -> Unit) {
    // relu à chaque changement de compte
    val version = vm.profileVersion
    val initial = remember(version) { vm.client.config }
    var local by remember(version) { mutableStateOf(initial.localUrl) }
    var remote by remember(version) { mutableStateOf(initial.remoteUrl) }
    var account by remember(version) { mutableStateOf(initial.account) }
    var password by remember(version) { mutableStateOf(initial.password) }
    var folder by remember(version) { mutableStateOf(initial.backupFolder) }
    var cert by remember(version) { mutableStateOf(initial.certSha256) }
    var uploads by remember(version) { mutableStateOf(initial.uploads) }
    var otp by remember(version) { mutableStateOf("") }
    var forgetting by remember { mutableStateOf<String?>(null) }
    var showOtp by remember { mutableStateOf(vm.otpNeeded) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var browsing by remember { mutableStateOf(false) }
    // collections supplémentaires
    val collections by vm.collections.collectAsState()
    var browsingCollection by remember { mutableStateOf(false) }
    var newCollectionPath by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<Collection?>(null) }
    val scope = rememberCoroutineScope()

    fun config() = NasConfig(local, remote, account, password, folder, cert, uploads)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Réglages du NAS") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Retour") } },
                actions = { TextButton(onClick = onIntegrations) { Text("IA et journal") } },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Connexion à DSM (API File Station). Pour consulter, un compte DSM ayant seulement le droit de lecture " +
                    "suffit ; pour envoyer des photos (envoi manuel, sauvegarde automatique), il lui faut le droit " +
                    "d'écriture sur le dossier de sauvegarde.",
                style = MaterialTheme.typography.bodySmall,
            )
            Text("Comptes", style = MaterialTheme.typography.titleSmall)
            Text(
                "Chaque compte garde ses réglages (connexion, 2FA, dossier, collections, sauvegarde automatique, " +
                    "affichage). Changer de compte recharge l'index du NAS.",
                style = MaterialTheme.typography.bodySmall,
            )
            val active = vm.client.config.account
            vm.profiles.forEach { p ->
                val isActive = p.equals(active, ignoreCase = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Person, null, Modifier.size(20.dp))
                    Spacer(Modifier.size(12.dp))
                    Text(p + if (isActive) " (actif)" else "", Modifier.weight(1f),
                        fontWeight = if (isActive) FontWeight.Bold else null)
                    if (!isActive) {
                        TextButton(enabled = !busy, onClick = {
                            scope.launch {
                                busy = true
                                result = vm.switchProfile(p).fold({ it }, { e ->
                                    if (e is OtpRequiredException) showOtp = true
                                    e.message ?: e.toString()
                                })
                                busy = false
                            }
                        }) { Text("Utiliser") }
                        IconButton(enabled = !busy, onClick = { forgetting = p }) { Icon(Icons.Filled.Delete, "Oublier le compte") }
                    }
                }
            }
            OutlinedButton(enabled = !busy && active.isNotBlank(), onClick = {
                scope.launch {
                    vm.keepCurrentProfile()
                    // mêmes URL et certificat, le reste est propre au nouveau compte
                    account = ""; password = ""; folder = ""; otp = ""
                    result = "Saisir le nouveau compte puis « Enregistrer et tester » ; « $active » reste dans la liste"
                }
            }) { Icon(Icons.Filled.Add, null); Spacer(Modifier.size(8.dp)); Text("Ajouter un compte") }
            HorizontalDivider()
            OutlinedTextField(local, { local = it }, label = { Text("URL locale (essayée en premier)") },
                placeholder = { Text("http://192.168.1.10:5000") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(remote, { remote = it }, label = { Text("URL distante (facultative)") },
                placeholder = { Text("https://nas.exemple.fr:5001") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            if (remote.trim().startsWith("http://")) {
                Text("⚠ URL distante en http : identifiants et photos circuleraient en clair sur Internet.",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(account, { account = it }, label = { Text("Compte DSM") }, singleLine = true,
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(password, { password = it }, label = { Text("Mot de passe") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            if (showOtp) {
                OutlinedTextField(otp, { otp = it.filter(Char::isDigit) }, label = { Text("Code de vérification 2FA") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Sauvegarde vers ce compte")
                    Text(
                        if (uploads) "Envoi manuel et sauvegarde automatique possibles"
                        else "Consultation seule : rien n'est envoyé, le dossier ci-dessous est facultatif",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(uploads, { uploads = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(folder, { folder = it },
                    label = { Text(if (uploads) "Dossier de sauvegarde Synology Drive" else "Dossier principal (facultatif)") },
                    placeholder = { Text("/home/Drive/…") }, singleLine = true, modifier = Modifier.weight(1f))
                IconButton(onClick = { browsing = true }) { Icon(Icons.Filled.Folder, "Parcourir le NAS") }
            }
            Text(
                "Le dossier choisi comme destination dans Synology Drive > Sauvegarde de photos " +
                    "(« Mon Drive » = /home/Drive dans File Station). Les sous-dossiers sont inclus.",
                style = MaterialTheme.typography.bodySmall,
            )
            HorizontalDivider()
            Text("Collections supplémentaires", style = MaterialTheme.typography.titleSmall)
            Text(
                "Autres dossiers du NAS accessibles au compte, à parcourir comme des albums (sous-dossiers inclus). " +
                    "Choisir la collection à afficher en touchant le titre de la galerie.",
                style = MaterialTheme.typography.bodySmall,
            )
            collections.forEach { c ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.PhotoLibrary, null, Modifier.size(20.dp))
                    Spacer(Modifier.size(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(c.name)
                        Text(c.path, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { removing = c }) { Icon(Icons.Filled.Delete, "Retirer la collection") }
                }
            }
            OutlinedButton(onClick = { browsingCollection = true }) {
                Icon(Icons.Filled.Add, null); Spacer(Modifier.size(8.dp)); Text("Ajouter une collection")
            }
            HorizontalDivider()
            OutlinedTextField(cert, { cert = it }, label = { Text("Empreinte SHA-256 du certificat (auto-signé)") },
                singleLine = false, modifier = Modifier.fillMaxWidth(), textStyle = MaterialTheme.typography.bodySmall)
            OutlinedButton(
                enabled = !busy && listOf(local, remote).any { it.trim().startsWith("https://") },
                onClick = {
                    val url = listOf(local, remote).first { it.trim().startsWith("https://") }.trim()
                    scope.launch {
                        busy = true
                        result = runCatching { withContext(Dispatchers.IO) { SynologyClient.fetchCertificateSha256(url) } }
                            .fold({ cert = it; "Empreinte lue sur $url : la comparer à celle de DSM avant d'enregistrer" },
                                { "Lecture du certificat : ${it.message}" })
                        busy = false
                    }
                },
            ) { Text("Lire l'empreinte du certificat") }
            Text(
                "Seulement si le NAS utilise un certificat auto-signé. Comparer avec DSM > Panneau de configuration > " +
                    "Sécurité > Certificat. Laisser vide avec un certificat Let's Encrypt.",
                style = MaterialTheme.typography.bodySmall,
            )
            HorizontalDivider()
            Button(
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    scope.launch {
                        busy = true
                        val r = vm.saveAndTest(config(), otp)
                        result = r.fold({ it }, { e ->
                            if (e is OtpRequiredException) showOtp = true
                            e.message ?: e.toString()
                        })
                        busy = false
                        if (r.isSuccess) vm.onSettingsSaved()
                    }
                },
            ) {
                if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Enregistrer et tester")
            }
            result?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            Spacer(Modifier.size(24.dp))
        }
    }

    if (browsing) {
        FolderPicker(vm, config(), onDismiss = { browsing = false }, onPick = { folder = it; browsing = false })
    }
    if (browsingCollection) {
        FolderPicker(vm, config(), onDismiss = { browsingCollection = false }, onPick = {
            newCollectionPath = it; browsingCollection = false
        })
    }
    newCollectionPath?.let { path ->
        var name by remember(path) { mutableStateOf(path.substringAfterLast('/')) }
        AlertDialog(
            onDismissRequest = { newCollectionPath = null },
            title = { Text("Nouvelle collection") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(path, style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(name, { name = it }, label = { Text("Nom") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    vm.addCollection(name, path); newCollectionPath = null
                }) { Text("Ajouter") }
            },
            dismissButton = { TextButton(onClick = { newCollectionPath = null }) { Text("Annuler") } },
        )
    }
    forgetting?.let { p ->
        AlertDialog(
            onDismissRequest = { forgetting = null },
            title = { Text("Oublier « $p » ?") },
            text = { Text("Ses réglages enregistrés sur ce téléphone sont effacés. Rien ne change sur le NAS.") },
            confirmButton = { TextButton(onClick = { vm.deleteProfile(p); forgetting = null }) { Text("Oublier") } },
            dismissButton = { TextButton(onClick = { forgetting = null }) { Text("Annuler") } },
        )
    }
    removing?.let { c ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Retirer « ${c.name} » ?") },
            text = { Text("La collection disparaît de l'appli. Rien n'est supprimé sur le NAS.") },
            confirmButton = { TextButton(onClick = { vm.removeCollection(c); removing = null }) { Text("Retirer") } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Annuler") } },
        )
    }
}

@Composable
private fun FolderPicker(vm: MainViewModel, config: NasConfig, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var path by remember { mutableStateOf<String?>(null) } // null = liste des dossiers partagés
    var entries by remember { mutableStateOf<List<NasEntry>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(path) {
        entries = null; error = null
        runCatching { vm.browse(config, path) }
            .onSuccess { entries = it.sortedBy { e -> e.name.lowercase() } }
            .onFailure { error = it.message }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(path ?: "Dossiers partagés") },
        text = {
            // copies locales : le contenu de LazyColumn est réévalué plus tard, quand l'état a pu changer
            val list = entries
            val current = path
            Column(Modifier.heightIn(max = 420.dp)) {
                when {
                    error != null -> Text(error ?: "", color = MaterialTheme.colorScheme.error)
                    list == null -> CircularProgressIndicator()
                    else -> LazyColumn {
                        if (current != null) item {
                            Text("⬑ ..", Modifier.fillMaxWidth().clickable {
                                path = current.substringBeforeLast('/').ifEmpty { null }
                            }.padding(vertical = 10.dp))
                        }
                        items(list) { e ->
                            Row(
                                Modifier.fillMaxWidth().clickable { path = e.path }.padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Filled.Folder, null, Modifier.size(20.dp))
                                Spacer(Modifier.size(8.dp))
                                Text(e.name)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = path != null, onClick = { path?.let(onPick) }) { Text("Choisir ce dossier") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annuler") } },
    )
}
