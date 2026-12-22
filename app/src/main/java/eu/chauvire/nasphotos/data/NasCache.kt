package eu.chauvire.nasphotos.data

import android.content.Context
import eu.chauvire.nasphotos.nas.SynologyClient
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest

/**
 * Originaux du NAS téléchargés pour être lus par une autre appli (partage, sélecteur de fichiers Android).
 * Un fichier par chemin NAS, gardé tant que le cache ne dépasse pas [MAX_BYTES] (les plus anciens partent d'abord).
 */
class NasCache(context: Context, private val client: () -> SynologyClient) {
    private val dir = File(context.cacheDir, "nas_files")
    private val thumbs = File(context.cacheDir, "doc_thumbs")

    private fun hash(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray())
        .joinToString("") { "%02x".format(it) }.take(20)

    /** Emplacement en cache : nom d'origine conservé (c'est lui que verra l'appli qui reçoit le fichier). */
    private fun fileFor(path: String) = File(File(dir, hash(path)), path.substringAfterLast('/'))

    /** Copie locale complète de [nas], téléchargée si besoin. [cancelled] : interrompt un long téléchargement. */
    fun fetch(nas: NasFile, onProgress: (Long) -> Unit = {}, cancelled: () -> Boolean = { false }): File {
        val f = fileFor(nas.path)
        if (f.isFile && f.length() == nas.size) {
            f.setLastModified(System.currentTimeMillis()) // récemment servi : passe en dernier au ménage
            return f
        }
        f.parentFile!!.mkdirs()
        val tmp = File(f.parentFile, ".${f.name}.part")
        try {
            var written = 0L
            client().openDownload(nas.path).use { resp ->
                val input = resp.body!!.byteStream()
                tmp.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (cancelled()) throw InterruptedIOException("Téléchargement annulé")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        onProgress(written)
                    }
                }
            }
            if (written != nas.size) throw IOException("Téléchargement incomplet ($written / ${nas.size} octets)")
            if (!tmp.renameTo(f)) throw IOException("Écriture impossible dans le cache")
        } finally {
            tmp.delete()
        }
        trim(keep = f)
        return f
    }

    /** Miniature du NAS (FileStation), gardée sur disque. */
    fun thumbnail(path: String, size: String): File {
        val f = File(thumbs, "${hash(path)}-$size.jpg")
        if (f.isFile && f.length() > 0) return f
        thumbs.mkdirs()
        val req = okhttp3.Request.Builder().url(client().thumbUrl(path, size)).build()
        client().callFactory.newCall(req).execute().use { resp ->
            val type = resp.body?.contentType()?.type
            if (!resp.isSuccessful || type != "image") throw IOException("Pas de miniature pour $path")
            val tmp = File(thumbs, "${f.name}.part")
            tmp.outputStream().use { out -> resp.body!!.byteStream().copyTo(out) }
            tmp.renameTo(f)
        }
        return f
    }

    /** Ménage : au-delà de [MAX_BYTES], suppression des plus anciens (jamais ceux servis dans l'heure). */
    private fun trim(keep: File) {
        val files = dir.walkTopDown().filter { it.isFile && it != keep }.sortedBy { it.lastModified() }.toList()
        var total = files.sumOf { it.length() } + keep.length()
        val recent = System.currentTimeMillis() - 3600_000
        for (f in files) {
            if (total <= MAX_BYTES) break
            if (f.lastModified() > recent) continue
            total -= f.length()
            f.delete()
            f.parentFile?.takeIf { it.list().isNullOrEmpty() }?.delete()
        }
    }

    private companion object {
        const val MAX_BYTES = 2L shl 30 // 2 Go
    }
}
