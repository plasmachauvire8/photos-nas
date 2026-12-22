package eu.chauvire.nasphotos.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Réglages de connexion au NAS. Mot de passe et jeton d'appareil chiffrés par une clé du Keystore Android. */
data class NasConfig(
    val localUrl: String = "",      // ex. http://192.168.1.10:5000 (essayée en premier)
    val remoteUrl: String = "",     // ex. https://nas.exemple.fr:5001 (hors de la maison), facultative
    val account: String = "",
    val password: String = "",
    val backupFolder: String = "",  // dossier de sauvegarde Synology Drive vu par File Station, ex. /home/Drive/Photos
    val certSha256: String = "",    // empreinte SHA-256 du certificat auto-signé accepté (vide = confiance système)
    val uploads: Boolean = true,    // false : consultation seule (aucun envoi, dossier de sauvegarde facultatif)
) {
    val isComplete get() = (localUrl.isNotBlank() || remoteUrl.isNotBlank()) && account.isNotBlank() &&
        password.isNotBlank() && (!uploads || backupFolder.isNotBlank())
    val urls get() = listOf(localUrl, remoteUrl).map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }
}

/** Options de la sauvegarde automatique (mêmes réglages que la sauvegarde de photos de Synology Drive). */
data class BackupSettings(
    val enabled: Boolean = false,
    val folders: Set<String> = setOf("DCIM/Camera/"), // dossiers du téléphone (RELATIVE_PATH)
    val videos: Boolean = true,
    val includeExisting: Boolean = false, // false : seulement les photos arrivées après [since]
    val since: Long = 0,                  // ms, date d'activation
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
)

/** Fournisseur de l'analyse IA des photos. Aucun par défaut : rien ne part tant que l'utilisateur n'en choisit pas. */
enum class AiProvider(val label: String, val defaultModel: String) {
    NONE("Désactivée", ""),
    GEMINI("Google Gemini", "gemini-2.5-flash"),
    CLAUDE("Anthropic Claude", "claude-opus-5-5"),
    OPENAI("OpenAI (ChatGPT)", "gpt-5-mini"),
    /** Toute API compatible OpenAI (/chat/completions) : Ollama, LM Studio, OpenRouter, Mistral… */
    COMPATIBLE("Autre (API compatible OpenAI)", ""),
    /** File d'analyse sur son propre serveur (api/fastapi) traitée par un worker GPU (tools/vision_worker.py). */
    SELF_HOSTED("Serveur auto-hébergé (api/fastapi)", ""),
}

/** Réglages de l'analyse IA : clé chiffrée, modèle et URL saisis par l'utilisateur (aucune valeur imposée). */
data class AiConfig(
    val provider: AiProvider = AiProvider.NONE,
    val apiKey: String = "",
    val model: String = "",
    val baseUrl: String = "",   // COMPATIBLE : ex. http://192.168.1.10:11434/v1 ; SELF_HOSTED : ex. https://api.exemple.fr
) {
    val enabled get() = when (provider) {
        AiProvider.NONE -> false
        AiProvider.GEMINI, AiProvider.CLAUDE, AiProvider.OPENAI -> apiKey.isNotBlank() && model.isNotBlank()
        AiProvider.COMPATIBLE -> baseUrl.isNotBlank() && model.isNotBlank() // clé facultative (serveur local)
        AiProvider.SELF_HOSTED -> baseUrl.isNotBlank() && apiKey.isNotBlank()
    }
    /** File sur un serveur (résultats récupérés plus tard) plutôt que description immédiate par le fournisseur. */
    val queued get() = provider == AiProvider.SELF_HOSTED
}

/**
 * Journal d'événements et de métriques, envoyé par lots en POST JSON vers un webhook choisi par l'utilisateur.
 * Désactivé et sans destination par défaut.
 */
