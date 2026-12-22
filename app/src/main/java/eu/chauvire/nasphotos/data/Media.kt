package eu.chauvire.nasphotos.data

import android.content.ContentResolver
import android.content.ContentUris
import android.provider.MediaStore

object Media {
    private val IMAGE = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "heic" to "image/heic",
        "heif" to "image/heif", "webp" to "image/webp", "gif" to "image/gif", "dng" to "image/x-adobe-dng",
        "avif" to "image/avif", "bmp" to "image/bmp",
    )
    private val VIDEO = mapOf(
        "mp4" to "video/mp4", "m4v" to "video/mp4", "mov" to "video/quicktime", "3gp" to "video/3gpp",
        "mkv" to "video/x-matroska", "webm" to "video/webm", "avi" to "video/x-msvideo",
    )

    private fun ext(name: String) = name.substringAfterLast('.', "").lowercase()
    fun isMedia(name: String) = ext(name).let { it in IMAGE || it in VIDEO }
    fun mimeOf(name: String) = ext(name).let { IMAGE[it] ?: VIDEO[it] ?: "application/octet-stream" }

    /** Toutes les photos et vidéos visibles du téléphone (hors corbeille et fichiers en cours d'écriture). */
    fun queryLocal(resolver: ContentResolver): List<LocalItem> {
        val uri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val cols = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
            MediaStore.MediaColumns.DURATION,
            MediaStore.MediaColumns.DATE_ADDED,
        )
        val sel = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?, ?)"
        val args = arrayOf(
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString(),
        )
        val out = ArrayList<LocalItem>()
        resolver.query(uri, cols, sel, args, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val video = c.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                val name = c.getString(2) ?: continue
                val taken = c.getLong(4).takeIf { it > 0 } ?: (c.getLong(5) * 1000)
                val base = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                out += LocalItem(
                    id = id,
                    uri = ContentUris.withAppendedId(base, id).toString(),
                    name = name,
                    size = c.getLong(3),
                    dateTaken = taken,
                    mime = c.getString(6) ?: mimeOf(name),
                    relativePath = c.getString(7) ?: "",
                    width = c.getInt(8),
                    height = c.getInt(9),
                    durationMs = c.getLong(10),
                    dateAdded = c.getLong(11) * 1000,
                )
            }
        }
        return out
    }
}
