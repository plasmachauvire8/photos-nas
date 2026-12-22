package eu.chauvire.nasphotos.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // thème sombre fixe : icônes de barre d'état claires
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF64B5F6))) {
                Surface(Modifier.fillMaxSize()) { Root(vm) }
            }
        }
    }
}

private enum class Screen { GALLERY, VIEWER, SETTINGS, INTEGRATIONS, BACKUP, QUEUE }

// notifications demandées en même temps (progression de l'envoi), sans être obligatoires
private val ASKED_PERMISSIONS =
    if (Build.VERSION.SDK_INT >= 33) arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.POST_NOTIFICATIONS,
    ) else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)

private val MEDIA_PERMISSIONS =
    if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)

@Composable
private fun Root(vm: MainViewModel) {
    val ctx = LocalContext.current
    fun granted() = MEDIA_PERMISSIONS.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
    var hasPermission by remember { mutableStateOf(granted()) }
    val askPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        hasPermission = granted()
    }
    var screen by rememberSaveable { mutableStateOf(if (vm.isConfigured) Screen.GALLERY else Screen.SETTINGS) }
    var viewerIndex by rememberSaveable { mutableIntStateOf(0) }
    val gridState = rememberLazyGridState()
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    val snackbar = remember { SnackbarHostState() }

    // Confirmation système de suppression (lancée après revérification sur le NAS)
    val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        vm.onDeleteResult(it.resultCode == android.app.Activity.RESULT_OK)
    }
    LaunchedEffect(vm.pendingDelete) {
        vm.pendingDelete?.let { deleteLauncher.launch(IntentSenderRequest.Builder(it).build()); vm.pendingDelete = null }
    }
    LaunchedEffect(Unit) { vm.messageFlow.collect { snackbar.showSnackbar(it) } }

    // Premier lancement après autorisation : lecture du téléphone + indexation du NAS
    LaunchedEffect(hasPermission) { if (hasPermission) vm.refresh() }
    LifecycleResumeEffect(hasPermission) {
        hasPermission = granted()
        if (hasPermission) vm.reloadLocal()
        onPauseOrDispose { }
    }

    // métrique d'usage : écran affiché (journal, s'il est configuré)
    LaunchedEffect(screen) { vm.logScreen(screen.name.lowercase()) }

    if (vm.otpNeeded && screen == Screen.GALLERY) {
        OtpDialog(onSubmit = vm::submitOtp, onDismiss = { vm.otpNeeded = false })
    }

    when {
        screen == Screen.SETTINGS -> {
            BackHandler(enabled = vm.isConfigured) { screen = Screen.GALLERY }
            SettingsScreen(vm, onBack = { screen = Screen.GALLERY }, onIntegrations = { screen = Screen.INTEGRATIONS })
        }
        screen == Screen.INTEGRATIONS -> {
            BackHandler { screen = Screen.SETTINGS }
            IntegrationsScreen(vm, onBack = { screen = Screen.SETTINGS })
        }
        !hasPermission -> PermissionScreen { askPermission.launch(ASKED_PERMISSIONS) }
        screen == Screen.QUEUE -> {
            BackHandler { screen = Screen.GALLERY }
            QueueScreen(vm, onBack = { screen = Screen.GALLERY })
        }
        screen == Screen.BACKUP -> {
            BackHandler { screen = Screen.GALLERY }
            BackupScreen(vm, onBack = { screen = Screen.GALLERY }, onQueue = { screen = Screen.QUEUE })
        }
        screen == Screen.VIEWER -> {
            BackHandler { screen = Screen.GALLERY }
            ViewerScreen(vm, viewerIndex, onBack = { screen = Screen.GALLERY })
        }
        else -> {
            BackHandler(enabled = vm.selection.isNotEmpty()) { vm.clearSelection() }
            GalleryScreen(
                vm, gridState, listState, snackbar,
                onOpen = { viewerIndex = it; screen = Screen.VIEWER },
                onSettings = { screen = Screen.SETTINGS },
                onQueue = { vm.openCollection(eu.chauvire.nasphotos.data.BACKUP_COLLECTION); screen = Screen.QUEUE },
                onBackup = { vm.openCollection(eu.chauvire.nasphotos.data.BACKUP_COLLECTION); screen = Screen.BACKUP },
            )
        }
    }
}

@Composable
private fun PermissionScreen(onAsk: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "L'appli a besoin de l'accès aux photos et vidéos du téléphone (accès complet, pas une sélection) " +
                "pour les comparer au NAS.",
            textAlign = TextAlign.Center,
        )
        Button(onClick = onAsk) { Text("Autoriser l'accès") }
    }
}

@Composable
private fun OtpDialog(onSubmit: (String) -> Unit, onDismiss: () -> Unit) {
    var code by remember { mutableStateOf("") }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Vérification en deux étapes") },
        text = {
            androidx.compose.material3.OutlinedTextField(
                code, { code = it.filter(Char::isDigit) }, label = { Text("Code") }, singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword,
                ),
            )
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { onSubmit(code) }) { Text("Valider") } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Annuler") } },
    )
}
