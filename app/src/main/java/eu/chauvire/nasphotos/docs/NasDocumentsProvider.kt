package eu.chauvire.nasphotos.docs

import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import eu.chauvire.nasphotos.App
import eu.chauvire.nasphotos.R
import eu.chauvire.nasphotos.data.Collection
import eu.chauvire.nasphotos.data.Media
import eu.chauvire.nasphotos.data.NasFile
import kotlinx.coroutines.runBlocking
import java.io.FileNotFoundException

/** Identifiants de documents : « root », « d:<collection>:<chemin> » (dossier), « f:<collection>:<chemin> » (fichier). */
object NasDocs {
    const val AUTHORITY = "eu.chauvire.nasphotos.documents"
    const val ROOT = "root"

    fun dirId(collection: Long, path: String) = "d:$collection:$path"
    fun fileId(collection: Long, path: String) = "f:$collection:$path"
    fun fileUri(collection: Long, path: String): Uri = DocumentsContract.buildDocumentUri(AUTHORITY, fileId(collection, path))

    /** (type, collection, chemin) ; null pour la racine ou un identifiant inconnu. */
    fun parse(id: String): Triple<Char, Long, String>? {
        val parts = id.split(':', limit = 3)
        if (parts.size != 3 || parts[0].length != 1) return null
        return Triple(parts[0][0], parts[1].toLongOrNull() ?: return null, parts[2])
    }
}

/**
 * Le NAS comme source du sélecteur de fichiers Android (« Parcourir », pièces jointes…), comme Google Drive :
 * Sauvegarde et collections, avec leurs sous-dossiers. L'arborescence vient de l'index local (consultable hors
 * connexion) ; l'original n'est téléchargé que lorsqu'une appli l'ouvre.
 */
class NasDocumentsProvider : DocumentsProvider() {

    // onCreate d'un provider passe avant Application.onCreate : le dépôt n'est lu qu'à l'usage
    private val repo get() = (context!!.applicationContext as App).repo

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val c = MatrixCursor(projection ?: ROOT_COLUMNS)
        if (!repo.client.config.isComplete) return c
        c.newRow().apply {
            add(Root.COLUMN_ROOT_ID, NasDocs.ROOT)
            add(Root.COLUMN_DOCUMENT_ID, NasDocs.ROOT)
            add(Root.COLUMN_TITLE, context!!.getString(R.string.app_name))
            add(Root.COLUMN_SUMMARY, repo.client.config.account)
            add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
            add(Root.COLUMN_MIME_TYPES, "image/*\nvideo/*")
            add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_SEARCH)
        }
        return c
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val c = MatrixCursor(projection ?: DOC_COLUMNS)
        if (documentId == NasDocs.ROOT) {
            addDir(c, NasDocs.ROOT, context!!.getString(R.string.app_name)); return c
        }
        val (type, coll, path) = NasDocs.parse(documentId) ?: throw FileNotFoundException(documentId)
        when (type) {
            'd' -> addDir(c, documentId, dirName(coll, path))
            'f' -> addFile(c, file(coll, path))
            else -> throw FileNotFoundException(documentId)
        }
        return c
    }

    override fun queryChildDocuments(parentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val c = MatrixCursor(projection ?: DOC_COLUMNS)
        if (parentId == NasDocs.ROOT) {
            roots().forEach { addDir(c, NasDocs.dirId(it.id, it.path), it.name) }
            return c
        }
        val (type, coll, path) = NasDocs.parse(parentId) ?: throw FileNotFoundException(parentId)
        if (type != 'd') throw FileNotFoundException(parentId)
        val (dirs, files) = runBlocking { repo.dao.childFolders(coll, path) to repo.dao.filesIn(coll, path) }
        // années / mois les plus récents d'abord
        dirs.sortedByDescending { it.path }.forEach { addDir(c, NasDocs.dirId(coll, it.path), it.path.substringAfterLast('/')) }
        files.sortedByDescending { it.mtime }.forEach { addFile(c, it) }
        return c
    }

    override fun querySearchDocuments(rootId: String, query: String, projection: Array<out String>?): Cursor {
        val c = MatrixCursor(projection ?: DOC_COLUMNS)
        val q = query.trim()
        if (q.isEmpty()) return c
        runBlocking { roots().flatMap { repo.dao.searchFiles(it.id, "%$q%") } }
            .distinctBy { it.path }.sortedByDescending { it.mtime }.take(200).forEach { addFile(c, it) }
        return c
    }

    override fun getDocumentType(documentId: String): String {
        if (documentId == NasDocs.ROOT) return Document.MIME_TYPE_DIR
        val (type, _, path) = NasDocs.parse(documentId) ?: throw FileNotFoundException(documentId)
        return if (type == 'd') Document.MIME_TYPE_DIR else Media.mimeOf(path.substringAfterLast('/'))
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r") throw UnsupportedOperationException("Lecture seule")
        val (type, coll, path) = NasDocs.parse(documentId) ?: throw FileNotFoundException(documentId)
        if (type != 'f') throw FileNotFoundException(documentId)
        val nas = file(coll, path)
        val local = try {
            repo.cache.fetch(nas, cancelled = { signal?.isCanceled == true })
        } catch (e: Exception) {
            throw FileNotFoundException("NAS injoignable ou fichier absent : ${e.message}")
        }
        return ParcelFileDescriptor.open(local, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun openDocumentThumbnail(documentId: String, sizeHint: Point?, signal: CancellationSignal?): AssetFileDescriptor {
        val (_, _, path) = NasDocs.parse(documentId) ?: throw FileNotFoundException(documentId)
        val size = if ((sizeHint?.x ?: 0) <= 320) "small" else "medium"
        val f = try {
            repo.cache.thumbnail(path, size)
        } catch (e: Exception) {
            throw FileNotFoundException(e.message)
        }
        return AssetFileDescriptor(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY), 0, f.length())
    }

    // ------------------------------------------------------------------

    private fun roots(): List<Collection> = runBlocking { repo.roots() }

    private fun file(coll: Long, path: String): NasFile =
        runBlocking { repo.dao.file(coll, path) } ?: throw FileNotFoundException(path)

    /** Racine d'une vue : nom de la vue ; sinon nom du dossier. */
    private fun dirName(coll: Long, path: String) =
        roots().firstOrNull { it.id == coll && it.path == path }?.name ?: path.substringAfterLast('/')

    private fun addDir(c: MatrixCursor, id: String, name: String) = c.newRow().apply {
        add(Document.COLUMN_DOCUMENT_ID, id)
        add(Document.COLUMN_DISPLAY_NAME, name)
        add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
        add(Document.COLUMN_FLAGS, 0)
        add(Document.COLUMN_SIZE, null)
        add(Document.COLUMN_LAST_MODIFIED, null)
    }

    private fun addFile(c: MatrixCursor, f: NasFile) = c.newRow().apply {
        add(Document.COLUMN_DOCUMENT_ID, NasDocs.fileId(f.collection, f.path))
        add(Document.COLUMN_DISPLAY_NAME, f.name)
        add(Document.COLUMN_MIME_TYPE, Media.mimeOf(f.name))
        add(Document.COLUMN_FLAGS, Document.FLAG_SUPPORTS_THUMBNAIL)
        add(Document.COLUMN_SIZE, f.size)
        add(Document.COLUMN_LAST_MODIFIED, f.mtime * 1000)
    }

    private companion object {
        val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY,
            Root.COLUMN_ICON, Root.COLUMN_MIME_TYPES, Root.COLUMN_FLAGS,
        )
        val DOC_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_FLAGS, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
        )
    }
}
