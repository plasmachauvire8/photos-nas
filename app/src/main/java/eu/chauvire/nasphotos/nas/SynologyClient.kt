package eu.chauvire.nasphotos.nas

import eu.chauvire.nasphotos.data.NasConfig
import eu.chauvire.nasphotos.data.Settings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.FileNotFoundException
import java.io.InputStream
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

// IOException : une erreur levée dans l'intercepteur OkHttp ne doit pas faire planter un appel asynchrone (Coil)
open class NasException(message: String, val code: Int? = null, val raw: String? = null) : IOException(message)
class OtpRequiredException(message: String) : NasException(message, 403)
/** Aucune URL du NAS ne répond (hors réseau, VPN coupé…) : on réessaiera plus tard. */
class NasUnreachableException(message: String) : NasException(message)
/** Même erreur sur plusieurs photos de suite : le NAS refuse tout, inutile de continuer le passage. */
class RepeatedFailureException(message: String, code: Int?) : NasException(message, code)
/** Le fichier du téléphone pose problème (illisible, modifié pendant l'envoi) : ni le réseau ni le NAS n'y sont pour rien. */
class LocalFileException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class NasEntry(
    val path: String,
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val mtime: Long,   // secondes
    val crtime: Long,  // secondes
)

/**
 * Client de l'API File Station de DSM (lecture seule : on ne fait que lister, lire des miniatures et télécharger).
 *
 * Les URL d'images/vidéos sont construites sur un hôte fictif [PLACEHOLDER_HOST] ; l'intercepteur les réécrit vers
 * l'URL du NAS joignable (locale ou distante) et ajoute l'identifiant de session `_sid`. Ainsi les clés du cache de
 * miniatures ne dépendent ni de l'URL utilisée ni de la session.
 */
class SynologyClient(private val settings: Settings) {

    private data class Session(val base: HttpUrl, val sid: String)

    @Volatile var config: NasConfig = settings.load(); private set
    @Volatile private var session: Session? = null
    /** Envoi en cours, pour pouvoir l'interrompre (« Tout annuler »). */
    @Volatile private var uploadCall: Call? = null

    /** Réseau courant (intercepteur de session inclus) : sert aussi à Coil et Media3. */
    val callFactory = Call.Factory { clients.api.newCall(it) }

    /** URL du NAS réellement utilisée (affichage). */
    val activeBaseUrl: String? get() = session?.base?.toString()?.trimEnd('/')

    /** Type d'URL utilisée, pour le journal (jamais l'adresse elle-même). */
    val activeUrlKind: String? get() = activeBaseUrl?.let { urlKind(it) }

    private fun urlKind(url: String) = when (url.trimEnd('/')) {
        config.localUrl.trim().trimEnd('/') -> "locale"
        config.remoteUrl.trim().trimEnd('/') -> "distante"
        else -> "autre"
    } + if (url.startsWith("https")) "_https" else "_http"

    /** Événements de connexion vers le journal (branché par le dépôt). */
    @Volatile var onEvent: ((String, Array<Pair<String, Any?>>) -> Unit)? = null
    private fun emit(event: String, vararg fields: Pair<String, Any?>) = runCatching { onEvent?.invoke(event, arrayOf(*fields)) }

    fun updateConfig(c: NasConfig) {
        settings.save(c)
        config = settings.load()
        session = null
        clients = buildClients(config)
    }

    // ---------------------------------------------------------------- session

