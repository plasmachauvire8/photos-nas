package eu.chauvire.nasphotos.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import eu.chauvire.nasphotos.nas.SynologyClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.Normalizer
import java.util.concurrent.TimeUnit

/**
 * Description d'une photo par l'IA (fournisseur choisi dans les réglages : Gemini, Claude, OpenAI, API compatible,
 * ou file sur un serveur auto-hébergé).
 * [key] = [Matcher.key] (nom en minuscules | taille) : la même photo garde sa description qu'elle soit sur le
 * téléphone, sur le NAS ou les deux.
 */
@Entity(tableName = "vision")
data class VisionRow(
    @PrimaryKey val key: String,
    val state: Int,
    val description: String = "",
    val categorie: String = "",
    val tags: String = "",          // mots-clés séparés par des virgules
    val texte: String = "",         // texte lu dans l'image
    val error: String? = null,
    // source de l'image, tant qu'elle reste à envoyer
    val name: String = "",
    val localUri: String? = null,
    val nasPath: String? = null,
    val force: Boolean = false,     // nouvelle analyse demandée alors qu'elle était déjà faite
    val updatedAt: Long = 0,
) {
    val tagList get() = tags.split(',').map { it.trim() }.filter { it.isNotEmpty() }
}

const val VISION_TO_SEND = 0   // en file sur le téléphone
const val VISION_SENT = 1      // sur le serveur auto-hébergé, en attente du worker
const val VISION_DONE = 2
const val VISION_ERROR = 3

/** Catégories proposées au modèle (même liste que l'API auto-hébergée et son worker). */
val VISION_CATEGORIES = listOf(
    "personnes", "animaux", "paysage", "ville", "nourriture", "intérieur", "événement",
    "véhicule", "document", "capture d'écran", "objet", "autre",
)

@Dao
interface VisionDao {
    @Query("SELECT * FROM vision")
    fun observeAll(): Flow<List<VisionRow>>

    @Query("SELECT * FROM vision WHERE state = 0 ORDER BY updatedAt LIMIT :limit")
    suspend fun toSend(limit: Int): List<VisionRow>

    @Query("SELECT * FROM vision WHERE `key` IN (:keys)")
    suspend fun byKeys(keys: List<String>): List<VisionRow>

    @Query("SELECT COUNT(*) FROM vision WHERE state = 0")
    suspend fun toSendCount(): Int

    @Query("SELECT * FROM vision WHERE state = :state")
    suspend fun inState(state: Int): List<VisionRow>

    @Query("SELECT COUNT(*) FROM vision WHERE state IN (0, 1)")
    suspend fun pendingCount(): Int

    @Upsert
    suspend fun upsert(rows: List<VisionRow>)
}

/** Texte de recherche d'une photo : minuscules, sans accents. */
fun normalizeSearch(s: String): String =
    Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

/** Descriptions indexées pour la galerie : clé → (ligne, texte de recherche). */
class VisionIndex(rows: List<VisionRow>) {
    val byKey: Map<String, VisionRow> = rows.associateBy { it.key }
    private val haystack: Map<String, String> = rows.filter { it.state == VISION_DONE }.associate {
        it.key to normalizeSearch("${it.description} ${it.tags} ${it.texte} ${it.categorie}")
    }

    operator fun get(key: String) = byKey[key]
    fun text(key: String) = haystack[key]
    val pending get() = byKey.values.count { it.state == VISION_TO_SEND || it.state == VISION_SENT }
    val categories get() = byKey.values.filter { it.state == VISION_DONE }.groupingBy { it.categorie }.eachCount()

    companion object { val EMPTY = VisionIndex(emptyList()) }
}

/**
 * Envoi des photos à analyser et récupération des résultats. Chaque photo part réduite (≤ 1024 px, JPEG) : l'original
 * ne quitte ni le téléphone ni le NAS.
 * - Fournisseur direct (Gemini, Claude, OpenAI, compatible) : description immédiate, photo par photo.
 * - Serveur auto-hébergé : la photo attend dans la file du serveur, les résultats sont récupérés plus tard ([sync]).
 */
