package eu.chauvire.nasphotos.ui

import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.provider.DocumentsContract
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import eu.chauvire.nasphotos.App
import eu.chauvire.nasphotos.backup.BackupScheduler
import eu.chauvire.nasphotos.data.BACKUP_COLLECTION
import eu.chauvire.nasphotos.data.AiConfig
import eu.chauvire.nasphotos.data.BackupSettings
import eu.chauvire.nasphotos.data.JournalConfig
import eu.chauvire.nasphotos.data.UploadTask
import eu.chauvire.nasphotos.data.Collection
import eu.chauvire.nasphotos.data.FreeSpace
import eu.chauvire.nasphotos.data.GalleryItem
import eu.chauvire.nasphotos.data.NasConfig
import eu.chauvire.nasphotos.data.Status
import eu.chauvire.nasphotos.docs.NasDocs
import eu.chauvire.nasphotos.nas.NasEntry
import eu.chauvire.nasphotos.nas.OtpRequiredException
import eu.chauvire.nasphotos.nas.SynologyClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import eu.chauvire.nasphotos.backup.VisionWorker
import eu.chauvire.nasphotos.data.VISION_DONE
import eu.chauvire.nasphotos.data.VisionIndex
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Filter(val label: String) {
    ALL("Tout"),
    ON_PHONE("Sur le téléphone"),
    NOT_BACKED_UP("Non sauvegardées"),
    NAS_ONLY("NAS uniquement");

    fun accepts(g: GalleryItem) = when (this) {
        ALL -> true
        ON_PHONE -> g.local != null
        NOT_BACKED_UP -> g.status == Status.NOT_BACKED_UP
        NAS_ONLY -> g.status == Status.NAS_ONLY
    }
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val repo = (app as App).repo
    val client: SynologyClient get() = repo.client

    /** Vue affichée : [BACKUP_COLLECTION] (téléphone + sauvegarde) ou id d'une collection du NAS. */
    private val _collection = MutableStateFlow(BACKUP_COLLECTION)
    val collection: StateFlow<Long> = _collection
    val collections: StateFlow<List<Collection>> =
        repo.collections.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    val items: StateFlow<List<GalleryItem>?> = _collection.flatMapLatest { repo.items(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val isBackupView get() = collection.value == BACKUP_COLLECTION

    // ------------------------------------------------------------ envoi vers le NAS

    val tasks: StateFlow<List<UploadTask>> = repo.tasks.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    var backup by mutableStateOf(repo.settings.loadBackup()); private set

    fun upload(list: List<GalleryItem>) = viewModelScope.launch {
        if (!client.config.uploads) { say("Compte en consultation seule : envoi désactivé dans les réglages"); return@launch }
        val n = repo.enqueue(list, auto = false)
        if (n == 0) { say("Sélectionner des photos non sauvegardées"); return@launch }
        clearSelection()
        BackupScheduler.runNow(getApplication())
        say("$n photo(s) en file d'envoi vers le NAS")
    }

    fun saveBackup(b: BackupSettings) {
        // activation (ou passage à « nouvelles photos seulement ») : la date de départ est maintenant
        val since = if ((b.enabled && !backup.enabled) || (!b.includeExisting && backup.includeExisting) || b.since == 0L)
            System.currentTimeMillis() else b.since
        val nb = b.copy(since = since)
        repo.settings.saveBackup(nb)
        repo.journal.log("backup_settings", "enabled" to nb.enabled, "folders" to nb.folders.size, "videos" to nb.videos,
            "include_existing" to nb.includeExisting, "wifi_only" to nb.wifiOnly, "charging_only" to nb.chargingOnly)
        backup = nb
        BackupScheduler.apply(getApplication(), nb)
    }

    // ------------------------------------------------------------ journal (webhook) et analyse IA : réglages

    var journalConfig by mutableStateOf(repo.settings.loadJournal()); private set

    fun saveJournal(c: JournalConfig) {
        val was = journalConfig.active
        repo.settings.saveJournal(c)
        journalConfig = repo.settings.loadJournal()
        if (journalConfig.active) {
            repo.journal.log("journal_on", "include_names" to c.includeNames, "resumed" to was, *repo.journal.deviceState())
            viewModelScope.launch { runCatching { repo.journal.flush() } }
        } else {
            repo.journal.clear()
        }
    }

    suspend fun testJournal(c: JournalConfig) = repo.journal.test(c)

    var aiConfig by mutableStateOf(repo.settings.loadAi()); private set

    fun saveAi(c: AiConfig) {
        val old = aiConfig
        repo.settings.saveAi(c)
        aiConfig = repo.settings.loadAi()
        if (old.provider != c.provider || old.model != c.model) {
            repo.journal.log("ai_config", "provider" to c.provider.name, "model" to c.model.ifBlank { null },
                "previous" to old.provider.name, "enabled" to aiConfig.enabled)
        }
        // file en attente d'un réglage valide : on la relance
        if (aiConfig.enabled) viewModelScope.launch { if (repo.vision.pendingCount() > 0) VisionWorker.schedule(getApplication()) }
    }

    suspend fun testAi(c: AiConfig) = repo.vision.test(c)

    /** Écran affiché (métrique d'usage). */
    fun logScreen(name: String) = repo.journal.log("screen", "screen" to name)

    init {
        // rattrapage de ce qui n'est pas parti (téléphone hors ligne au dernier passage)
        viewModelScope.launch { runCatching { repo.journal.flush() } }
        syncVision()
    }

    fun backupNow() = BackupScheduler.runNow(getApplication())
    fun retryFailed() = viewModelScope.launch { repo.retryFailedTasks(); backupNow() }
    fun clearFailed() = viewModelScope.launch { repo.clearFailedTasks() }
    /** Vide la file et coupe l'envoi en cours ; [pauseAuto] : suspend aussi la sauvegarde automatique. */
    fun cancelAll(pauseAuto: Boolean) = viewModelScope.launch {
        if (pauseAuto) saveBackup(backup.copy(enabled = false))
        repo.cancelAll()
        say(if (pauseAuto) "File vidée, sauvegarde automatique suspendue" else "File d'envoi vidée")
    }
    /** Retire une photo de la file (la sauvegarde automatique pourra la reprendre à son prochain passage). */
    fun removeTask(t: UploadTask) = viewModelScope.launch { repo.removeTask(t.localId) }

    fun openCollection(id: Long) {
        if (id == _collection.value) return
        _collection.value = id
        clearSelection()
        query = GalleryQuery()
        scanMessage = null
        refresh()
    }

    fun addCollection(name: String, path: String) = viewModelScope.launch {
        val id = repo.addCollection(name, path)
        say("Collection « $name » ajoutée")
        openCollection(id)
    }

    fun removeCollection(c: Collection) = viewModelScope.launch {
        if (_collection.value == c.id) openCollection(BACKUP_COLLECTION)
        repo.removeCollection(c)
    }

    /** Filtres en cours (état, type, dossier, période, recherche). */
    var query by mutableStateOf(GalleryQuery())
    /** Tri et affichage, mémorisés. */
    var display by mutableStateOf(loadDisplay()); private set

    private fun loadDisplay(): DisplayPrefs {
        val v = repo.settings.loadView()
        val d = DisplayPrefs()
        return DisplayPrefs(
            sort = Sort.entries.firstOrNull { it.name == v["view_sort"] } ?: d.sort,
            grouping = Grouping.entries.firstOrNull { it.name == v["view_group"] } ?: d.grouping,
            mode = ViewMode.entries.firstOrNull { it.name == v["view_mode"] } ?: d.mode,
            columns = v["view_cols"]?.toIntOrNull()?.coerceIn(2, 8) ?: d.columns,
        )
    }

    fun updateDisplay(d: DisplayPrefs) {
        display = d
        repo.settings.saveView(d.sort.name, d.grouping.name, d.mode.name, d.columns)
    }

    /** Liste affichée : partagée par la grille et la visionneuse pour garder les mêmes positions. */
    fun visible(all: List<GalleryItem>?, vision: VisionIndex = this.vision.value): List<GalleryItem> =
        applyQuery(all.orEmpty(), query, display.sort, System.currentTimeMillis(), vision)

    // ------------------------------------------------------------ description par l'IA

    /** Descriptions connues (recherche, filtre par catégorie, visionneuse). */
    val vision: StateFlow<VisionIndex> = repo.vision.rows.map { VisionIndex(it) }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, VisionIndex.EMPTY)
    val visionAvailable get() = repo.vision.available

    /** Envoie la sélection à l'analyse (photos réduites, au fournisseur choisi dans les réglages). */
    fun describe(list: List<GalleryItem>) = viewModelScope.launch {
        val (n, skipped, force) = repo.vision.enqueue(list)
        if (n == 0) { say(if (list.all { it.isVideo }) "Les vidéos ne sont pas analysées" else "Déjà en cours d'analyse"); return@launch }
        clearSelection()
        VisionWorker.schedule(getApplication())
        say(when {
            force -> "$n photo(s) renvoyée(s) pour une nouvelle description"
            skipped > 0 -> "$n photo(s) envoyée(s) à l'analyse ($skipped déjà décrite(s), en cours ou vidéo)"
            else -> "$n photo(s) envoyée(s) à l'analyse"
        })
    }

    /** Récupère les descriptions arrivées (au lancement, à l'actualisation, à l'ouverture de la recherche). */
    fun syncVision(manual: Boolean = false) = viewModelScope.launch {
        if (!repo.vision.available) return@launch
        // fournisseur direct : rien à récupérer, on relance le traitement de la file
        if (!repo.vision.config.queued) {
            if (manual) { VisionWorker.schedule(getApplication()); say("Analyse relancée") }
            return@launch
        }
        runCatching { repo.vision.sync() }
            .onSuccess { n -> if (manual) say(if (n > 0) "$n nouvelle(s) description(s)" else "Pas de nouvelle description pour l'instant") }
            .onFailure { if (manual) say("Analyse IA : ${it.message}") }
    }

    private var searchLog: Job? = null

    /** Recherche tapée : journalisée une fois la saisie posée (2 s), avec le nombre de résultats. */
    fun onSearch(text: String, results: () -> Int) {
        searchLog?.cancel()
        if (text.isBlank()) return
        searchLog = viewModelScope.launch {
            delay(2000)
            repo.journal.log("search", "query" to text.trim().take(100), "terms" to text.trim().split(Regex("\\s+")).size,
                "results" to results(), "described" to vision.value.byKey.values.count { it.state == VISION_DONE })
        }
    }
    var selection by mutableStateOf<Set<String>>(emptySet())
    var scanning by mutableStateOf(false); private set
    var scanMessage by mutableStateOf<String?>(null); private set
    var otpNeeded by mutableStateOf(false)
    /** Demande système de suppression à lancer par l'activité. */
    var pendingDelete by mutableStateOf<IntentSender?>(null)
    private var pendingDeleteCount = 0
    /** Restaurations en cours : clé → avancement 0..1 */
    val restoring = mutableStateMapOf<String, Float>()

    private val messages = Channel<String>(Channel.BUFFERED)
    val messageFlow = messages.receiveAsFlow()

    private var reloadJob: Job? = null
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            // regroupe les rafales de notifications (appareil photo, Synology Drive…)
            reloadJob?.cancel()
            reloadJob = viewModelScope.launch { delay(800); repo.reloadLocal() }
        }
    }

    init {
        app.contentResolver.registerContentObserver(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), true, observer)
    }

    override fun onCleared() {
        getApplication<Application>().contentResolver.unregisterContentObserver(observer)
    }

    val isConfigured get() = client.config.isComplete

    fun say(msg: String) { messages.trySend(msg) }

    fun reloadLocal() = viewModelScope.launch { runCatching { repo.reloadLocal() }.onFailure { say("Lecture des photos : ${it.message}") } }

    private var rerun = false

    fun refresh(full: Boolean = false) {
        // vue changée pendant une indexation : on relance pour la nouvelle vue à la fin
        if (scanning) { rerun = true; return }
        viewModelScope.launch {
            scanning = true
            try {
                syncVision()
                repo.reloadLocal()
                val c = _collection.value
                if (client.config.isComplete) repo.scanNas(c, full) { if (_collection.value == c) scanMessage = it }
                else scanMessage = "NAS non configuré : ouvrir les réglages"
                // état de la galerie : volumes par statut (métriques)
                repo.items(c).first()?.let { all ->
                    val by = all.groupingBy { it.status }.eachCount()
                    repo.journal.log("gallery_stats", "collection" to if (c == BACKUP_COLLECTION) "sauvegarde" else "collection",
                        "items" to all.size, "videos" to all.count { it.isVideo },
                        "not_backed_up" to by[Status.NOT_BACKED_UP], "backed_up" to by[Status.BACKED_UP],
                        "nas_only" to by[Status.NAS_ONLY], "described" to vision.value.byKey.values.count { it.state == VISION_DONE })
                }
            } catch (e: OtpRequiredException) {
                otpNeeded = true
                scanMessage = e.message
            } catch (e: Exception) {
                scanMessage = "NAS : ${e.message}"
            } finally {
                scanning = false
                if (rerun) { rerun = false; refresh() }
            }
        }
    }

    fun submitOtp(code: String) = viewModelScope.launch {
        try {
            withContext(Dispatchers.IO) { client.ensureSession(code) }
            otpNeeded = false
            refresh()
        } catch (e: Exception) {
            say(e.message ?: "Code refusé")
        }
    }

    // ------------------------------------------------------------ sélection

    fun toggle(g: GalleryItem) {
        selection = if (g.key in selection) selection - g.key else selection + g.key
    }

    fun selectAll(list: List<GalleryItem>) { selection = list.map { it.key }.toSet() }
    fun clearSelection() { selection = emptySet() }
    fun selectedItems(): List<GalleryItem> = items.value.orEmpty().filter { it.key in selection }

    // ------------------------------------------------------------ suppression / restauration

    /** Dossiers cochés à l'ouverture de « Libérer de l'espace ». */
    fun freeSpaceInitial(folders: List<String>) =
        FreeSpace.initial(folders, repo.settings.freeChosen, repo.settings.freeSeen)

    /** Option « conserver les photos et vidéos récentes » : (cochée, nombre de jours). */
    fun freeSpaceKeep() = repo.settings.freeKeepRecent to repo.settings.freeKeepDays

    /** Supprime [toDelete] (déjà filtré : dossiers cochés, récentes exclues) et mémorise les choix. */
    fun freeSpace(toDelete: List<GalleryItem>, shown: List<String>, selected: Set<String>, keepRecent: Boolean, keepDays: Int) {
        val s = repo.settings
        val (chosen, seen) = FreeSpace.remember(shown, selected, s.freeChosen, s.freeSeen)
        s.freeChosen = chosen
        s.freeSeen = seen
        s.freeKeepRecent = keepRecent
        s.freeKeepDays = keepDays
        repo.journal.log("free_space", "photos" to toDelete.size, "bytes" to toDelete.sumOf { it.local?.size ?: 0L },
            "folders" to selected.size, "keep_recent" to keepRecent, "keep_days" to keepDays)
        deleteLocal(toDelete)
    }

    fun deleteLocal(list: List<GalleryItem>) = viewModelScope.launch {
        val wanted = list.filter { it.status == Status.BACKED_UP }
        val skipped = list.size - wanted.size
        if (wanted.isEmpty()) {
            say("Rien à supprimer : seules les photos déjà sauvegardées sur le NAS peuvent l'être"); return@launch
        }
        try {
            val ok = repo.verifyOnNas(wanted)
            val missing = wanted.size - ok.size
            if (ok.isEmpty()) { say("Aucune photo confirmée sur le NAS : rien supprimé"); return@launch }
            if (missing > 0 || skipped > 0) {
                say("${ok.size} confirmées sur le NAS" +
                    (if (missing > 0) ", $missing absentes ou différentes (gardées)" else "") +
                    (if (skipped > 0) ", $skipped non sauvegardées ignorées" else ""))
            }
            pendingDeleteCount = ok.size
            pendingDelete = repo.deleteRequest(ok)
        } catch (e: OtpRequiredException) {
            otpNeeded = true
        } catch (e: Exception) {
            say("Vérification sur le NAS impossible, rien supprimé : ${e.message}")
        }
    }

    fun onDeleteResult(done: Boolean) {
        repo.journal.log("delete_local", "count" to pendingDeleteCount, "confirmed" to done)
        if (done) {
            say("$pendingDeleteCount copies locales supprimées (toujours visibles depuis le NAS)")
            clearSelection()
        }
        reloadLocal()
    }

    fun restore(list: List<GalleryItem>) = viewModelScope.launch {
        val todo = list.filter { it.status == Status.NAS_ONLY && it.key !in restoring }
        if (todo.isEmpty()) { say("Sélectionner des photos présentes uniquement sur le NAS"); return@launch }
        clearSelection()
        var ok = 0
        for (g in todo) {
            restoring[g.key] = 0f
            val t0 = System.currentTimeMillis()
            try {
                repo.restore(g) { p -> restoring[g.key] = p }
                ok++
                repo.journal.log("restore_ok", "name" to g.name, "size" to g.nas?.size, "video" to g.isVideo,
                    "duration_ms" to System.currentTimeMillis() - t0)
            } catch (e: Exception) {
                repo.journal.log("restore_error", "name" to g.name, "exception" to e.javaClass.simpleName,
                    "error" to e.message, "duration_ms" to System.currentTimeMillis() - t0)
                say("${g.name} : ${e.message}")
            } finally {
                restoring.remove(g.key)
            }
        }
        if (ok > 0) say("$ok fichier(s) remis sur le téléphone")
    }

    // ------------------------------------------------------------ partage vers les autres applis

    /** Préparation d'un partage (téléchargement depuis le NAS) : avancement 0..1, null si aucun. */
    var sharing by mutableStateOf<Float?>(null); private set

    /**
     * Ouvre le menu de partage d'Android. Une photo du téléphone part telle quelle ; une photo du NAS seulement
     * est d'abord téléchargée en cache, puis partagée par le fournisseur de documents de l'appli.
     */
    fun share(list: List<GalleryItem>) = viewModelScope.launch {
        if (sharing != null || list.isEmpty()) return@launch
        if (list.size > MAX_SHARE) { say("Partage limité à $MAX_SHARE photos à la fois"); return@launch }
        sharing = 0f
        try {
            val remote = list.filter { it.local == null && it.nas != null }
            val total = remote.sumOf { it.nas!!.size }.coerceAtLeast(1)
            var done = 0L
            val uris = withContext(Dispatchers.IO) {
                list.mapNotNull { g ->
                    val l = g.local
                    val n = g.nas
                    when {
                        l != null -> Uri.parse(l.uri)
                        n != null -> {
                            repo.cache.fetch(n, onProgress = { w -> sharing = (done + w).toFloat() / total })
                            done += n.size
                            NasDocs.fileUri(n.collection, n.path)
                        }
                        else -> null
                    }
                }
            }
            if (uris.isEmpty()) return@launch
            repo.journal.log("share", "count" to uris.size, "from_nas" to remote.size, "bytes_downloaded" to done)
            val type = when {
                list.all { !it.isVideo } -> if (list.size == 1) list[0].mime else "image/*"
                list.all { it.isVideo } -> if (list.size == 1) list[0].mime else "video/*"
                else -> "*/*"
            }
            val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            send.type = type
            // ClipData : le droit de lecture suit l'intention jusqu'à l'appli choisie
            send.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            getApplication<Application>().startActivity(
                Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (e: OtpRequiredException) {
            otpNeeded = true
        } catch (e: Exception) {
            say("Partage impossible : ${e.message}")
        } finally {
            sharing = null
        }
    }

    // ------------------------------------------------------------ réglages

    /** Comptes enregistrés (le compte actif compris). */
    var profiles by mutableStateOf(repo.settings.profiles()); private set
    /** Change à chaque changement de compte : l'écran des réglages relit alors ses champs. */
    var profileVersion by mutableStateOf(0); private set

    /** Bascule sur un compte enregistré, avec tous ses réglages, puis teste la connexion. */
    suspend fun switchProfile(account: String): Result<String> {
        runCatching { repo.switchProfile(account) }.onFailure { return Result.failure(it) }
        reloadBackup()
        display = loadDisplay()
        profiles = repo.settings.profiles()
        profileVersion++
        if (_collection.value != BACKUP_COLLECTION) openCollection(BACKUP_COLLECTION)
        return saveAndTest(client.config, null).map { "Compte $account : $it" }
    }

    /** Prépare l'ajout d'un compte : l'actuel est gardé dans son profil, le formulaire repart des mêmes URL. */
    suspend fun keepCurrentProfile() {
        repo.snapshotProfile()
        profiles = repo.settings.profiles()
    }

    fun deleteProfile(account: String) {
        repo.settings.deleteProfile(account)
        profiles = repo.settings.profiles()
    }

    /** Réglages de sauvegarde du compte actif (coupée en consultation seule) appliqués à la planification. */
    private fun reloadBackup() {
        val b = repo.settings.loadBackup()
        backup = b
        BackupScheduler.apply(getApplication(), b)
    }

    /**
     * Enregistre les réglages saisis. Nouveau compte tapé à la main : l'ancien est gardé dans son profil, et le
     * nouveau part d'un index et de collections vides (les chemins comme /home ne désignent plus le même dossier).
     */
    private suspend fun applyConfig(c: NasConfig) {
        val old = client.config.account
        if (old.isNotBlank() && !old.equals(c.account.trim(), ignoreCase = true)) {
            if (repo.dao.pendingCount() > 0)
                throw eu.chauvire.nasphotos.nas.NasException("Envois en attente : les terminer ou vider la file avant de changer de compte")
            repo.snapshotProfile()
            repo.forgetNasIndex()
            repo.dao.collectionList().forEach { repo.removeCollection(it) }
            if (_collection.value != BACKUP_COLLECTION) withContext(Dispatchers.Main) { openCollection(BACKUP_COLLECTION) }
        }
        client.updateConfig(c)
        profiles = repo.settings.profiles()
        reloadBackup()
    }

    suspend fun saveAndTest(c: NasConfig, otp: String?): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            applyConfig(c)
            getApplication<Application>().contentResolver
                .notifyChange(DocumentsContract.buildRootsUri(NasDocs.AUTHORITY), null)
            client.ensureSession(otp?.ifBlank { null })
            otpNeeded = false
            if (c.backupFolder.isBlank()) return@runCatching "Connecté via ${client.activeBaseUrl}" +
                if (c.uploads) " : choisir le dossier de sauvegarde" else " (consultation seule)"
            val info = client.getInfo(listOf(c.backupFolder.trimEnd('/')))
            if (info.isEmpty()) "Connecté (${client.activeBaseUrl}), mais dossier introuvable : ${c.backupFolder}"
            else "Connecté via ${client.activeBaseUrl}, dossier trouvé"
        }
    }

    suspend fun browse(c: NasConfig, path: String?): List<NasEntry> = withContext(Dispatchers.IO) {
        if (path == null) applyConfig(c) // le sélecteur utilise les identifiants en cours de saisie
        if (path == null) client.listShares()
        else client.list(path).filter { it.isDir && !eu.chauvire.nasphotos.nas.isSystemFolder(it.name) }
    }

    /** Le dossier de sauvegarde a pu changer : retour à la vue principale (l'indexation repart de zéro si besoin). */
    fun onSettingsSaved() {
        if (_collection.value != BACKUP_COLLECTION) openCollection(BACKUP_COLLECTION) else refresh()
    }
}

/** Photos partagées en une fois (celles du NAS sont téléchargées d'abord). */
private const val MAX_SHARE = 100