    /** Ouvre une session si besoin. [otp] : code 2FA saisi par l'utilisateur. */
    @Synchronized
    fun ensureSession(otp: String? = null): String {
        session?.let { if (otp == null) return it.sid }
        val c = config
        if (c.urls.isEmpty() || c.account.isBlank() || c.password.isBlank()) throw NasException("Réglages du NAS incomplets")
        var lastNetworkError: IOException? = null
        val t0 = System.currentTimeMillis()
        for (url in c.urls) {
            val base = runCatching { "$url/".toHttpUrl() }.getOrElse { throw NasException("URL invalide : $url") }
            val form = FormBody.Builder()
                .add("api", "SYNO.API.Auth").add("version", "6").add("method", "login")
                .add("account", c.account).add("passwd", c.password)
                .add("session", "FileStation").add("format", "sid")
                .add("enable_device_token", "yes").add("device_name", "PhotosNAS-Android")
            settings.deviceToken?.let { form.add("device_id", it) }
            otp?.takeIf { it.isNotBlank() }?.let { form.add("otp_code", it.trim()) }
            val req = Request.Builder().url(base.resolve("webapi/entry.cgi")!!).post(form.build()).build()
            val json = try {
                // Client « sonde » : délai de connexion court pour basculer vite de l'URL locale à la distante
                clients.probe.newCall(req).execute().use { parse(it) }
            } catch (e: IOException) {
                emit("nas_login_unreachable", "url" to urlKind(url), "exception" to e.javaClass.simpleName,
                    "error" to e.message, "duration_ms" to System.currentTimeMillis() - t0)
                lastNetworkError = e; continue
            }
            if (!json.success) {
                val code = json.errorCode
                emit("nas_login_error", "url" to urlKind(url), "code" to code, "otp" to (otp != null),
                    "duration_ms" to System.currentTimeMillis() - t0)
                if (code == 403 || code == 406) throw OtpRequiredException(authMessage(code))
                throw NasException(authMessage(code), code)
            }
            val data = json.data ?: throw NasException("Réponse de connexion vide")
            val sid = data.str("sid") ?: throw NasException("Pas de sid dans la réponse")
            data.str("did")?.takeIf { it.isNotEmpty() }?.let { settings.deviceToken = it }
            session = Session(base, sid)
            emit("nas_login", "url" to urlKind(url), "otp" to (otp != null), "trusted_device" to (settings.deviceToken != null),
                "pinned_cert" to c.certSha256.isNotBlank(), "duration_ms" to System.currentTimeMillis() - t0)
            return sid
        }
        throw NasUnreachableException("NAS injoignable (${c.urls.joinToString()}) : ${lastNetworkError?.message ?: "aucune URL"}")
    }

    @Synchronized
    private fun invalidate(sid: String) {
        if (session?.sid == sid) session = null
    }

    private val sessionInterceptor = Interceptor { chain ->
        val req = chain.request()
        if (req.url.host != PLACEHOLDER_HOST) return@Interceptor chain.proceed(req)
        var sid = ensureSession()
        var resp = chain.proceed(rewrite(req, sid))
        if (isSessionError(resp)) {
            resp.close()
            invalidate(sid)
            sid = ensureSession()
            resp = chain.proceed(rewrite(req, sid))
        }
        resp
    }

    /** Une nouvelle tentative pour une lecture coupée par le réseau (connexion fermée par le NAS, Wi-Fi qui bascule…). */
    private val retryInterceptor = Interceptor { chain ->
        try {
            chain.proceed(chain.request())
        } catch (e: IOException) {
            if (e is NasException || chain.request().method != "GET" || chain.call().isCanceled()) throw e
            chain.proceed(chain.request())
        }
    }

    // déclaré après les intercepteurs qu'il utilise : ordre d'initialisation des propriétés
    @Volatile private var clients = buildClients(config)

    private fun rewrite(req: Request, sid: String): Request {
        val base = session?.base ?: throw IOException("Pas de session")
        val rel = req.url.encodedPath.trimStart('/') + (req.url.encodedQuery?.let { "?$it" } ?: "")
        val url = base.resolve(rel)!!.newBuilder().setQueryParameter("_sid", sid).build()
        return req.newBuilder().url(url).build()
    }

    /** DSM renvoie un JSON d'erreur (même pour une miniature) quand la session a expiré. */
    private fun isSessionError(resp: Response): Boolean {
        val type = resp.body?.contentType()?.toString().orEmpty()
        if (type.startsWith("image/") || type.startsWith("video/") || type.contains("octet-stream")) return false
        val body = runCatching { resp.peekBody(64 * 1024).string() }.getOrNull() ?: return false
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return false
        val code = (obj["error"] as? JsonObject)?.get("code")?.jsonPrimitive?.intOrNull
        return obj["success"]?.jsonPrimitive?.booleanOrNull == false && code in SESSION_ERRORS
    }

    // ---------------------------------------------------------------- API

    private fun apiUrl(params: Map<String, String>): HttpUrl {
        val b = HttpUrl.Builder().scheme("http").host(PLACEHOLDER_HOST).addPathSegments("webapi/entry.cgi")
        params.forEach { (k, v) -> b.addQueryParameter(k, v) }
        return b.build()
    }

