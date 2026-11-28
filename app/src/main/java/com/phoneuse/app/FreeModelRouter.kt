package com.phoneuse.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object FreeModelRouter {
    const val AUTO_FREE_ID = "auto/free-router"

    private val json = Json { ignoreUnknownKeys = true }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    // Menyimpan daftar model gratis hasil auto-detect & waktu istirahat (cooldown) model yang limit
    @Volatile
    var cachedFreeModels: List<String> = emptyList()
        private set

    private val cooldownUntil = ConcurrentHashMap<String, Long>()

    /** Membersihkan API Key dari spasi/enter tersembunyi (penyebab umum gagal konek API custom). */
    fun sanitizeApiKey(rawKey: String): String =
        rawKey.replace("\r", "").replace("\n", "").trim()

    /** Menormalkan Base URL agar selalu valid dan diakhiri '/'. */
    fun normalizeBaseUrl(rawUrl: String): String {
        val clean = rawUrl.replace("\r", "").replace("\n", "").trim()
        if (clean.isEmpty()) return ""
        return if (clean.endsWith("/")) clean else "$clean/"
    }

    /** Deteksi apakah sebuah Model ID termasuk model gratis. */
    fun isFreeModelId(id: String): Boolean {
        val lower = id.lowercase()
        return lower == AUTO_FREE_ID ||
            lower.contains(":free") ||
            lower.contains("/free") ||
            lower.endsWith("-free") ||
            lower == "free"
    }

    /** Auto-detect daftar model langsung dari endpoint /models milik provider custom. */
    suspend fun detectModels(
        baseUrl: String,
        apiKey: String,
        freeOnly: Boolean = false,
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeBaseUrl(baseUrl)
            require(base.isNotEmpty()) { "Base URL kosong" }
            val endpoint = if (base.endsWith("models/")) base.removeSuffix("/") else "${base}models"
            val cleanKey = sanitizeApiKey(apiKey)

            val reqBuilder = Request.Builder().url(endpoint).get()
            if (cleanKey.isNotEmpty()) {
                reqBuilder.header("Authorization", "Bearer $cleanKey")
            }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    error("HTTP ${resp.code}: ${body.take(160)}")
                }

                val root = json.parseToJsonElement(body)
                val items = runCatching { root.jsonObject["data"]?.jsonArray }.getOrNull()
                    ?: runCatching { root.jsonArray }.getOrNull()
                    ?: emptyList()

                val allDetected = mutableListOf<String>()
                val freeDetected = mutableListOf<String>()

                for (el in items) {
                    val obj = runCatching { el.jsonObject }.getOrNull() ?: continue
                    val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (id.isEmpty()) continue

                    allDetected.add(id)

                    val pricing = runCatching { obj["pricing"]?.jsonObject }.getOrNull()
                    val promptPrice = pricing?.get("prompt")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                    val completionPrice = pricing?.get("completion")?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                    val isZeroPrice = promptPrice != null && completionPrice != null &&
                        promptPrice == 0.0 && completionPrice == 0.0

                    if (isFreeModelId(id) || isZeroPrice) {
                        freeDetected.add(id)
                    }
                }

                if (freeDetected.isNotEmpty()) {
                    cachedFreeModels = freeDetected.distinct()
                }

                val output = if (freeOnly) freeDetected else allDetected
                output.distinct()
            }
        }
    }

    /** Mengecek apakah error berasal dari kuota habis / rate limit. */
    fun isQuotaError(httpCode: Int? = null, message: String? = null): Boolean {
        if (httpCode in setOf(402, 429, 503)) return true
        val msg = message?.lowercase().orEmpty()
        return msg.contains("429") ||
            msg.contains("rate limit") ||
            msg.contains("quota") ||
            msg.contains("too many requests") ||
            msg.contains("insufficient") ||
            msg.contains("credit") ||
            msg.contains("exhausted") ||
            msg.contains("overloaded")
    }

    /** Menandai model sedang limit agar dilewati sementara selama 10 menit. */
    fun markExhausted(modelId: String, cooldownMs: Long = 10 * 60 * 1000L) {
        cooldownUntil[modelId] = System.currentTimeMillis() + cooldownMs
    }

    /** Memilih model gratis berikutnya yang tidak sedang cooldown. */
    fun pickNextFreeModel(candidates: List<String> = cachedFreeModels): String? {
        val pool = candidates.filter { it.isNotBlank() && it != AUTO_FREE_ID }.distinct()
        if (pool.isEmpty()) return null
        val now = System.currentTimeMillis()
        cooldownUntil.entries.removeIf { it.value <= now }

        val ready = pool.firstOrNull { (cooldownUntil[it] ?: 0L) <= now }
        if (ready != null) return ready

        // Jika semua sedang cooldown, pilih yang paling cepat selesai istirahat
        return pool.minByOrNull { cooldownUntil[it] ?: 0L }
    }

    /**
     * Pembungkus eksekusi API dengan Auto-Switch otomatis khusus mode Free Router.
     * Jika satu model terkena limit kuota, otomatis berpindah ke model gratis berikutnya.
     */
    suspend fun <T> executeWithAutoSwitch(
        selectedModel: String,
        fallbackPool: List<String> = cachedFreeModels,
        maxAttempts: Int = 5,
        call: suspend (activeModelId: String) -> T,
    ): T {
        val useRouter = selectedModel == AUTO_FREE_ID || isFreeModelId(selectedModel)
        if (!useRouter) return call(selectedModel)

        val pool = buildList {
            if (selectedModel != AUTO_FREE_ID && selectedModel.isNotBlank()) add(selectedModel)
            addAll(fallbackPool.filter { it != AUTO_FREE_ID && it.isNotBlank() })
        }.distinct()

        if (pool.isEmpty()) return call(selectedModel)

        val tried = mutableSetOf<String>()
        var lastError: Throwable? = null

        repeat(minOf(maxAttempts, pool.size)) {
            val remaining = pool.filterNot { it in tried }
            val current = pickNextFreeModel(remaining) ?: return@repeat
            tried.add(current)

            try {
                return call(current)
            } catch (e: Throwable) {
                lastError = e
                if (isQuotaError(message = e.message)) {
                    markExhausted(current)
                } else {
                    throw e
                }
            }
        }
        throw lastError ?: IllegalStateException("Semua model gratis sedang mencapai batas kuota.")
    }
}
