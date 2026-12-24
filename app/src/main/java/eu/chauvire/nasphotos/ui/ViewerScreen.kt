package eu.chauvire.nasphotos.ui

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PhonelinkErase
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.RepeatModeUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import coil3.compose.AsyncImage
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import eu.chauvire.nasphotos.data.Diagnosis
import eu.chauvire.nasphotos.data.GalleryItem
import eu.chauvire.nasphotos.data.Matcher
import eu.chauvire.nasphotos.data.Status
import eu.chauvire.nasphotos.data.VISION_DONE
import eu.chauvire.nasphotos.data.VISION_ERROR
import eu.chauvire.nasphotos.data.VISION_SENT
import eu.chauvire.nasphotos.data.VISION_TO_SEND
import eu.chauvire.nasphotos.data.VisionRow
import eu.chauvire.nasphotos.nas.SynologyClient
import me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage

@Composable
fun ViewerScreen(vm: MainViewModel, startIndex: Int, onBack: () -> Unit) {
    val all by vm.items.collectAsState()
    val vision by vm.vision.collectAsState()
    val list = remember(all, vm.query, vm.display.sort, vision) { vm.visible(all, vision) }
    if (list.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val pager = rememberPagerState(initialPage = startIndex.coerceIn(0, list.lastIndex)) { list.size }
    var chrome by remember { mutableStateOf(true) }
    var details by remember { mutableStateOf<GalleryItem?>(null) }
    // lecture en boucle : choix conservé d'une vidéo à l'autre tant que la visionneuse est ouverte
    var loop by rememberSaveable { mutableStateOf(false) }

    // Supprimer ou restaurer change la clé de l'élément (local <-> NAS) : on garde la même photo à l'écran
    fun ident(g: GalleryItem) = Matcher.key(g.name, g.size)
    var anchor by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pager.settledPage) { anchor = list.getOrNull(pager.settledPage)?.let(::ident) }
    LaunchedEffect(list) {
        val a = anchor ?: return@LaunchedEffect
        if (list.getOrNull(pager.currentPage)?.let(::ident) == a) return@LaunchedEffect
        val idx = list.indexOfFirst { ident(it) == a }
        if (idx >= 0) pager.scrollToPage(idx)
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(
            state = pager,
            key = { list.getOrNull(it)?.key ?: it },
            beyondViewportPageCount = 1,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val g = list.getOrNull(page) ?: return@HorizontalPager
            if (g.isVideo) VideoPage(vm.client, g, active = pager.settledPage == page, loop = loop, onLoopChange = { loop = it })
            else ImagePage(vm.client, g, onTap = { chrome = !chrome })
        }

        details?.let { DetailsDialog(it, all.orEmpty(), vision[Matcher.key(it.name, it.size)], onDismiss = { details = null }) }

        val current = list.getOrNull(pager.currentPage)
        if (chrome && current != null) {
            TopInfo(current, onBack, onInfo = { details = current }, onShare = { vm.share(listOf(current)) }, vm.sharing, Modifier.align(Alignment.TopCenter))
            BottomActions(vm, current, vision[Matcher.key(current.name, current.size)], Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun ImagePage(client: SynologyClient, g: GalleryItem, onTap: () -> Unit) {
    val ctx = LocalContext.current
    val model = remember(g.key) {
        g.local?.let { Uri.parse(it.uri) } ?: originalRequest(ctx, client, g)
    }
    ZoomableAsyncImage(
        model = model,
        contentDescription = g.name,
        modifier = Modifier.fillMaxSize(),
        onClick = { onTap() },
    )
}

@OptIn(UnstableApi::class)
@Composable
private fun VideoPage(client: SynologyClient, g: GalleryItem, active: Boolean, loop: Boolean, onLoopChange: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    var play by remember(g.key) { mutableStateOf(false) }
    LaunchedEffect(active) { if (!active) play = false }
    if (!active || !play) {
        // aperçu + bouton lecture : un seul lecteur actif à la fois
        Box(Modifier.fillMaxSize().clickable { play = true }, contentAlignment = Alignment.Center) {
            AsyncImage(
                model = remember(g.key) { thumbRequest(ctx, client, g) },
                contentDescription = g.name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize(),
            )
            Icon(Icons.Filled.PlayCircle, "Lire", tint = Color.White, modifier = Modifier.size(72.dp))
        }
        return
    }
    val player = remember(g.key) {
        // vidéo du NAS : lue en flux via le client NAS (session ajoutée par l'intercepteur)
        val dataSource = DefaultDataSource.Factory(ctx, OkHttpDataSource.Factory(client.callFactory))
        ExoPlayer.Builder(ctx).setMediaSourceFactory(DefaultMediaSourceFactory(dataSource)).build().apply {
            val uri = g.local?.uri ?: client.downloadUrl(g.nas!!.path)
            setMediaItem(MediaItem.fromUri(uri))
            repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) {
        // bouton boucle du lecteur -> état partagé de la visionneuse
        val listener = object : Player.Listener {
            override fun onRepeatModeChanged(repeatMode: Int) = onLoopChange(repeatMode == Player.REPEAT_MODE_ONE)
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener); player.release() }
    }
    AndroidView(
        factory = {
            PlayerView(it).apply {
                this.player = player
                // bouton « répéter » dans les commandes : désactivé <-> boucle sur la vidéo
                setRepeatToggleModes(RepeatModeUtil.REPEAT_TOGGLE_MODE_ONE)
            }
        },
        modifier = Modifier.fillMaxSize().padding(bottom = 96.dp),
    )
}

@Composable
private fun TopInfo(
    g: GalleryItem, onBack: () -> Unit, onInfo: () -> Unit, onShare: () -> Unit, sharing: Float?, modifier: Modifier,
) {
    Row(
        modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent)))
            .statusBarsPadding().padding(end = 12.dp, bottom = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Retour", tint = Color.White) }
        Column(Modifier.weight(1f)) {
            Text(g.name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(dateLabel(g.dateTaken) + " · " + sizeLabel(g.size), color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp)
        }
        // photo du NAS seulement : téléchargée avant d'ouvrir le menu de partage
        if (sharing != null) CircularProgressIndicator(
            progress = { sharing }, color = Color.White, strokeWidth = 2.dp, modifier = Modifier.padding(12.dp).size(24.dp),
        )
        else IconButton(onClick = onShare) { Icon(Icons.Filled.Share, "Partager", tint = Color.White) }
        IconButton(onClick = onInfo) { Icon(Icons.Outlined.Info, "Détails", tint = Color.White) }
        StatusBadge(g.status)
    }
}

@Composable
private fun BottomActions(vm: MainViewModel, g: GalleryItem, v: VisionRow?, modifier: Modifier) {
    val progress = vm.restoring[g.key]
    val tasks by vm.tasks.collectAsState()
    val queued = g.local != null && tasks.any { it.localId == g.local.id }
    Column(
        modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f))))
            .navigationBarsPadding().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (v?.state == VISION_DONE && v.description.isNotBlank()) Text(
            v.description, color = Color.White, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(bottom = 6.dp),
        )
        Text(statusLabel(g.status), color = Color.White, fontSize = 13.sp)
        g.nas?.let { Text(it.path, color = Color.White.copy(alpha = 0.6f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Spacer(Modifier.size(8.dp))
        Row(horizontalArrangement = Arrangement.Center) {
            when {
                progress != null -> LinearProgressIndicator(progress = { progress }, modifier = Modifier.width(200.dp))
                g.status == Status.BACKED_UP -> Button(
                    onClick = { vm.deleteLocal(listOf(g)) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White.copy(alpha = 0.15f), contentColor = Color.White),
                ) {
                    Icon(Icons.Filled.PhonelinkErase, null); Spacer(Modifier.width(8.dp)); Text("Supprimer du téléphone")
                }
                g.status == Status.NAS_ONLY -> Button(
                    onClick = { vm.restore(listOf(g)) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White.copy(alpha = 0.15f), contentColor = Color.White),
                ) {
                    Icon(Icons.Filled.Download, null); Spacer(Modifier.width(8.dp)); Text("Remettre sur le téléphone")
                }
                g.status == Status.NOT_BACKED_UP && queued -> Text("En file d'envoi vers le NAS…", color = Color.White, fontSize = 13.sp)
                g.status == Status.NOT_BACKED_UP -> Button(
                    onClick = { vm.upload(listOf(g)) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White.copy(alpha = 0.15f), contentColor = Color.White),
                ) {
                    Icon(Icons.Filled.CloudUpload, null); Spacer(Modifier.width(8.dp)); Text("Envoyer vers le NAS")
                }
                else -> {}
            }
        }
    }
}

/** Fiche de la photo : emplacements local et NAS, et pour une photo non sauvegardée, les raisons probables. */
@Composable
private fun DetailsDialog(g: GalleryItem, all: List<GalleryItem>, v: VisionRow?, onDismiss: () -> Unit) {
    val reasons = remember(g, all) { Diagnosis.explain(g, all, ::dateLabel, ::sizeLabel) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(statusLabel(g.status)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                g.local?.let { l ->
                    DetailBlock(
                        "Sur le téléphone",
                        "${l.relativePath}${l.name}\n${sizeLabel(l.size)} · ${dateLabel(l.dateTaken)}" +
                            (if (l.width > 0) " · ${l.width}×${l.height}" else ""),
                    )
                }
                g.nas?.let { n -> DetailBlock("Sur le NAS", "${n.path}\n${sizeLabel(n.size)}") }
                when (v?.state) {
                    VISION_DONE -> DetailBlock(
                        "Description (IA) · ${v.categorie}",
                        listOfNotNull(
                            v.description.ifBlank { null },
                            v.tagList.takeIf { it.isNotEmpty() }?.joinToString(" · ") { "#$it" },
                            v.texte.ifBlank { null }?.let { "Texte : « $it »" },
                        ).joinToString("\n\n"),
                    )
                    VISION_TO_SEND, VISION_SENT -> DetailBlock("Description (IA)", "En attente d'analyse")
                    VISION_ERROR -> DetailBlock("Description (IA)", "Échec : ${v.error ?: "inconnu"}")
                    else -> {}
                }
                if (reasons.isNotEmpty()) {
                    Text("Pourquoi elle n'est pas reconnue comme sauvegardée", style = MaterialTheme.typography.titleSmall)
                    reasons.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
                }
                if (g.status == Status.NOT_BACKED_UP) {
                    Text(
                        "Règle : une photo est sauvegardée si le dossier de sauvegarde du NAS contient un fichier de même nom " +
                            "(ou numéroté, ex. « IMG (1).jpg ») et de même taille à l'octet près.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Fermer") } },
    )
}

@Composable
private fun DetailBlock(title: String, body: String) {
    Column {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(body, style = MaterialTheme.typography.bodySmall)
    }
}