    /**
     * [post] : paramètres dans le corps (formulaire) et non dans l'URL. Indispensable pour les longues listes de
     * chemins : une URL de plusieurs dizaines de Ko dépasse la taille d'en-tête admise et le flux HTTP/2 est
     * coupé (« stream was reset: CANCEL »). Seul `_sid` reste dans l'URL (ajouté par l'intercepteur de session).
     */
    private fun call(params: Map<String, String>, post: Boolean = false): JsonObject {
        val req = if (post) {
            val form = FormBody.Builder().apply { params.forEach { (k, v) -> add(k, v) } }.build()
            Request.Builder().url(apiUrl(emptyMap())).post(form).build()
        } else {
            Request.Builder().url(apiUrl(params)).build()
        }
        val resp = clients.api.newCall(req).execute()
        val json = resp.use { parse(it) }
        if (!json.success) throw NasException("${fileMessage(json.errorCode)} (code ${json.errorCode})", json.errorCode, json.raw)
        return json.data ?: JsonObject(emptyMap())
    }

    /** Dossiers partagés visibles par le compte (racine du sélecteur de dossier). */
    fun listShares(): List<NasEntry> {
        val data = call(mapOf("api" to "SYNO.FileStation.List", "version" to "2", "method" to "list_share"))
        return data["shares"]?.jsonArray.orEmpty().map { entry(it.jsonObject) }
    }

    /** Contenu direct d'un dossier, toutes pages. */
    fun list(folder: String): List<NasEntry> {
        val out = ArrayList<NasEntry>()
        var offset = 0
        while (true) {
            val data = call(
                mapOf(
                    "api" to "SYNO.FileStation.List", "version" to "2", "method" to "list",
                    "folder_path" to folder, "offset" to "$offset", "limit" to "$PAGE",
                    "additional" to """["size","time"]""",
                )
            )
            val files = data["files"]?.jsonArray.orEmpty()
            files.mapTo(out) { entry(it.jsonObject) }
            val total = data["total"]?.jsonPrimitive?.intOrNull ?: out.size
            offset += files.size
            if (files.isEmpty() || offset >= total) break
        }
        return out
    }

    /** Infos sur des chemins précis ; un chemin absent du NAS est absent du résultat. */
    fun getInfo(paths: List<String>): Map<String, NasEntry> {
        if (paths.isEmpty()) return emptyMap()
        val data = try {
            call(
                mapOf(
                    "api" to "SYNO.FileStation.List", "version" to "2", "method" to "getinfo",
                    "path" to JsonArray(paths.map(::JsonPrimitive)).toString(),
                    "additional" to """["size","time"]""",
                ),
                post = true,
            )
        } catch (e: NasException) {
            // 408 = « fichier introuvable » : sur un lot, on ne sait pas lequel → vérification un par un
            if (e.code == 408 && paths.size > 1) return paths.flatMap { getInfo(listOf(it)).entries }
                .associate { it.key to it.value }
            if (e.code == 408) return emptyMap()
            throw e
        }
        return data["files"]?.jsonArray.orEmpty().map { it.jsonObject }
            .filter { it["code"] == null && it["additional"] != null }
            .map { entry(it) }
            .associateBy { it.path }
    }

    fun thumbUrl(path: String, size: String = "medium"): String = apiUrl(
        mapOf("api" to "SYNO.FileStation.Thumb", "version" to "2", "method" to "get", "path" to path, "size" to size)
    ).toString()

    fun downloadUrl(path: String): String = apiUrl(
        mapOf("api" to "SYNO.FileStation.Download", "version" to "2", "method" to "download", "path" to path, "mode" to "open")
    ).toString()

    /** Flux du fichier original (pour la restauration sur le téléphone). L'appelant ferme la réponse. */
    fun openDownload(path: String): Response {
        val resp = clients.download.newCall(Request.Builder().url(downloadUrl(path)).build()).execute()
        val type = resp.body?.contentType()?.toString().orEmpty()
        if (!resp.isSuccessful || type.contains("json")) {
            val msg = resp.body?.string()?.take(200)
            resp.close()
            throw NasException("Téléchargement refusé : HTTP ${resp.code} $msg")
        }
        return resp
    }

