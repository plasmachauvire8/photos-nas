package eu.chauvire.nasphotos.ui

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.request.ImageRequest
import eu.chauvire.nasphotos.data.GalleryItem
import eu.chauvire.nasphotos.data.Status
import eu.chauvire.nasphotos.nas.NasVideoThumb
import eu.chauvire.nasphotos.nas.SynologyClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val ColorBackedUp = Color(0xFF43A047)
val ColorNotBackedUp = Color(0xFFFB8C00)
val ColorNasOnly = Color(0xFF42A5F5)

fun statusLabel(s: Status) = when (s) {
    Status.BACKED_UP -> "Sauvegardée sur le NAS"
    Status.NOT_BACKED_UP -> "Pas encore sauvegardée"
    Status.NAS_ONLY -> "Sur le NAS uniquement"
}

@Composable
fun StatusBadge(status: Status, modifier: Modifier = Modifier, size: Dp = 18.dp) {
    val (icon, color) = when (status) {
        Status.BACKED_UP -> Icons.Filled.CloudDone to ColorBackedUp
        Status.NOT_BACKED_UP -> Icons.Filled.CloudOff to ColorNotBackedUp
        Status.NAS_ONLY -> Icons.Filled.Cloud to ColorNasOnly
    }
    Box(
        modifier.background(Color.Black.copy(alpha = 0.55f), CircleShape).padding(3.dp),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, statusLabel(status), tint = color, modifier = Modifier.size(size)) }
}

/** Miniature de grille : locale si la photo est encore sur le téléphone, sinon générée par le NAS. */
fun thumbRequest(ctx: Context, client: SynologyClient, g: GalleryItem, useOriginal: Boolean = false): ImageRequest {
    val local = g.local
    if (local != null) return ImageRequest.Builder(ctx).data(Uri.parse(local.uri)).size(320).build()
    val path = g.nas!!.path
    // File Station ne génère souvent pas de miniature vidéo : image extraite de la vidéo elle-même
    if (g.isVideo) return ImageRequest.Builder(ctx).data(NasVideoThumb(path)).memoryCacheKey("thumb:$path").build()
    if (useOriginal) return originalRequest(ctx, client, g, size = 320)
    return ImageRequest.Builder(ctx)
        .data(client.thumbUrl(path, "medium"))
        .memoryCacheKey("thumb:$path")
        .diskCacheKey("thumb:$path")
        .build()
}

/** Original du NAS (visionneuse). La miniature déjà en mémoire sert d'aperçu pendant le chargement. */
fun originalRequest(ctx: Context, client: SynologyClient, g: GalleryItem, size: Int? = null): ImageRequest {
    val path = g.nas!!.path
    return ImageRequest.Builder(ctx)
        .data(client.downloadUrl(path))
        .diskCacheKey("orig:$path")
        .placeholderMemoryCacheKey("thumb:$path")
        .apply { if (size != null) size(size).memoryCacheKey("orig$size:$path") }
        .build()
}

private val monthFmt = SimpleDateFormat("LLLL yyyy", Locale.FRENCH)
private val dateFmt = SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.FRENCH)

fun monthLabel(ms: Long) = monthFmt.format(Date(ms)).replaceFirstChar { it.titlecase(Locale.FRENCH) }
fun dateLabel(ms: Long) = dateFmt.format(Date(ms)).replaceFirstChar { it.titlecase(Locale.FRENCH) }

fun sizeLabel(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f Go".format(Locale.FRENCH, bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.1f Mo".format(Locale.FRENCH, bytes / (1L shl 20).toDouble())
    else -> "${bytes / 1024} Ko"
}

fun durationLabel(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
