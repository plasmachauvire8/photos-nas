package eu.chauvire.nasphotos.data

import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.provider.MediaStore
import eu.chauvire.nasphotos.nas.LocalFileException
import eu.chauvire.nasphotos.nas.NasException
import eu.chauvire.nasphotos.nas.NasUnreachableException
import eu.chauvire.nasphotos.nas.OtpRequiredException
import eu.chauvire.nasphotos.nas.RepeatedFailureException
import java.io.FileNotFoundException
import eu.chauvire.nasphotos.nas.SynologyClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.IOException

class Repository(
    private val context: Context,
    private val db: AppDb,
    val client: SynologyClient,
    val settings: Settings,
) {
    val dao = db.dao()
    /** Journal d'événements (envoyé seulement si un webhook est configuré). */
    val journal = Journal(context, settings).also { j -> client.onEvent = { event, fields -> j.log(event, *fields) } }
    /** Description des photos par l'IA (fournisseur choisi par l'utilisateur, désactivée par défaut). */
    val vision = Vision(context, db.visionDao(), settings, journal) { client }
    private val locals = MutableStateFlow<List<LocalItem>?>(null)

    val collections: Flow<List<Collection>> = dao.observeCollections()

    /** Originaux du NAS servis aux autres applis (partage, sélecteur de fichiers). */
    val cache = NasCache(context) { client }

    /** Vues du NAS : la sauvegarde puis chaque collection (id, nom, dossier racine). */
    suspend fun roots(): List<Collection> {
        val backup = client.config.backupFolder.trimEnd('/')
        val head = if (backup.isEmpty()) emptyList() else listOf(Collection(BACKUP_COLLECTION, "Sauvegarde", backup))
        return head + dao.collectionList()
    }

    /**
     * Galerie d'une vue, triée par date décroissante (null tant que la MediaStore n'est pas lue).
     * [BACKUP_COLLECTION] : téléphone + dossier de sauvegarde ; sinon le contenu d'une collection du NAS.
     */
    fun items(collection: Long): Flow<List<GalleryItem>?> =
        combine(locals, dao.observeFiles(collection), dao.observeMetas()) { l, n, m ->
            val metas = m.associateBy { meta -> meta.nasPath }
            l?.let { if (collection == BACKUP_COLLECTION) Matcher.merge(it, n, metas) else Matcher.collectionItems(it, n, metas) }
        }.flowOn(Dispatchers.Default)

    suspend fun reloadLocal() = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val list = Media.queryLocal(context.contentResolver)
        locals.value = list
        rememberMetas()
        journal.log("local_reload", "count" to list.size, "videos" to list.count { Media.mimeOf(it.name).startsWith("video") },
            "bytes" to list.sumOf { it.size }, "duration_ms" to System.currentTimeMillis() - t0)
    }

    /** Mémorise date / dossier d'origine des photos sauvegardées, pour pouvoir les afficher et restaurer plus tard. */
    private suspend fun rememberMetas(only: List<GalleryItem>? = null) {
        val list = only ?: items(BACKUP_COLLECTION).first() ?: return
        val metas = Matcher.metasFor(list)
        if (metas.isNotEmpty()) dao.upsertMetas(metas)
    }

    suspend fun addCollection(name: String, path: String) =
        dao.insertCollection(Collection(name = name.trim(), path = path.trimEnd('/')))

    suspend fun removeCollection(c: Collection) {
        dao.deleteCollection(c)
        dao.clearCollection(c.id)
    }

    // ------------------------------------------------------------ comptes

    /** Garde les réglages du compte actif dans son profil (avant de passer à un autre compte). */
    suspend fun snapshotProfile() = withContext(Dispatchers.IO) {
        settings.snapshotActive(dao.collectionList().map { it.name to it.path })
    }

    /** Le compte a changé : l'index du NAS (même chemin, autre utilisateur, ex. /home) ne vaut plus rien. */
    suspend fun forgetNasIndex() = withContext(Dispatchers.IO) {
        dao.clearCollection(BACKUP_COLLECTION)
        settings.lastScan = 0
    }

    /**
     * Passe au compte [account] enregistré : réglages, jeton 2FA, sauvegarde automatique, affichage et collections
     * du profil. Refusé tant que des envois attendent (ils partiraient sous l'autre compte).
     */
    suspend fun switchProfile(account: String) = withContext(Dispatchers.IO) {
        if (dao.pendingCount() > 0) throw NasException("Envois en attente : les terminer ou vider la file avant de changer de compte")
        snapshotProfile()
        val target = settings.activate(account)
        dao.collectionList().forEach { removeCollection(it) }
        target.forEach { (name, path) -> addCollection(name, path) }
        forgetNasIndex()
        client.updateConfig(settings.load())
    }

    // ------------------------------------------------------------ indexation du NAS

    /**
     * Indexe le dossier d'une collection, sous-dossiers compris (ex. Camera/2024/05, Screenshots/2024/06…).
     * Un dossier dont la date de modification n'a pas changé n'est pas relisté (ajouter ou supprimer un fichier
     * change la date de son dossier parent) : seuls ses sous-dossiers sont revérifiés.
     */
    suspend fun scanNas(collection: Long, full: Boolean, progress: (String) -> Unit) = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        val kind = if (collection == BACKUP_COLLECTION) "sauvegarde" else "collection"
        try {
            val (checked, listed) = scanNasInner(collection, full, progress) ?: return@withContext
            journal.log("nas_scan", "collection" to kind, "full" to full, "folders_checked" to checked,
                "folders_listed" to listed, "files" to dao.fileCount(collection),
                "duration_ms" to System.currentTimeMillis() - t0, "nas_url" to client.activeUrlKind)
        } catch (e: Exception) {
            journal.log("nas_scan_error", "collection" to kind, "full" to full, "exception" to e.javaClass.simpleName,
                "code" to (e as? NasException)?.code, "error" to e.message,
                "duration_ms" to System.currentTimeMillis() - t0)
            throw e
        }
    }

    /** Renvoie (dossiers vérifiés, dossiers relus), ou null si rien à indexer. */
    private suspend fun scanNasInner(collection: Long, full: Boolean, progress: (String) -> Unit): Pair<Int, Int>? {
        val root = if (collection == BACKUP_COLLECTION) client.config.backupFolder.trimEnd('/')
        else dao.collection(collection)?.path ?: return null
        if (root.isEmpty() && !client.config.uploads) {
            progress("Consultation seule : choisir une collection en touchant le titre de la galerie"); return null
        }
        if (root.isEmpty()) throw NasException("Dossier de sauvegarde non configuré")
        var known = dao.folders(collection).associateBy { it.path }
        // dossier racine modifié dans les réglages : on repart de zéro
        if (full || known.values.any { it.path != root && !it.path.startsWith("$root/") }) {
            dao.clearCollection(collection); known = emptyMap()
        }
        val rootInfo = client.getInfo(listOf(root))[root]
            ?: throw NasException("Dossier introuvable sur le NAS : $root")

        val queue = ArrayDeque(listOf(root to rootInfo.mtime))
        var listed = 0
        var checked = 0
        while (queue.isNotEmpty()) {
            val (path, fresh) = queue.removeFirst()
            val cached = known[path]
            checked++
            if (cached != null && cached.mtime >= 0 && cached.mtime == fresh) {
                // contenu direct inchangé : on ne revérifie que la date des sous-dossiers, par lots
                val children = dao.childFolders(collection, path).map { it.path }
                val infos = children.chunked(100).flatMap { client.getInfo(it).entries }.associate { it.key to it.value }
                for (child in children) {
                    val info = infos[child]
                    if (info == null) dao.deleteTree(collection, child) else queue += child to info.mtime
                }
            } else {
                listed++
                progress("Lecture de ${path.removePrefix(root).ifEmpty { "/" }}…")
                val entries = client.list(path)
                val files = entries.filter { !it.isDir && Media.isMedia(it.name) }
                    .map { NasFile(collection, it.path, path, it.name, it.size, it.mtime) }
                val subs = entries.filter { it.isDir && !eu.chauvire.nasphotos.nas.isSystemFolder(it.name) }
                dao.replaceFolder(
                    NasFolder(collection, path, path.substringBeforeLast('/'), fresh),
                    files,
                    subs.map { NasFolder(collection, it.path, path, it.mtime) },
                )
                subs.forEach { queue += it.path to it.mtime }
            }
        }
        if (collection == BACKUP_COLLECTION) {
            settings.lastScan = System.currentTimeMillis()
            rememberMetas()
        }
        progress("$checked dossiers vérifiés, $listed relus, ${dao.fileCount(collection)} fichiers sur le NAS")
        return checked to listed
    }

    // ------------------------------------------------------------ suppression locale

    /**
     * Revérifie sur le NAS, juste avant la suppression, que chaque fichier existe encore avec la même taille.
     * Seuls les éléments confirmés sont renvoyés (et leurs métadonnées enregistrées).
     */
    suspend fun verifyOnNas(selection: List<GalleryItem>): List<GalleryItem> = withContext(Dispatchers.IO) {
        val candidates = selection.filter { it.status == Status.BACKED_UP && it.local != null && it.nas != null }
        val infos = candidates.map { it.nas!!.path }.chunked(100)
            .flatMap { client.getInfo(it).entries }.associate { it.key to it.value }
        val ok = candidates.filter { g ->
            val info = infos[g.nas!!.path]
            info != null && !info.isDir && info.size == g.local!!.size
        }
        rememberMetas(ok)
        journal.log("delete_verify", "selected" to selection.size, "candidates" to candidates.size, "confirmed" to ok.size,
            "bytes" to ok.sumOf { it.local!!.size })
        ok
    }

    /** Demande système de suppression (une seule confirmation pour tout le lot). */
    fun deleteRequest(items: List<GalleryItem>): IntentSender {
        val uris = items.mapNotNull { it.local?.uri }.distinct().map(Uri::parse)
        return MediaStore.createDeleteRequest(context.contentResolver, uris).intentSender
    }

    // ------------------------------------------------------------ envoi vers le NAS

    val tasks: Flow<List<UploadTask>> = dao.observeTasks()

    /** Envoi en cours (même processus que l'interface) : nom, avancement, reste à faire. */
    data class UploadProgress(val name: String, val fraction: Float, val remaining: Int)
    val uploadProgress = MutableStateFlow<UploadProgress?>(null)

    /** Rangement prévu sur le NAS pour chaque dossier du téléphone (appris sur la sauvegarde existante). */
    fun destinationPatterns(items: List<GalleryItem>, folders: Iterable<String>): Map<String, Pair<String, Boolean>> {
        val learned = Layout.learn(items)
        val root = client.config.backupFolder.trimEnd('/')
        return folders.associateWith { f -> Layout.patternFor(f, root, learned) to (f in learned) }
    }

    /** Met en file des photos non sauvegardées. Envoi manuel : une tâche en échec repart de zéro. */
    suspend fun enqueue(items: List<GalleryItem>, auto: Boolean): Int {
        val now = System.currentTimeMillis()
        val tasks = items.filter { it.status == Status.NOT_BACKED_UP && it.local != null }.map { g ->
            val l = g.local!!
            UploadTask(l.id, l.uri, l.name, l.size, l.dateTaken, l.relativePath, l.mime, TASK_PENDING, null, 0, auto, now)
        }
        if (auto) dao.insertTasks(tasks) else tasks.forEach { dao.upsertTask(it) }
        return tasks.size
    }

    /** Sélection de la sauvegarde automatique, selon ses options. */
    suspend fun enqueueAuto(s: BackupSettings): Int {
        val all = items(BACKUP_COLLECTION).first() ?: return 0
        val candidates = all.filter { g ->
            val l = g.local
            g.status == Status.NOT_BACKED_UP && l != null && l.relativePath in s.folders &&
                (s.videos || !g.isVideo) && (s.includeExisting || l.dateAdded >= s.since)
        }
        return enqueue(candidates, auto = true)
    }

    /** Incrémenté par « Tout annuler » : un passage lancé avant s'arrête et ne remet rien en file. */
    @Volatile var cancelGeneration = 0; private set

    /** Vide toute la file et coupe l'envoi en cours. Rien n'est supprimé du téléphone ni du NAS. */
    suspend fun cancelAll() = withContext(Dispatchers.IO) {
        journal.log("cancel_all", "running" to (uploadProgress.value != null))
        cancelGeneration++
        client.cancelUpload()
        dao.clearTasks()
        uploadProgress.value = null
    }

    suspend fun retryFailedTasks() = dao.retryFailed()
    suspend fun removeTask(localId: Long) = dao.deleteTask(localId)
    suspend fun clearFailedTasks() = dao.clearFailed()

    /**
     * Envoie la file, dans le rangement appris. Rien n'est écrasé sur le NAS : un fichier du même nom et de même
     * taille compte comme déjà sauvegardé, sinon la photo est envoyée sous un nouveau nom (« IMG (1).jpg »), une seule
     * fois : cette copie est reconnue aux passages suivants.
     * Chaque envoi est vérifié (taille relue sur le NAS). Lève une IOException si le réseau / la session manque :
     * les tâches restent en file pour le prochain passage. Un échec n'est retenté qu'au passage suivant.
     * Un fichier illisible ou modifié pendant l'envoi est mis en échec sans bloquer les suivants.
     * [generation] : valeur de [cancelGeneration] au début du passage (s'arrête si « Tout annuler » entre-temps).
     */
    /** Bilan du dernier passage (journal) : envoyées, déjà présentes, échecs. */
    data class PassStats(var sent: Int = 0, var alreadyThere: Int = 0, var failed: Int = 0, var bytes: Long = 0)
    val lastPass = PassStats()
    /** Un seul passage à la fois (périodique, nouvelle photo et manuel se chevauchaient sur les mêmes tâches). */
    val passLock = kotlinx.coroutines.sync.Mutex()

    suspend fun processQueue(generation: Int = cancelGeneration): Int = withContext(Dispatchers.IO) {
        lastPass.sent = 0; lastPass.alreadyThere = 0; lastPass.failed = 0; lastPass.bytes = 0
        val all = items(BACKUP_COLLECTION).first() ?: run { reloadLocal(); items(BACKUP_COLLECTION).first() }.orEmpty()
        val learned = Layout.learn(all)
        val localKeys = all.mapNotNullTo(HashSet()) { g -> g.local?.let { Matcher.key(it.name, it.size) } }
        if (!client.config.uploads) throw NasException("Compte en consultation seule : envoi désactivé")
        val root = client.config.backupFolder.trimEnd('/')
        if (root.isEmpty()) throw NasException("Dossier de sauvegarde non configuré")
        val resolver = context.contentResolver
        var sent = 0
        fun cancelled() = cancelGeneration != generation
        // échecs des passages précédents : une seule nouvelle tentative, après les photos en attente
        val retries = ArrayDeque(dao.retryableFailedIds())
        suspend fun next(): UploadTask? {
            dao.nextPending()?.let { return it }
            while (retries.isNotEmpty()) {
                dao.task(retries.removeFirst())?.takeIf { it.state == TASK_FAILED && it.attempts < 3 }?.let { return it }
            }
            return null
        }
        val folderReady = HashSet<String>() // dossiers créés (ou vérifiés) pendant ce passage
        // même erreur NAS sur plusieurs photos de suite : le passage s'arrête au lieu de tout essayer
        var streak = 0
        var streakCode: Int? = null
        var lastFlush = System.currentTimeMillis()
        var sendTimes = true
        try {
            while (!cancelled()) {
                // long passage : le journal part en route, pas seulement à la fin
                if (System.currentTimeMillis() - lastFlush > JOURNAL_FLUSH_MS) {
                    runCatching { journal.flush() }; lastFlush = System.currentTimeMillis()
                }
                val queued = next() ?: break
                // photo modifiée depuis sa mise en file (retouche, capture recadrée) : la taille notée ne vaut plus
                val t = currentSize(queued.uri)?.let { queued.copy(size = it) } ?: queued
                val remaining = dao.pendingCount() + retries.size
                dao.upsertTask(t.copy(state = TASK_RUNNING))
                if (cancelled()) { dao.deleteTask(t.localId); break }
                val dest = Layout.resolve(Layout.patternFor(t.relativePath, root, learned), t.dateTaken)
                uploadProgress.value = UploadProgress(t.name, 0f, remaining)
                var step = "préparation"
                val started = System.currentTimeMillis()
                // champs communs aux événements de cette photo
                fun ctx(vararg more: Pair<String, Any?>) = arrayOf<Pair<String, Any?>>(
                    "name" to t.name, "folder" to t.relativePath, "dest" to dest, "size" to t.size, "mime" to t.mime,
                    "auto" to t.auto, "attempt" to t.attempts + 1, "remaining" to remaining, "step" to step,
                    "duration_ms" to System.currentTimeMillis() - started,
                ) + more
                if (t.size != queued.size) journal.log("upload_size_changed", *ctx("queued_size" to queued.size))
                try {
                    val existing = dao.filesIn(BACKUP_COLLECTION, dest)
                    if (Matcher.copyOf(t.name, t.size, existing, localKeys) != null) {
                        journal.log("upload_skip", *ctx("reason" to "déjà dans l'index"))
                        lastPass.alreadyThere++
                        dao.deleteTask(t.localId); continue
                    }
                    // dossier créé à part : une erreur de création est distinguée d'une erreur d'envoi
                    if (existing.isEmpty() && folderReady.add(dest)) {
                        step = "création du dossier"
                        client.createFolder(dest)
                    }
                    step = "envoi"
                    val taken = existing.map { it.name }.toMutableSet()
                    var name = Layout.uniqueName(t.name, taken)
                    var lastReport = 0L
                    fun sendOnce(n: String, times: Boolean) = client.upload(
                        dest, n, t.size, t.dateTaken, t.mime,
                        open = { resolver.openInputStream(Uri.parse(t.uri)) ?: throw FileNotFoundException(t.uri) },
                        onProgress = { done ->
                            if (done - lastReport > 512 * 1024 || done == t.size) {
                                lastReport = done
                                uploadProgress.value = UploadProgress(t.name, done.toFloat() / t.size.coerceAtLeast(1), remaining)
                            }
                        },
                        withTimes = times,
                    )
                    // 401 (erreur inconnue de DSM) : un essai sans les dates ; s'il passe, le reste du passage s'en passe
                    fun send(n: String): Boolean {
                        if (!sendTimes) return sendOnce(n, false)
                        return try {
                            sendOnce(n, true)
                        } catch (e: NasException) {
                            if (e.code != 401) throw e
                            lastReport = 0
                            val ok = sendOnce(n, false)
                            sendTimes = false
                            journal.log("upload_without_times", *ctx("code" to e.code, "nas_response" to e.raw))
                            ok
                        }
                    }
                    var alreadyThere = false
                    while (!send(name)) {
                        // nom déjà pris sur le NAS (index pas à jour) : même taille → c'est déjà la même photo
                        val info = client.getInfo(listOf("$dest/$name"))["$dest/$name"]
                        if (info != null && info.size == t.size) { alreadyThere = true; break }
                        taken += name
                        name = Layout.uniqueName(t.name, taken)
                    }
                    step = "vérification"
                    val info = client.getInfo(listOf("$dest/$name"))["$dest/$name"]
                    if (info == null || info.size != t.size) {
                        throw NasException("Vérification après envoi : fichier absent ou taille différente sur le NAS")
                    }
                    dao.insertFiles(listOf(NasFile(BACKUP_COLLECTION, "$dest/$name", dest, name, info.size, info.mtime)))
                    dao.deleteTask(t.localId)
                    streak = 0
                    if (!alreadyThere) sent++
                    val ms = System.currentTimeMillis() - started
                    if (alreadyThere) lastPass.alreadyThere++ else { lastPass.sent++; lastPass.bytes += t.size }
                    journal.log(
                        if (alreadyThere) "upload_skip" else "upload_ok",
                        *ctx("final_name" to name, "renamed" to (name != t.name),
                            "kbps" to if (ms > 0) t.size * 8 / ms else null,
                            "reason" to if (alreadyThere) "déjà sur le NAS" else null),
                    )
                } catch (e: FileNotFoundException) {
                    journal.log("upload_skip", *ctx("reason" to "absente du téléphone", "error" to e.message))
                    dao.deleteTask(t.localId) // supprimée du téléphone entre-temps
                } catch (e: IOException) {
                    // « Tout annuler » pendant l'envoi : la tâche a été retirée, ne pas la remettre
                    if (cancelled()) { journal.log("upload_cancelled", *ctx()); dao.deleteTask(t.localId); break }
                    val permanent = e is NasException && e.code in SynologyClient.PERMANENT_ERRORS
                    if (e is LocalFileException || e is NasException && e !is NasUnreachableException && e !is OtpRequiredException) {
                        lastPass.failed++
                    }
                    journal.log(
                        if (e is NasException || e is LocalFileException) "upload_error" else "upload_network_error",
                        *ctx("code" to (e as? NasException)?.code, "error" to e.message,
                            "exception" to e.javaClass.simpleName, "cause" to e.cause?.let { "${it.javaClass.simpleName}: ${it.message}" },
                            "permanent" to permanent, "nas_url" to client.activeUrlKind,
                            "nas_response" to (e as? NasException)?.raw),
                    )
                    when (e) {
                        is NasUnreachableException, is OtpRequiredException -> {
                            dao.upsertTask(t.copy(state = TASK_PENDING)); throw e
                        }
                        is NasException -> {
                            // erreur qui se reproduira à l'identique : pas de nouvel essai automatique
                            val attempts = if (e.code in SynologyClient.PERMANENT_ERRORS) 3 else t.attempts + 1
                            dao.upsertTask(t.copy(state = TASK_FAILED, attempts = attempts, error = "${e.message} — $step"))
                            folderReady.remove(dest)
                            // droits, quota, disque plein : inutile d'essayer les suivantes
                            if (e.code in setOf(105, 407, 415, 416)) throw e
                            if (!permanent) {
                                if (e.code == streakCode) streak++ else { streakCode = e.code; streak = 1 }
                                if (streak >= MAX_FAILURE_STREAK) {
                                    journal.log("pass_abort", "code" to e.code, "streak" to streak, "error" to e.message,
                                        "step" to step, "nas_response" to e.raw)
                                    throw RepeatedFailureException(
                                        "Envoi arrêté : $streak échecs de suite — ${e.message} ($step)", e.code,
                                    )
                                }
                            }
                        }
                        // propre à ce fichier : on passe au suivant (sinon, premier de la file, il la bloque pour toujours)
                        is LocalFileException ->
                            dao.upsertTask(t.copy(state = TASK_FAILED, attempts = t.attempts + 1, error = e.message))
                        else -> { dao.upsertTask(t.copy(state = TASK_PENDING)); throw e } // réseau : prochain passage
                    }
                }
            }
        } finally {
            uploadProgress.value = null
        }
        sent
    }

    /** Taille réelle du fichier, lue sur le fichier lui-même (null si inconnue, vide ou absent : l'envoi tranchera). */
    private fun currentSize(uri: String): Long? = runCatching {
        context.contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { it.statSize }
    }.getOrNull()?.takeIf { it > 0 }

    // ------------------------------------------------------------ restauration sur le téléphone

    /** Retélécharge l'original dans la MediaStore, à son dossier d'origine si on le connaît. */
    suspend fun restore(item: GalleryItem, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val nas = item.nas ?: throw NasException("Pas de copie sur le NAS")
        val meta = dao.meta(nas.path)
        val video = item.isVideo
        val collection = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        // Les collections Images/Video n'acceptent que certains dossiers racine
        val allowed = if (video) listOf("DCIM/", "Movies/", "Pictures/") else listOf("DCIM/", "Pictures/")
        val relPath = meta?.relativePath?.takeIf { p -> allowed.any { p.startsWith(it) } }
            ?: if (video) "Movies/Photos NAS/" else "Pictures/Photos NAS/"

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, nas.name)
            put(MediaStore.MediaColumns.MIME_TYPE, item.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            put(MediaStore.MediaColumns.DATE_TAKEN, item.dateTaken)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore a refusé la création du fichier")
        try {
            var written = 0L
            client.openDownload(nas.path).use { resp ->
                val input = resp.body!!.byteStream()
                resolver.openOutputStream(uri)!!.use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        if (nas.size > 0) onProgress(written.toFloat() / nas.size)
                    }
                }
            }
            if (written != nas.size) throw IOException("Téléchargement incomplet ($written / ${nas.size} octets)")
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            // la MediaStore relit le fichier à la fin de l'écriture : sans EXIF, elle prendrait « maintenant »
            runCatching {
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.DATE_TAKEN, item.dateTaken) }, null, null)
            }
        } catch (e: Throwable) {
            resolver.delete(uri, null, null)
            throw e
        }
        reloadLocal()
    }
}

/** Échecs identiques de suite (même code NAS) avant d'arrêter le passage. */
private const val MAX_FAILURE_STREAK = 5
/** Envoi du journal pendant un long passage. */
private const val JOURNAL_FLUSH_MS = 60_000L