    /**
     * Envoie un fichier dans [destFolder] (créé au besoin) via SYNO.FileStation.Upload.
     * Renvoie false si un fichier du même nom existe déjà : rien n'est jamais écrasé.
     * [open] doit pouvoir être rappelé (nouvel essai après une session expirée).
     */
    fun upload(
        destFolder: String,
        name: String,
        size: Long,
        mtimeMs: Long,
        mime: String,
        open: () -> InputStream,
        onProgress: (Long) -> Unit,
        withTimes: Boolean = true,
    ): Boolean {
        val fields = buildList {
            add("path" to destFolder)
            add("create_parents" to "true")
            if (withTimes) { add("mtime" to "$mtimeMs"); add("crtime" to "$mtimeMs") }
        }
        val body = UploadBody(fields, name, mime, size, open, onProgress)
        val url = apiUrl(mapOf("api" to "SYNO.FileStation.Upload", "version" to "2", "method" to "upload"))
        val c = clients.upload.newCall(Request.Builder().url(url).post(body).build())
        uploadCall = c
        val json = try {
            c.execute().use { parse(it) }
        } finally {
            uploadCall = null
        }
        if (json.success) return true
        if (json.errorCode == 414) return false
        throw NasException(uploadMessage(json.errorCode), json.errorCode, json.raw)
    }

    /** Coupe l'envoi en cours : l'appel lève une IOException « Canceled ». */
    fun cancelUpload() {
        uploadCall?.cancel()
    }

    /** Crée [path] et ses parents (aucune erreur s'il existe déjà). */
    fun createFolder(path: String) {
        val p = path.trimEnd('/')
        val parent = p.substringBeforeLast('/', "")
        if (parent.isEmpty()) return // racine d'un dossier partagé : existe forcément
        call(
            mapOf(
                "api" to "SYNO.FileStation.CreateFolder", "version" to "2", "method" to "create",
                // en JSON : en v2, DSM lit `name=10` comme un nombre et répond 400 (dossiers de mois 01…12)
                "folder_path" to JsonArray(listOf(JsonPrimitive(parent))).toString(),
                "name" to JsonArray(listOf(JsonPrimitive(p.substringAfterLast('/')))).toString(),
                "force_parent" to "true",
            )
        )
    }

    // ---------------------------------------------------------------- TLS

    private class Clients(val probe: OkHttpClient, val api: OkHttpClient, val download: OkHttpClient, val upload: OkHttpClient)

    private fun buildClients(c: NasConfig): Clients {
        // DSM (nginx) ferme les connexions inactives : on ne les garde pas plus longtemps que lui
        val base = OkHttpClient.Builder().applyTls(c.certSha256)
            .connectionPool(ConnectionPool(5, 30, TimeUnit.SECONDS)).build()
        val probe = base.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
        val api = base.newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
            .addInterceptor(retryInterceptor).addInterceptor(sessionInterceptor).build()
        val download = api.newBuilder().readTimeout(5, TimeUnit.MINUTES).build()
        val upload = api.newBuilder().writeTimeout(5, TimeUnit.MINUTES).readTimeout(5, TimeUnit.MINUTES).build()
        return Clients(probe, api, download, upload)
    }

    private fun OkHttpClient.Builder.applyTls(pin: String): OkHttpClient.Builder {
        val pinNorm = normalizePin(pin)
        if (pinNorm.isEmpty()) return this
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        val default = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        // Accepte la chaîne de confiance système OU le certificat feuille dont l'empreinte a été validée par l'utilisateur
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                default.checkClientTrusted(chain, authType)
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (chain.isNotEmpty() && sha256(chain[0]) == pinNorm) return
                default.checkServerTrusted(chain, authType)
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = default.acceptedIssuers
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        val defaultVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
        return sslSocketFactory(ssl.socketFactory, tm).hostnameVerifier { host, s ->
            val leaf = runCatching { s.peerCertificates.firstOrNull() as? X509Certificate }.getOrNull()
            (leaf != null && sha256(leaf) == pinNorm) || defaultVerifier.verify(host, s)
        }
    }

    companion object {
        const val PLACEHOLDER_HOST = "nas.invalid"
        private const val PAGE = 1000
        private val SESSION_ERRORS = setOf(106, 107, 119)

        fun normalizePin(pin: String) = pin.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }

