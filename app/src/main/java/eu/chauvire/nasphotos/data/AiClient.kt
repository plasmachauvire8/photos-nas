package eu.chauvire.nasphotos.data

import android.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/** Description d'une photo renvoyée par le modèle, avec la consommation quand le fournisseur la donne. */
data class AiResult(
    val description: String,
    val categorie: String,
    val tags: List<String>,
    val texte: String,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
)

/** Réglage à corriger (clé refusée, modèle ou URL introuvable) : inutile de réessayer les autres photos. */
class AiConfigException(message: String) : Exception(message)

/** Cette photo seulement est refusée (image rejetée, refus du modèle, réponse illisible). */
class AiPhotoException(message: String) : Exception(message)

/** Erreur passagère (quota, serveur saturé) : la file reste, nouvel essai plus tard. */
class AiTemporaryException(message: String) : IOException(message)

/**
 * Appel direct d'un modèle de vision (Gemini, Claude, OpenAI, ou toute API compatible OpenAI) depuis le téléphone,
 * en HTTP simple (OkHttp) : une photo réduite (JPEG ≤ 1024 px) + la consigne, réponse JSON imposée par un schéma
 * quand le fournisseur le permet.
 */
class AiClient(private val http: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }

    fun describe(cfg: AiConfig, jpeg: ByteArray): AiResult {
        val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        return when (cfg.provider) {
            AiProvider.GEMINI -> gemini(cfg, b64)
            AiProvider.CLAUDE -> claude(cfg, b64)
            AiProvider.OPENAI -> openAi(cfg, b64, "https://api.openai.com/v1", strictSchema = true)
            AiProvider.COMPATIBLE -> openAi(cfg, b64, cfg.baseUrl.trimEnd('/'), strictSchema = false)
            AiProvider.NONE, AiProvider.SELF_HOSTED -> throw AiConfigException("Fournisseur sans appel direct : ${cfg.provider.label}")
        }
    }

    // ------------------------------------------------------------------ Google Gemini

    private fun gemini(cfg: AiConfig, b64: String): AiResult {
        val body = buildJsonObject {
            putJsonArray("contents") {
                addJsonObject {
                    putJsonArray("parts") {
                        addJsonObject { putJsonObject("inline_data") { put("mime_type", "image/jpeg"); put("data", b64) } }
                        addJsonObject { put("text", PROMPT) }
                    }
                }
            }
            putJsonObject("generationConfig") {
                put("responseMimeType", "application/json")
                put("responseSchema", geminiSchema())
            }
        }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/${cfg.model.trim()}:generateContent"
        val res = post(url, body, mapOf("x-goog-api-key" to cfg.apiKey.trim()))
        val cand = res["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw AiPhotoException("Gemini : aucune réponse (${res["promptFeedback"]?.toString()?.take(200) ?: "bloquée"})")
        val finish = cand.str("finishReason")
        if (finish != null && finish !in setOf("STOP", "MAX_TOKENS")) throw AiPhotoException("Gemini : réponse interrompue ($finish)")
        val text = cand["content"]?.jsonObject?.get("parts")?.jsonArray
            ?.mapNotNull { it.jsonObject.str("text") }?.joinToString("").orEmpty()
        val usage = res["usageMetadata"]?.jsonObject
        return parse(text, usage?.int("promptTokenCount"), usage?.int("candidatesTokenCount"))
    }

    // ------------------------------------------------------------------ Anthropic Claude (Messages API)

    private fun claude(cfg: AiConfig, b64: String): AiResult {
        val model = cfg.model.trim()
        // repli côté serveur sur refus des garde-fous : modèles qui l'acceptent
        val fallbacks = model in CLAUDE_FALLBACK_MODELS
        val body = buildJsonObject {
            put("model", model)
            put("max_tokens", 16000)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "image")
                            putJsonObject("source") { put("type", "base64"); put("media_type", "image/jpeg"); put("data", b64) }
                        }
                        addJsonObject { put("type", "text"); put("text", PROMPT) }
                    }
                }
            }
            putJsonObject("output_config") {
                putJsonObject("format") { put("type", "json_schema"); put("schema", jsonSchema()) }
            }
            if (fallbacks) put("fallbacks", "default")
        }
        val headers = buildMap {
            put("x-api-key", cfg.apiKey.trim())
            put("anthropic-version", "2026-10-21")
            if (fallbacks) put("anthropic-beta", "server-side-fallback-2026-07-01")
        }
        val res = post("https://api.anthropic.com/v1/messages", body, headers)
        when (res.str("stop_reason")) {
            "refusal" -> throw AiPhotoException("Claude : refus (${res["stop_details"]?.jsonObject?.str("category") ?: "sans catégorie"})")
            "max_tokens" -> throw AiPhotoException("Claude : réponse tronquée")
        }
        val text = res["content"]?.jsonArray?.map { it.jsonObject }
            ?.filter { it.str("type") == "text" }?.mapNotNull { it.str("text") }?.joinToString("").orEmpty()
        val usage = res["usage"]?.jsonObject
        return parse(text, usage?.int("input_tokens"), usage?.int("output_tokens"))
    }

    // ------------------------------------------------------------------ OpenAI et API compatibles (/chat/completions)

    private fun openAi(cfg: AiConfig, b64: String, base: String, strictSchema: Boolean): AiResult {
        val body = buildJsonObject {
            put("model", cfg.model.trim())
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject { put("type", "text"); put("text", PROMPT) }
                        addJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") { put("url", "data:image/jpeg;base64,$b64") }
                        }
                    }
                }
            }
            // serveurs compatibles : le schéma strict n'est pas toujours accepté, la consigne demande déjà du JSON
            if (strictSchema) putJsonObject("response_format") {
                put("type", "json_schema")
                putJsonObject("json_schema") { put("name", "photo"); put("strict", true); put("schema", jsonSchema()) }
            }
        }
        val headers = if (cfg.apiKey.isBlank()) emptyMap() else mapOf("Authorization" to "Bearer ${cfg.apiKey.trim()}")
        val res = post("$base/chat/completions", body, headers)
        val choice = res["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: throw AiPhotoException("Réponse sans choix")
        val msg = choice["message"]?.jsonObject
        msg?.str("refusal")?.let { throw AiPhotoException("Refus du modèle : ${it.take(200)}") }
        if (choice.str("finish_reason") == "length") throw AiPhotoException("Réponse tronquée")
        val usage = res["usage"]?.jsonObject
        return parse(msg?.str("content").orEmpty(), usage?.int("prompt_tokens"), usage?.int("completion_tokens"))
    }

    // ------------------------------------------------------------------ commun

    private fun post(url: String, body: JsonObject, headers: Map<String, String>): JsonObject {
        val req = Request.Builder().url(url)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val detail = text.take(300)
            when {
                resp.isSuccessful -> return runCatching { json.parseToJsonElement(text).jsonObject }
                    .getOrElse { throw AiPhotoException("Réponse illisible : $detail") }
                resp.code == 401 || resp.code == 403 -> throw AiConfigException("Clé d'API refusée (HTTP ${resp.code}) : $detail")
                resp.code == 404 -> throw AiConfigException("Modèle ou URL introuvable (HTTP 404) : $detail")
                resp.code == 408 || resp.code == 409 || resp.code == 429 || resp.code >= 500 ->
                    throw AiTemporaryException("HTTP ${resp.code} : $detail")
                else -> throw AiPhotoException("Refusée (HTTP ${resp.code}) : $detail")
            }
        }
    }

    companion object {
        /** Modèles Claude qui acceptent le repli côté serveur (`fallbacks: "default"`). */
        private val CLAUDE_FALLBACK_MODELS = setOf(
            "claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5", "claude-fable-5-1", "claude-fable-5-2",
        )

        val PROMPT = "Décris cette photo en français pour un moteur de recherche de photos de famille. " +
            "Réponds uniquement par un objet JSON {\"description\", \"categorie\", \"tags\", \"texte\"}. " +
            "description : 1 à 2 phrases factuelles (sujet, lieu, moment, ambiance). " +
            "categorie : une seule parmi ${VISION_CATEGORIES.joinToString(", ") { "« $it »" }}. " +
            "tags : 5 à 12 mots-clés français en minuscules, au singulier, sans doublon " +
            "(objets, lieux, activités, couleurs dominantes, saison). " +
            "texte : texte lisible dans l'image, sinon chaîne vide. " +
            "N'invente rien, ne donne pas de noms de personnes."

        /** Schéma JSON (Claude, OpenAI) : objets fermés, tous les champs requis. */
        fun jsonSchema(): JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("description") { put("type", "string") }
                putJsonObject("categorie") {
                    put("type", "string")
                    putJsonArray("enum") { VISION_CATEGORIES.forEach { add(it) } }
                }
                putJsonObject("tags") { put("type", "array"); putJsonObject("items") { put("type", "string") } }
                putJsonObject("texte") { put("type", "string") }
            }
            putJsonArray("required") { listOf("description", "categorie", "tags", "texte").forEach { add(it) } }
            put("additionalProperties", false)
        }

        /** Schéma au format de Gemini (sous-ensemble OpenAPI). */
        private fun geminiSchema(): JsonObject = buildJsonObject {
            put("type", "OBJECT")
            putJsonObject("properties") {
                putJsonObject("description") { put("type", "STRING") }
                putJsonObject("categorie") {
                    put("type", "STRING")
                    putJsonArray("enum") { VISION_CATEGORIES.forEach { add(it) } }
                }
                putJsonObject("tags") { put("type", "ARRAY"); putJsonObject("items") { put("type", "STRING") } }
                putJsonObject("texte") { put("type", "STRING") }
            }
            putJsonArray("required") { listOf("description", "categorie", "tags", "texte").forEach { add(it) } }
        }

        /**
         * Lit la réponse du modèle : le premier objet JSON du texte (un modèle sans schéma peut l'entourer de
         * ```json … ``` ou d'une phrase). Champs bornés, catégorie hors liste → « autre ».
         */
        fun parse(text: String, inputTokens: Int? = null, outputTokens: Int? = null): AiResult {
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            if (start < 0 || end <= start) throw AiPhotoException("Pas de JSON dans la réponse : ${text.take(200)}")
            val obj = runCatching { Json.parseToJsonElement(text.substring(start, end + 1)).jsonObject }
                .getOrElse { throw AiPhotoException("JSON illisible : ${text.take(200)}") }
            val cat = obj.str("categorie")?.trim()?.lowercase()?.takeIf { it in VISION_CATEGORIES } ?: "autre"
            val tags = when (val t = obj["tags"]) {
                is JsonArray -> t.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                is JsonPrimitive -> t.contentOrNull?.split(',').orEmpty()
                else -> emptyList()
            }.map { it.trim().lowercase().take(40) }.filter { it.isNotEmpty() }.distinct().take(20)
            return AiResult(
                description = obj.str("description")?.trim()?.take(2000).orEmpty(),
                categorie = cat,
                tags = tags,
                texte = obj.str("texte")?.trim()?.take(2000).orEmpty(),
                inputTokens = inputTokens,
                outputTokens = outputTokens,
            )
        }

        private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
        private fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull
    }
}
