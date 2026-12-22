package eu.chauvire.nasphotos.nas

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Miniature d'une vidéo du NAS, extraite sur le téléphone (File Station n'en fournit pas toujours). */
data class NasVideoThumb(val path: String)

/**
 * Lit une image de la vidéo à 1 s en ne téléchargeant que les morceaux utiles (requêtes « Range »),
 * puis la garde en JPEG dans le cache : chaque vidéo n'est analysée qu'une fois.
 */
class NasVideoThumbFetcher(
    private val data: NasVideoThumb,
    private val client: SynologyClient,
    private val cacheDir: File,
) : Fetcher {
    override suspend fun fetch(): FetchResult = withContext(Dispatchers.IO) {
        val file = File(cacheDir, sha1(data.path) + ".jpg")
        BitmapFactory.decodeFile(file.path)?.let {
            return@withContext ImageFetchResult(it.asImage(), isSampled = true, dataSource = DataSource.DISK)
        }
        val retriever = MediaMetadataRetriever()
        val source = RangeDataSource(client.callFactory, client.downloadUrl(data.path))
        val bmp = try {
            retriever.setDataSource(source)
            retriever.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480)
                ?: retriever.getFrameAtTime(0)
                ?: throw IOException("Pas d'image dans la vidéo")
        } finally {
            retriever.release()
            source.close()
        }
        cacheDir.mkdirs()
        runCatching { file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) } }
        ImageFetchResult(bmp.asImage(), isSampled = true, dataSource = DataSource.NETWORK)
    }

    class Factory(private val client: () -> SynologyClient, private val cacheDir: File) : Fetcher.Factory<NasVideoThumb> {
        override fun create(data: NasVideoThumb, options: Options, imageLoader: ImageLoader) =
            NasVideoThumbFetcher(data, client(), cacheDir)
    }

    private companion object {
        fun sha1(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/**
 * Fichier distant vu comme un fichier local par MediaMetadataRetriever : lecture par blocs de 256 Ko avec des
 * requêtes HTTP « Range », via le client du NAS (session, certificat épinglé).
 */
class RangeDataSource(private val calls: Call.Factory, private val url: String) : MediaDataSource() {
    private val blockSize = 256 * 1024
    private val blocks = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?) = size > 24
    }
    private var total = -1L

    override fun getSize(): Long {
        if (total < 0) block(0)
        return total
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        var read = 0
        while (read < size) {
            val pos = position + read
            if (total >= 0 && pos >= total) break
            val idx = pos / blockSize
            val data = block(idx)
            val inBlock = (pos - idx * blockSize).toInt()
            if (inBlock >= data.size) break
            val n = minOf(size - read, data.size - inBlock)
            System.arraycopy(data, inBlock, buffer, offset + read, n)
            read += n
        }
        return if (read == 0) -1 else read
    }

    private fun block(idx: Long): ByteArray {
        blocks[idx]?.let { return it }
        val start = idx * blockSize
        val req = Request.Builder().url(url).header("Range", "bytes=$start-${start + blockSize - 1}").build()
        val data = calls.newCall(req).execute().use { resp ->
            when (resp.code) {
                206 -> {
                    resp.header("Content-Range")?.substringAfter('/')?.toLongOrNull()?.let { total = it }
                    resp.body!!.bytes()
                }
                200 -> {
                    // serveur sans « Range » : on saute jusqu'au bloc voulu dans le flux complet
                    total = resp.body!!.contentLength()
                    val input = resp.body!!.byteStream()
                    var skipped = 0L
                    while (skipped < start) {
                        val s = input.skip(start - skipped)
                        if (s <= 0) break
                        skipped += s
                    }
                    input.readNBytesCompat(blockSize)
                }
                else -> throw IOException("HTTP ${resp.code}")
            }
        }
        blocks[idx] = data
        return data
    }

    override fun close() { blocks.clear() }

    private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
        val out = ByteArray(n)
        var r = 0
        while (r < n) {
            val k = read(out, r, n - r)
            if (k < 0) break
            r += k
        }
        return out.copyOf(r)
    }
}