        fun sha256(cert: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02X".format(it) }

        /**
         * Lit le certificat présenté par [url] sans le valider, pour que l'utilisateur compare l'empreinte
         * avec celle affichée par DSM (Panneau de configuration > Sécurité > Certificat). Aucune donnée envoyée.
         */
        fun fetchCertificateSha256(url: String): String {
            var found: String? = null
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    found = chain.firstOrNull()?.let(::sha256)
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
            val client = OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }.connectTimeout(5, TimeUnit.SECONDS).build()
            runCatching { client.newCall(Request.Builder().url(url.trimEnd('/') + "/webapi/query.cgi").head().build()).execute().close() }
            return found?.chunked(2)?.joinToString(":") ?: throw NasException("Pas de certificat TLS (URL en https ?)")
        }

        // --- analyse JSON (fonctions pures, testées) ---

        /** [raw] : réponse brute (tronquée) d'un échec, pour le journal (DSM détaille parfois dans `error.errors`). */
        class ApiResult(val success: Boolean, val errorCode: Int?, val data: JsonObject?, val raw: String? = null)

        fun parseBody(body: String): ApiResult {
            val obj = runCatching { Json.parseToJsonElement(body).jsonObject }
                .getOrElse { throw NasException("Réponse inattendue du NAS : ${body.take(120)}") }
            val success = obj["success"]?.jsonPrimitive?.booleanOrNull == true
            return ApiResult(
                success = success,
                errorCode = (obj["error"] as? JsonObject)?.get("code")?.jsonPrimitive?.intOrNull,
                data = obj["data"] as? JsonObject,
                raw = if (success) null else body.take(500),
            )
        }

        private fun parse(resp: Response): ApiResult {
            if (!resp.isSuccessful) throw NasException("HTTP ${resp.code} sur ${resp.request.url.encodedPath}")
            return parseBody(resp.body?.string().orEmpty())
        }

        fun entry(o: JsonObject): NasEntry {
            val add = o["additional"] as? JsonObject
            val time = add?.get("time") as? JsonObject
            return NasEntry(
                path = o.str("path").orEmpty(),
                name = o.str("name").orEmpty(),
                isDir = o["isdir"]?.jsonPrimitive?.booleanOrNull == true,
                size = add?.get("size")?.jsonPrimitive?.longOrNull ?: 0,
                mtime = time?.get("mtime")?.jsonPrimitive?.longOrNull ?: 0,
                crtime = time?.get("crtime")?.jsonPrimitive?.longOrNull ?: 0,
            )
        }

        private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        private fun JsonArray?.orEmpty() = this ?: JsonArray(emptyList())

        fun authMessage(code: Int?) = when (code) {
            400 -> "Compte ou mot de passe incorrect"
            401 -> "Compte désactivé"
            402 -> "Permission refusée pour ce compte"
            403 -> "Code de vérification en deux étapes requis"
            404 -> "Code de vérification incorrect"
            406 -> "La vérification en deux étapes est imposée : saisir le code"
            407 -> "Adresse IP bloquée par le NAS"
            408, 409, 410 -> "Mot de passe expiré : le changer dans DSM"
            else -> "Connexion refusée (code $code)"
        }

        fun uploadMessage(code: Int?) = when (code) {
            105, 407 -> "Écriture refusée : donner au compte DSM le droit d'écriture sur le dossier de sauvegarde"
            408 -> "Dossier de destination introuvable"
            1800 -> "Taille reçue différente de la taille annoncée (fichier modifié pendant l'envoi ?)"
            1801 -> "Envoi trop lent (délai dépassé)"
            1802 -> "Nom de fichier absent de l'envoi"
            1803 -> "Envoi interrompu"
            1804 -> "Fichier trop gros pour le système de fichiers du NAS"
            1805 -> "Fichier déjà présent"
            else -> fileMessage(code)
        }.let { if (code != null) "$it (code $code)" else it }

        /** Codes communs de File Station (doc « File Station API », chapitre Common error codes). */
        fun fileMessage(code: Int?) = when (code) {
            105 -> "Accès refusé (droits du compte sur le dossier ?)"
            106, 107, 119 -> "Session expirée"
            400 -> "Paramètre invalide"
            401 -> "Erreur inconnue du NAS pendant l'opération"
            402 -> "NAS trop occupé"
            403, 404, 405 -> "Utilisateur ou groupe non autorisé pour cette opération"
            406 -> "Impossible de lire les infos du compte (annuaire)"
            407 -> "Opération non permise"
            408 -> "Fichier ou dossier introuvable"
            409 -> "Système de fichiers non pris en charge"
            411 -> "Système de fichiers en lecture seule"
            412, 413 -> "Nom de fichier trop long"
            414 -> "Fichier déjà présent"
            415 -> "Quota du compte dépassé sur le NAS"
            416 -> "Plus de place sur le NAS"
            417 -> "Erreur d'entrée/sortie sur le NAS (disque ?)"
            418 -> "Nom ou chemin interdit"
            419, 420 -> "Nom de fichier interdit"
            421 -> "Ressource occupée sur le NAS"
            1100 -> "Création du dossier refusée"
            1101 -> "Trop de dossiers dans le dossier parent"
            else -> "Erreur File Station"
        }