class Vision(
    private val context: Context,
    private val dao: VisionDao,
    private val settings: Settings,
    private val journal: Journal,
    private val client: () -> SynologyClient,
) {
    val rows: Flow<List<VisionRow>> = dao.observeAll()

    /** Fournisseur configuré (désactivée par défaut). */
    val config get() = settings.loadAi()
    val available get() = config.enabled

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()
    }
    private val ai by lazy { AiClient(http) }
    private val json = Json { ignoreUnknownKeys = true }
    private fun base(cfg: AiConfig) = cfg.baseUrl.trimEnd('/') + "/api/vision"

    /**
     * Met en file les photos de la sélection (vidéos exclues). Déjà analysées ou en cours : ignorées, sauf si toute
     * la sélection l'est déjà (nouvelle analyse demandée). Renvoie (mises en file, ignorées, nouvelle analyse).
     */
    suspend fun enqueue(items: List<GalleryItem>): Triple<Int, Int, Boolean> {
        val photos = items.filter { !it.isVideo }.distinctBy { Matcher.key(it.name, it.size) }
        val known = dao.byKeys(photos.map { Matcher.key(it.name, it.size) }).associateBy { it.key }
        val fresh = photos.filter { known[Matcher.key(it.name, it.size)]?.state.let { s -> s == null || s == VISION_ERROR } }
        val force = fresh.isEmpty() && photos.isNotEmpty() && photos.all { known[Matcher.key(it.name, it.size)]?.state == VISION_DONE }
        val todo = if (force) photos else fresh
        val now = System.currentTimeMillis()
        dao.upsert(todo.mapIndexed { i, g ->
            val k = Matcher.key(g.name, g.size)
            (known[k] ?: VisionRow(k, VISION_TO_SEND)).copy(
                state = VISION_TO_SEND, error = null, name = g.name, localUri = g.local?.uri, nasPath = g.nas?.path,
                force = force, updatedAt = now + i, // ordre de la sélection gardé
            )
        })
        journal.log("vision_enqueue", "count" to todo.size, "skipped" to (items.size - todo.size),
            "videos" to items.count { it.isVideo }, "force" to force)
        return Triple(todo.size, items.size - todo.size, force)
    }

    /** Photos à décrire ou en attente du serveur. */
    suspend fun pendingCount() = dao.pendingCount()

    data class SendStats(
        var sent: Int = 0, var failed: Int = 0, var bytes: Long = 0, var inputTokens: Long = 0, var outputTokens: Long = 0,
    )

    /**
     * Traite la file. Réseau absent, quota (429) ou serveur en panne : IOException, la file reste pour le prochain
     * passage. Photo refusée (illisible, rejetée par le modèle) : marquée en erreur, on passe à la suivante.
     * Réglage à corriger (clé refusée, modèle introuvable) : [AiConfigException], la file reste.
     */
    suspend fun sendPending(onProgress: (name: String, remaining: Int) -> Unit = { _, _ -> }): SendStats =
        withContext(Dispatchers.IO) {
            val cfg = config
            if (!cfg.enabled) return@withContext SendStats()
            val stats = SendStats()
            val started = System.currentTimeMillis()
            var outcome = "ok"
            try {
                if (!cfg.queued) orphanQueued()
                while (true) {
                    val batch = dao.toSend(20)
                    if (batch.isEmpty()) break
                    for (r in batch) {
                        onProgress(r.name, dao.toSendCount())
                        val t0 = System.currentTimeMillis()
                        val jpeg = try {
                            prepare(r)
                        } catch (e: IOException) {
                            throw e
                        } catch (e: Exception) {
                            fail(r, "Image illisible : ${e.message}", stats); continue
                        }
                        if (cfg.queued) sendToServer(cfg, r, jpeg, stats, t0) else describeNow(cfg, r, jpeg, stats, t0)
                    }
                }
            } catch (e: Exception) {
                outcome = e.javaClass.simpleName
                throw e
            } finally {
                journal.log("vision_send_end", "provider" to cfg.provider.name, "model" to cfg.model.ifBlank { null },
                    "result" to outcome, "sent" to stats.sent, "failed" to stats.failed, "bytes" to stats.bytes,
                    "input_tokens" to stats.inputTokens, "output_tokens" to stats.outputTokens,
                    "remaining" to dao.toSendCount(), "duration_ms" to System.currentTimeMillis() - started)
            }
            stats
        }

    /** Fournisseur direct : la description arrive dans la réponse. */
    private suspend fun describeNow(cfg: AiConfig, r: VisionRow, jpeg: ByteArray, stats: SendStats, t0: Long) {
        val res = try {
            ai.describe(cfg, jpeg)
        } catch (e: AiPhotoException) {
            fail(r, e.message ?: "Refusée par le modèle", stats); return
        } catch (e: Exception) {
            journal.log("vision_describe_error", "name" to r.name, "provider" to cfg.provider.name, "model" to cfg.model,
                "exception" to e.javaClass.simpleName, "error" to e.message?.take(300),
                "duration_ms" to System.currentTimeMillis() - t0)
            throw e
        }
        dao.upsert(listOf(r.copy(
            state = VISION_DONE, description = res.description, categorie = res.categorie,
            tags = res.tags.joinToString(", "), texte = res.texte, error = null,
            localUri = null, nasPath = null, force = false, updatedAt = System.currentTimeMillis(),
        )))
        stats.sent++; stats.bytes += jpeg.size
        res.inputTokens?.let { stats.inputTokens += it }; res.outputTokens?.let { stats.outputTokens += it }
        journal.log("vision_done", "name" to r.name, "provider" to cfg.provider.name, "model" to cfg.model,
            "bytes" to jpeg.size, "image_from" to if (r.localUri != null) "téléphone" else "NAS", "force" to r.force,
            "categorie" to res.categorie, "n_tags" to res.tags.size, "has_text" to res.texte.isNotEmpty(),
            "input_tokens" to res.inputTokens, "output_tokens" to res.outputTokens,
            "duration_ms" to System.currentTimeMillis() - t0)
    }

    /** Serveur auto-hébergé : la photo rejoint la file du serveur, décrite plus tard par son worker. */
    private suspend fun sendToServer(cfg: AiConfig, r: VisionRow, jpeg: ByteArray, stats: SendStats, t0: Long) {
        val url = "${base(cfg)}/photos".toHttpUrl().newBuilder()
            .addQueryParameter("key", r.key).addQueryParameter("name", r.name)
            .apply { if (r.force) addQueryParameter("force", "true") }.build()
        val req = Request.Builder().url(url)
            .header("Authorization", "Bearer ${cfg.apiKey.trim()}")
            .post(jpeg.toRequestBody("image/jpeg".toMediaType())).build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            when {
                resp.isSuccessful -> {
                    apply(json.decodeFromString<ApiItem>(body), keepToSend = false)
                    stats.sent++; stats.bytes += jpeg.size
                    journal.log("vision_send_ok", "name" to r.name, "bytes" to jpeg.size,
                        "image_from" to if (r.localUri != null) "téléphone" else "NAS", "force" to r.force,
                        "duration_ms" to System.currentTimeMillis() - t0)
                }
                resp.code == 401 || resp.code == 403 -> throw AiConfigException("Serveur d'analyse : clé refusée (HTTP ${resp.code})")
                resp.code in listOf(400, 413, 415, 422) -> fail(r, "Refusée par le serveur (${resp.code})", stats, resp.code)
                else -> {
                    journal.log("vision_send_error", "name" to r.name, "code" to resp.code, "error" to body.take(300))
                    throw IOException("Serveur d'analyse : HTTP ${resp.code}")
                }
            }
        }
    }

    /**
     * Passage d'un serveur auto-hébergé à un fournisseur direct : les photos encore en attente sur l'ancien serveur
     * n'en reviendront pas ; marquées en échec, « Réessayer les échecs » les renvoie au nouveau fournisseur.
     */
    private suspend fun orphanQueued() {
        val sent = dao.inState(VISION_SENT)
        if (sent.isEmpty()) return
        dao.upsert(sent.map { it.copy(state = VISION_ERROR, error = "En attente sur un autre serveur : à relancer",
            updatedAt = System.currentTimeMillis()) })
        journal.log("vision_orphaned", "count" to sent.size)
    }

    /** Test des réglages sur une petite image générée ; renvoie le résultat lisible. */
    suspend fun test(cfg: AiConfig): String = withContext(Dispatchers.IO) {
        if (!cfg.enabled) return@withContext "Réglages incomplets"
        val t0 = System.currentTimeMillis()
        runCatching {
            if (cfg.queued) {
                val req = Request.Builder().url("${base(cfg)}/status").header("Authorization", "Bearer ${cfg.apiKey.trim()}").build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    "Serveur joignable : ${resp.body?.string()?.take(200)}"
                }
            } else {
                val res = ai.describe(cfg, testImage())
                "OK en ${System.currentTimeMillis() - t0} ms : ${res.categorie} · ${res.description.take(120)}"
            }
        }.getOrElse { "Échec : ${it.message ?: it.javaClass.simpleName}" }.also {
            journal.log("vision_test", "provider" to cfg.provider.name, "model" to cfg.model.ifBlank { null },
                "ok" to !it.startsWith("Échec"), "duration_ms" to System.currentTimeMillis() - t0)
        }
    }

    /** Image de test : un ciel bleu au-dessus d'une pelouse, avec un soleil. */
    private fun testImage(): ByteArray {
        val bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(bmp)
        val p = android.graphics.Paint()
        p.color = 0xFF6EC6FF.toInt(); c.drawRect(0f, 0f, 256f, 170f, p)
        p.color = 0xFF4CAF50.toInt(); c.drawRect(0f, 170f, 256f, 256f, p)
        p.color = 0xFFFFEB3B.toInt(); c.drawCircle(200f, 50f, 28f, p)
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }

    private suspend fun fail(r: VisionRow, msg: String, stats: SendStats, code: Int? = null) {
        stats.failed++
        dao.upsert(listOf(r.copy(state = VISION_ERROR, error = msg, updatedAt = System.currentTimeMillis())))
        journal.log("vision_failed", "name" to r.name, "code" to code, "error" to msg.take(300), "permanent" to true)
    }

    /** JPEG ≤ 1024 px : copie du téléphone, sinon miniature « xl » du NAS (repli sur l'original, ex. HEIC). */
    private suspend fun prepare(r: VisionRow): ByteArray {
        val sources = buildList<Any> {
            r.localUri?.let { add(Uri.parse(it)) }
            r.nasPath?.let { add(client().thumbUrl(it, "xl")); add(client().downloadUrl(it)) }
        }
        var last: Throwable? = null
        for (src in sources) {
            val req = ImageRequest.Builder(context).data(src).size(MAX_SIDE).allowHardware(false)
                .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED).build()
            when (val res = SingletonImageLoader.get(context).execute(req)) {
                is SuccessResult -> {
                    val out = ByteArrayOutputStream()
                    res.image.toBitmap().compress(Bitmap.CompressFormat.JPEG, 85, out)
                    return out.toByteArray()
                }
                is ErrorResult -> last = res.throwable
            }
        }
        if (last is IOException) throw last
        throw IllegalStateException(last?.message ?: "aucune source (ni téléphone ni NAS)")
    }

    /**
     * Récupère les résultats arrivés depuis la dernière fois (y compris ceux d'autres téléphones).
     * Renvoie le nombre de photos nouvellement décrites.
     */
    suspend fun sync(): Int = withContext(Dispatchers.IO) {
        val cfg = config
        if (!cfg.enabled || !cfg.queued) return@withContext 0
        val started = System.currentTimeMillis()
        var received = 0; var done = 0; var errors = 0
        while (true) {
            val url = "${base(cfg)}/results".toHttpUrl().newBuilder()
                .addQueryParameter("since", settings.visionSeq.toString()).addQueryParameter("limit", "1000").build()
            val req = Request.Builder().url(url).header("Authorization", "Bearer ${cfg.apiKey.trim()}").build()
            val page = http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("API d'analyse : HTTP ${resp.code}")
                json.decodeFromString<ApiPage>(resp.body!!.string())
            }
            for (it in page.items) {
                when (apply(it, keepToSend = true)) { VISION_DONE -> done++; VISION_ERROR -> errors++ }
            }
            received += page.items.size
            page.items.maxOfOrNull { it.seq }?.let { settings.visionSeq = it }
            if (!page.more) break
        }
        if (received > 0) journal.log("vision_sync", "received" to received, "done" to done, "errors" to errors,
            "duration_ms" to System.currentTimeMillis() - started)
        done
    }

    /** Enregistre un état renvoyé par l'API. [keepToSend] : une photo remise en file ici n'est pas écrasée. */
    private suspend fun apply(it: ApiItem, keepToSend: Boolean): Int {
        val old = dao.byKeys(listOf(it.key)).firstOrNull()
        if (keepToSend && old?.state == VISION_TO_SEND) return VISION_TO_SEND
        val state = when (it.state) { "done" -> VISION_DONE; "error" -> VISION_ERROR; else -> VISION_SENT }
        val base = old ?: VisionRow(it.key, state, name = it.key.substringBeforeLast('|'))
        dao.upsert(listOf(base.copy(
            state = state,
            description = it.description ?: base.description,
            categorie = it.categorie ?: base.categorie,
            tags = if (state == VISION_DONE) it.tags.joinToString(", ") else base.tags,
            texte = it.texte ?: base.texte,
            error = it.error,
            // source inutile une fois sur le serveur
            localUri = null, nasPath = null, force = false,
            updatedAt = System.currentTimeMillis(),
        )))
        return state
    }

    @Serializable
    private data class ApiItem(
        val key: String,
        val state: String,
        val seq: Long = 0,
        val description: String? = null,
        val categorie: String? = null,
        val tags: List<String> = emptyList(),
        val texte: String? = null,
        val error: String? = null,
    )

    @Serializable
    private data class ApiPage(val items: List<ApiItem>, val more: Boolean = false)

    private companion object {
        const val MAX_SIDE = 1024
    }
}
