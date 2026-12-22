package eu.chauvire.nasphotos.data

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import eu.chauvire.nasphotos.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Journal d'événements et de métriques, envoyé seulement si l'utilisateur a configuré un webhook (désactivé par défaut).
 *
 * Envoi : POST JSON par lots vers l'URL choisie, avec un en-tête d'authentification facultatif :
 *
 *     {"install_id": "...", "app_version": "...", "build": "...", "android": "...", "model": "...",
 *      "events": [{"time": "2026-01-01T12:00:00Z", "event": "upload_ok", ...}, ...]}
 *
 * Contenu : événements de la sauvegarde, de l'indexation, de l'analyse IA, de l'interface (écrans, durées, débits,
 * erreurs). Jamais les photos ni les identifiants. Noms de fichiers, dossiers et recherches remplacés par une empreinte
 * sauf si l'utilisateur choisit de les inclure. Les événements attendent dans un fichier local (borné) : un téléphone
 * hors ligne rattrape au passage suivant ; chaque événement garde son heure dans `time`.
 */
class Journal(private val context: Context, private val settings: Settings) {
    private val dir = File(context.filesDir, "journal").apply { mkdirs() }
    private val pending = File(dir, "pending.ndjson")
    private val lock = Any()
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    }

    private val active get() = settings.journalActive

    fun log(event: String, vararg fields: Pair<String, Any?>) {
        if (!active) return
        val names = settings.journalNames
        val obj = buildJsonObject {
            put("time", Instant.now().toString())
            put("event", event)
            for ((k, v) in fields) when {
                v == null -> {}
                !names && k in PRIVATE_KEYS -> put(k, fingerprint(v.toString()))
                v is Number -> put(k, JsonPrimitive(v))
                v is Boolean -> put(k, v)
                else -> put(k, v.toString())
            }
        }
        synchronized(lock) {
            runCatching {
                if (pending.length() > MAX_PENDING_BYTES) keepNewestHalf(pending)
                pending.appendText(obj.toString() + "\n")
            }
        }
    }

    /** Contexte d'un passage : réseau, charge, batterie. */
    fun deviceState(): Array<Pair<String, Any?>> {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val network = when {
            caps == null -> "aucun"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "autre"
        }
        val bm = context.getSystemService(BatteryManager::class.java)
        return arrayOf(
            "network" to network,
            "metered" to (cm?.isActiveNetworkMetered ?: false),
            "downlink_kbps" to caps?.linkDownstreamBandwidthKbps,
            "charging" to (bm?.isCharging ?: false),
            "battery" to bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
        )
    }

    /** Métriques de l'appareil au démarrage : stockage, mémoire. */
    fun deviceMetrics(): Array<Pair<String, Any?>> {
        val fs = runCatching { StatFs(context.filesDir.path) }.getOrNull()
        val am = context.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        return arrayOf(
            "storage_free_mb" to fs?.let { it.availableBytes / MB },
            "storage_total_mb" to fs?.let { it.totalBytes / MB },
            "ram_free_mb" to mem.availMem / MB,
            "ram_total_mb" to mem.totalMem / MB,
            "low_ram" to mem.lowMemory,
            "heap_max_mb" to Runtime.getRuntime().maxMemory() / MB,
        )
    }

    /**
     * Envoie ce qui attend. Sans réseau ou webhook en panne : on garde tout pour la prochaine fois.
     * Un lot refusé comme invalide (400, 413, 422) est jeté, sinon il bloquerait la file pour toujours.
     */
    suspend fun flush(): Boolean = withContext(Dispatchers.IO) {
        if (!active) return@withContext false
        val cfg = settings.loadJournal()
        synchronized(lock) {
            // le fichier en cours d'écriture est mis de côté : log() peut continuer pendant l'envoi
            if (pending.length() > 0) pending.renameTo(File(dir, "batch-${System.currentTimeMillis()}.ndjson"))
        }
        var batches = dir.listFiles { f -> f.name.startsWith("batch-") }.orEmpty().sortedBy { it.name }
        // longtemps hors ligne : on garde les plus récents
        while (batches.sumOf { it.length() } > 2 * MAX_PENDING_BYTES && batches.size > 1) {
            batches.first().delete(); batches = batches.drop(1)
        }
        for (file in batches) {
            // ligne coupée (appli tuée pendant l'écriture) : ignorée
            val events = file.readLines().filter { l -> runCatching { Json.parseToJsonElement(l) }.isSuccess }
            for (chunk in events.chunked(MAX_EVENTS_PER_POST)) {
                val code = runCatching { post(cfg, chunk) }.getOrElse { return@withContext false }
                if (code in 200..299 || code == 400 || code == 413 || code == 422) continue
                return@withContext false // 401/403 (clé), 429, 5xx : on réessaiera
            }
            file.delete()
        }
        true
    }

    /** Envoie un événement de test tout de suite (réglages) ; renvoie le résultat lisible. */
    suspend fun test(cfg: JournalConfig): String = withContext(Dispatchers.IO) {
        if (cfg.url.isBlank()) return@withContext "URL du webhook vide"
        val event = buildJsonObject {
            put("time", Instant.now().toString()); put("event", "webhook_test")
        }.toString()
        runCatching { post(cfg, listOf(event)) }.fold(
            { code -> if (code in 200..299) "OK (HTTP $code)" else "Refusé : HTTP $code" },
            { e -> "Échec : ${e.message ?: e.javaClass.simpleName}" },
        )
    }

    private fun post(cfg: JournalConfig, events: List<String>): Int {
        val body = buildJsonObject {
            put("install_id", settings.installId)
            put("app_version", BuildConfig.VERSION_NAME)
            put("build", BuildConfig.BUILD_TYPE)
            put("android", Build.VERSION.RELEASE)
            put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
        }.toString().dropLast(1) + ",\"events\":[" + events.joinToString(",") + "]}"
        val req = Request.Builder()
            .url(cfg.url.trim())
            .apply { if (cfg.headerName.isNotBlank() && cfg.headerValue.isNotBlank()) header(cfg.headerName.trim(), cfg.headerValue.trim()) }
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        return http.newCall(req).execute().use { it.code }
    }

    /** Journal désactivé : ce qui n'est pas parti est effacé. */
    fun clear() = synchronized(lock) { dir.listFiles().orEmpty().forEach { it.delete() } }

    private fun keepNewestHalf(f: File) {
        val lines = f.readLines()
        f.writeText(lines.drop(lines.size / 2).joinToString("\n", postfix = "\n"))
    }

    companion object {
        private const val MAX_PENDING_BYTES = 4L * 1024 * 1024
        private const val MAX_EVENTS_PER_POST = 500
        private const val MB = 1024L * 1024

        /** Champs qui peuvent identifier une personne ou un lieu : remplacés par une empreinte par défaut. */
        val PRIVATE_KEYS = setOf("name", "final_name", "folder", "path", "dest", "query", "nas_path", "relative_path")

        /** Empreinte courte et stable : permet de suivre un même fichier sans révéler son nom. */
        fun fingerprint(s: String): String =
            "h:" + MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
    }
}