        /** Erreurs qui se reproduiront à l'identique : inutile de renvoyer le fichier. */
        val PERMANENT_ERRORS = setOf(400, 403, 404, 405, 409, 411, 412, 413, 418, 419, 420, 1101, 1802, 1804)
    }
}

/**
 * Corps multipart de SYNO.FileStation.Upload, écrit à la main pour être identique à celui de curl (qui marche) :
 * avec le MultipartBody d'OkHttp, DSM répondait 401 au bout de ~10 s à tous les envois (paramètres api/version/method
 * répétés dans le corps, en-tête Content-Length dans chaque partie). Les paramètres d'API restent dans l'URL,
 * le fichier est la dernière partie, et exactement [size] octets sont envoyés.
 */
class UploadBody(
    fields: List<Pair<String, String>>,
    fileName: String,
    mime: String,
    private val size: Long,
    private val open: () -> InputStream,
    private val onProgress: (Long) -> Unit,
    boundary: String = "----PhotosNAS" + java.util.UUID.randomUUID().toString().replace("-", ""),
) : RequestBody() {
    private val type = "multipart/form-data; boundary=$boundary".toMediaTypeOrNull()
    private val head: ByteArray
    private val tail = "$CRLF--$boundary--$CRLF".toByteArray()

    init {
        val safeName = fileName.replace("\"", "%22").replace("\r", "").replace("\n", "")
        head = buildString {
            for ((k, v) in fields) {
                append("--$boundary${CRLF}Content-Disposition: form-data; name=\"$k\"$CRLF$CRLF$v$CRLF")
            }
            append("--$boundary${CRLF}Content-Disposition: form-data; name=\"file\"; filename=\"$safeName\"$CRLF")
            append("Content-Type: ${mime.ifBlank { "application/octet-stream" }}$CRLF$CRLF")
        }.toByteArray()
    }

    override fun contentType() = type
    override fun contentLength() = head.size + size + tail.size

    override fun writeTo(sink: BufferedSink) {
        sink.write(head)
        reading { open() }.use { input ->
            val buf = ByteArray(256 * 1024)
            var sent = 0L
            while (sent < size) {
                val n = reading { input.read(buf, 0, minOf(buf.size.toLong(), size - sent).toInt()) }
                if (n < 0) break
                sink.write(buf, 0, n)
                sent += n
                onProgress(sent)
            }
            // taille annoncée fausse (fichier modifié depuis l'indexation) : on coupe plutôt que d'envoyer un corps faux
            if (sent != size || reading { input.read() } >= 0) {
                throw LocalFileException("Taille du fichier modifiée pendant l'envoi ($sent / $size octets)")
            }
        }
        sink.write(tail)
    }

    /** Erreur de lecture du fichier local, à ne pas confondre avec une coupure réseau (fichier absent : laissé tel quel). */
    private inline fun <T> reading(block: () -> T): T = try {
        block()
    } catch (e: FileNotFoundException) {
        throw e
    } catch (e: IOException) {
        throw LocalFileException("Lecture impossible sur le téléphone : ${e.message}", e)
    }

    private companion object {
        const val CRLF = "\r\n"
    }
}

/**
 * Dossier système à ne pas parcourir : @eaDir (miniatures DSM), @tmp, #recycle, .SynologyWorkingDirectory…
 * Exception : @DH-<DOMAINE> et @LH-<LDAP>, où DSM range les dossiers personnels des comptes de domaine / LDAP
 * dans « homes » (ex. /homes/@DH-EXEMPLE/1234/jean).
 */
fun isSystemFolder(name: String): Boolean = when {
    name.isEmpty() -> true
    name.startsWith("@DH-") || name.startsWith("@LH-") -> false
    else -> name[0] in "@#."
}