data class JournalConfig(
    val enabled: Boolean = false,
    val url: String = "",
    val headerName: String = "Authorization",
    val headerValue: String = "",   // ex. « Bearer <clé> » ; chiffré
    val includeNames: Boolean = false, // false : noms de fichiers, dossiers et recherches remplacés par une empreinte
) {
    val active get() = enabled && url.isNotBlank()
}

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("nas", Context.MODE_PRIVATE)

    fun load() = NasConfig(
        localUrl = prefs.getString(K_LOCAL, "") ?: "",
        remoteUrl = prefs.getString(K_REMOTE, "") ?: "",
        account = prefs.getString(K_ACCOUNT, "") ?: "",
        password = decrypt(prefs.getString(K_PASSWORD, null)) ?: "",
        backupFolder = prefs.getString(K_FOLDER, "") ?: "",
        certSha256 = prefs.getString(K_CERT, "") ?: "",
        uploads = prefs.getBoolean(K_UPLOADS, true),
    )

    fun save(c: NasConfig) {
        val old = load()
        prefs.edit().apply {
            putString(K_LOCAL, c.localUrl.trim())
            putString(K_REMOTE, c.remoteUrl.trim())
            putString(K_ACCOUNT, c.account.trim())
            putString(K_PASSWORD, encrypt(c.password))
            putString(K_FOLDER, c.backupFolder.trim().trimEnd('/'))
            putString(K_CERT, c.certSha256.trim())
            putBoolean(K_UPLOADS, c.uploads)
            // Changement de compte : le jeton 2FA de l'ancien compte ne vaut plus rien
            if (old.account != c.account.trim()) remove(K_DEVICE_TOKEN)
        }.apply()
    }

    /** Jeton « appareil de confiance » renvoyé par DSM après un login 2FA (évite de redemander le code). */
    var deviceToken: String?
        get() = decrypt(prefs.getString(K_DEVICE_TOKEN, null))
        set(v) = prefs.edit().putString(K_DEVICE_TOKEN, v?.let(::encrypt)).apply()

    /** Dernière indexation complète réussie (ms). */
    var lastScan: Long
        get() = prefs.getLong(K_LAST_SCAN, 0)
        set(v) = prefs.edit().putLong(K_LAST_SCAN, v).apply()

    fun loadBackup() = BackupSettings(
        // compte en consultation seule : jamais de sauvegarde automatique (le choix est gardé pour plus tard)
        enabled = prefs.getBoolean("bk_enabled", false) && prefs.getBoolean(K_UPLOADS, true),
        folders = prefs.getStringSet("bk_folders", null) ?: setOf("DCIM/Camera/"),
        videos = prefs.getBoolean("bk_videos", true),
        includeExisting = prefs.getBoolean("bk_existing", false),
        since = prefs.getLong("bk_since", 0),
        wifiOnly = prefs.getBoolean("bk_wifi", true),
        chargingOnly = prefs.getBoolean("bk_charging", false),
    )

    fun saveBackup(b: BackupSettings) = prefs.edit()
        .putBoolean("bk_enabled", b.enabled)
        .putStringSet("bk_folders", b.folders)
        .putBoolean("bk_videos", b.videos)
        .putBoolean("bk_existing", b.includeExisting)
        .putLong("bk_since", b.since)
        .putBoolean("bk_wifi", b.wifiOnly)
        .putBoolean("bk_charging", b.chargingOnly)
        .apply()

    /** Dernier passage de la sauvegarde automatique (ms) et son bilan. */
    var lastBackupRun: Long
        get() = prefs.getLong("bk_last_run", 0)
        set(v) = prefs.edit().putLong("bk_last_run", v).apply()
    var lastBackupMessage: String
        get() = prefs.getString("bk_last_msg", "") ?: ""
        set(v) = prefs.edit().putString("bk_last_msg", v).apply()

    /** « Libérer de l'espace » : dossiers cochés, et dossiers déjà proposés (un nouveau prend le choix par défaut). */
    var freeChosen: Set<String>
        get() = prefs.getStringSet("free_chosen", null)?.toSet() ?: emptySet()
        set(v) = prefs.edit().putStringSet("free_chosen", v).apply()
    var freeSeen: Set<String>
        get() = prefs.getStringSet("free_seen", null)?.toSet() ?: emptySet()
        set(v) = prefs.edit().putStringSet("free_seen", v).apply()
    /** Garder la copie locale des photos récentes (partage depuis les autres applis), et sur combien de jours. */
    var freeKeepRecent: Boolean
        get() = prefs.getBoolean("free_keep_recent", true)
        set(v) = prefs.edit().putBoolean("free_keep_recent", v).apply()
    var freeKeepDays: Int
        get() = prefs.getInt("free_keep_days", 7)
        set(v) = prefs.edit().putInt("free_keep_days", v).apply()

    /** Affichage de la galerie (noms d'énumérations ; tri, regroupement, grille / liste, colonnes). */
    fun loadView(): Map<String, String> = listOf("view_sort", "view_group", "view_mode")
        .mapNotNull { k -> prefs.getString(k, null)?.let { k to it } }.toMap() +
        ("view_cols" to prefs.getInt("view_cols", 4).toString())

    fun saveView(sort: String, group: String, mode: String, cols: Int) = prefs.edit()
        .putString("view_sort", sort).putString("view_group", group).putString("view_mode", mode)
        .putInt("view_cols", cols).apply()

    /** Analyse IA : dernier changement récupéré de l'API (synchro incrémentale). */
    var visionSeq: Long
        get() = prefs.getLong("vision_seq", 0)
        set(v) = prefs.edit().putLong("vision_seq", v).apply()

    // --- Analyse IA et journal : propres à l'installation (communs à tous les comptes DSM) ---

    fun loadAi() = AiConfig(
        provider = AiProvider.entries.firstOrNull { it.name == prefs.getString(K_AI_PROVIDER, null) } ?: AiProvider.NONE,
        apiKey = decrypt(prefs.getString(K_AI_KEY, null)) ?: "",
        model = prefs.getString(K_AI_MODEL, "") ?: "",
        baseUrl = prefs.getString(K_AI_URL, "") ?: "",
    )

    fun saveAi(c: AiConfig) = prefs.edit()
        .putString(K_AI_PROVIDER, c.provider.name)
        .putString(K_AI_KEY, c.apiKey.trim().takeIf { it.isNotEmpty() }?.let(::encrypt))
        .putString(K_AI_MODEL, c.model.trim())
        .putString(K_AI_URL, c.baseUrl.trim().trimEnd('/'))
        .apply()

    fun loadJournal() = JournalConfig(
        enabled = prefs.getBoolean(K_LOG_ENABLED, false),
        url = prefs.getString(K_LOG_URL, "") ?: "",
        headerName = prefs.getString(K_LOG_HEADER, null) ?: "Authorization",
        headerValue = decrypt(prefs.getString(K_LOG_HEADER_VALUE, null)) ?: "",
        includeNames = prefs.getBoolean(K_LOG_NAMES, false),
    )

    fun saveJournal(c: JournalConfig) = prefs.edit()
        .putBoolean(K_LOG_ENABLED, c.enabled)
        .putString(K_LOG_URL, c.url.trim())
        .putString(K_LOG_HEADER, c.headerName.trim())
        .putString(K_LOG_HEADER_VALUE, c.headerValue.trim().takeIf { it.isNotEmpty() }?.let(::encrypt))
        .putBoolean(K_LOG_NAMES, c.includeNames)
        .apply()

    /** Lecture rapide (à chaque événement) : journal actif ? */
    val journalActive get() = prefs.getBoolean(K_LOG_ENABLED, false) && !prefs.getString(K_LOG_URL, null).isNullOrBlank()
    val journalNames get() = prefs.getBoolean(K_LOG_NAMES, false)

    /** Identifiant aléatoire de cette installation (distingue les téléphones dans le journal, rien d'autre). */
    val installId: String
        get() = prefs.getString("install_id", null) ?: java.util.UUID.randomUUID().toString()
            .also { prefs.edit().putString("install_id", it).apply() }

    // --- Profils : un jeu de réglages complet par compte DSM ---
    //
    // Le fichier « nas » reste celui du compte actif (tout le reste de l'appli le lit sans changement).
    // Chaque compte enregistré a une copie de ses clés dans « nas_profile_<hex du compte> » ; changer de compte
    // = copier l'actif dans son profil, puis le profil cible dans « nas ». Les valeurs chiffrées sont copiées
    // telles quelles (même clé Keystore). Seules les clés propres à l'installation restent communes.

    private val profileIndex = context.getSharedPreferences("nas_profiles", Context.MODE_PRIVATE)
    private val appContext = context.applicationContext

    private fun profilePrefs(account: String) = appContext.getSharedPreferences(
        "nas_profile_" + account.trim().lowercase().toByteArray().joinToString("") { "%02x".format(it) },
        Context.MODE_PRIVATE,
    )

    /** Comptes enregistrés (actif compris), triés. */
    fun profiles(): List<String> =
        (profileIndex.getStringSet("accounts", null).orEmpty() + load().account)
            .filter { it.isNotBlank() }.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }

    /**
     * Enregistre le compte actif comme profil, avec ses collections (sérialisées en JSON : elles vivent en base).
     */
    fun snapshotActive(collections: List<Pair<String, String>>) {
        val account = load().account
        if (account.isBlank()) return
        val dest = profilePrefs(account).edit().clear()
        prefs.all.forEach { (k, v) -> if (k !in GLOBAL_KEYS) dest.putAny(k, v) }
        val json = org.json.JSONArray(collections.map { (n, p) -> org.json.JSONObject().put("name", n).put("path", p) })
        dest.putString(K_PROFILE_COLLECTIONS, json.toString()).apply()
        profileIndex.edit().putStringSet("accounts", profiles().toSet() + account).apply()
    }

    /** Charge le profil [account] comme compte actif ; renvoie ses collections (nom, chemin). */
    fun activate(account: String): List<Pair<String, String>> {
        val src = profilePrefs(account).all
        val e = prefs.edit()
        prefs.all.keys.filter { it !in GLOBAL_KEYS }.forEach(e::remove)
        src.forEach { (k, v) -> if (k != K_PROFILE_COLLECTIONS && k !in GLOBAL_KEYS) e.putAny(k, v) }
        e.putLong(K_LAST_SCAN, 0) // l'index du NAS est vidé au changement de compte
        e.commit()
        val json = src[K_PROFILE_COLLECTIONS] as? String ?: return emptyList()
        return runCatching {
            val a = org.json.JSONArray(json)
            (0 until a.length()).map { a.getJSONObject(it).let { o -> o.getString("name") to o.getString("path") } }
        }.getOrDefault(emptyList())
    }

    /** Oublie un profil (pas le compte actif). */
    fun deleteProfile(account: String) {
        if (account.equals(load().account, ignoreCase = true)) return
        profilePrefs(account).edit().clear().apply()
        profileIndex.edit().putStringSet("accounts",
            profileIndex.getStringSet("accounts", null).orEmpty().filterNot { it.equals(account, true) }.toSet()).apply()
    }

    @Suppress("UNCHECKED_CAST")
    private fun android.content.SharedPreferences.Editor.putAny(k: String, v: Any?) {
        when (v) {
            is String -> putString(k, v)
            is Boolean -> putBoolean(k, v)
            is Int -> putInt(k, v)
            is Long -> putLong(k, v)
            is Float -> putFloat(k, v)
            is Set<*> -> putStringSet(k, (v as Set<String>).toSet())
        }
    }

    // --- Chiffrement AES-GCM, clé non exportable du Keystore ---

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val out = cipher.iv + cipher.doFinal(plain.toByteArray())
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String?): String? {
        if (stored.isNullOrEmpty()) return null
        return runCatching {
            val raw = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
            String(cipher.doFinal(raw, 12, raw.size - 12))
        }.getOrNull()
    }

    private companion object {
        const val KEY_ALIAS = "nasphotos_secret"
        const val K_LOCAL = "local_url"
        const val K_REMOTE = "remote_url"
        const val K_ACCOUNT = "account"
        const val K_PASSWORD = "password"
        const val K_FOLDER = "backup_folder"
        const val K_CERT = "cert_sha256"
        const val K_UPLOADS = "uploads"
        const val K_DEVICE_TOKEN = "device_token"
        const val K_LAST_SCAN = "last_scan"
        const val K_PROFILE_COLLECTIONS = "profile_collections"
        const val K_AI_PROVIDER = "ai_provider"
        const val K_AI_KEY = "ai_key"
        const val K_AI_MODEL = "ai_model"
        const val K_AI_URL = "ai_url"
        const val K_LOG_ENABLED = "log_enabled"
        const val K_LOG_URL = "log_url"
        const val K_LOG_HEADER = "log_header"
        const val K_LOG_HEADER_VALUE = "log_header_value"
        const val K_LOG_NAMES = "log_names"
        /** Propres à l'installation, communes à tous les comptes. */
        val GLOBAL_KEYS = setOf(
            "install_id", K_AI_PROVIDER, K_AI_KEY, K_AI_MODEL, K_AI_URL,
            K_LOG_ENABLED, K_LOG_URL, K_LOG_HEADER, K_LOG_HEADER_VALUE, K_LOG_NAMES,
        )
    }
}
