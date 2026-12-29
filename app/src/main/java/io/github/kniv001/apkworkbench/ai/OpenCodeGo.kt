package io.github.kniv001.apkworkbench.ai

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

private const val GO = "https://opencode.ai/inference/go"
private const val BASE = "$GO/openai/v1"
private const val MAX_RESPONSE = 2 * 1024 * 1024

internal enum class GoEndpoint(val url: String) {
    MODELS("$GO/v1/models"), USAGE("$GO/v1/usage"), CHAT("$BASE/chat/completions")
}

internal class GoDenied : IOException()
internal class GoRateLimited : IOException()
internal class GoUnavailable : IOException()

/** No configurable host, redirection, retry, balance endpoint or alternate provider. */
internal fun interface GoTransport {
    fun open(endpoint: GoEndpoint, key: String?, session: String?, body: String?): InputStream
}

internal object GoHttps : GoTransport {
    override fun open(endpoint: GoEndpoint, key: String?, session: String?, body: String?): InputStream {
        val conn = URL(endpoint.url).openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = 8000
            conn.readTimeout = 20000
            conn.setRequestProperty("User-Agent", "APK-Workbench/0.1.0")
            if (key != null) conn.setRequestProperty("Authorization", "Bearer $key")
            if (session != null) conn.setRequestProperty("x-opencode-session", session)
            if (body != null) {
                val bytes = body.toByteArray()
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Accept", "text/event-stream")
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            when (conn.responseCode) {
                200 -> Unit
                429 -> throw GoRateLimited()
                400, 401, 402, 403 -> throw GoDenied()
                else -> throw GoUnavailable()
            }
            return object : java.io.FilterInputStream(conn.inputStream) {
                override fun close() {
                    try { super.close() } finally { conn.disconnect() }
                }
            }
        } catch (e: Exception) {
            conn.disconnect()
            throw e
        }
    }
}

/** Bounded even for an untrusted Content-Length or an unterminated event. */
private fun InputStream.limited(): BufferedReader {
    val bounded = object : java.io.FilterInputStream(this) {
        var remaining = MAX_RESPONSE
        override fun read(bytes: ByteArray, off: Int, len: Int): Int {
            val read = super.read(bytes, off, minOf(len, remaining + 1))
            if (read > remaining) throw GoUnavailable()
            if (read > 0) remaining -= read
            return read
        }
    }
    return bounded.bufferedReader(Charsets.UTF_8)
}

internal data class GoModel(val name: String, val training: Boolean, val limitedRegions: Boolean = false)

internal object GoCatalog {
    private fun isZero(value: Any?): Boolean = value is Number && value.toDouble() == 0.0

    private fun free(row: JSONObject): Boolean {
        val prices = row.optJSONObject("cost")?.optJSONObject("text") ?: return false
        for (side in listOf("input", "output")) {
            val rate = prices.optJSONObject(side) ?: return false
            if (!isZero(rate.opt("price"))) return false
            if (rate.has("cache")) {
                val cache = rate.optJSONObject("cache") ?: return false
                if (cache.keys().asSequence().any { !isZero(cache.opt(it)) }) return false
            }
        }
        val endpoint = row.optJSONObject("api")?.optJSONObject("chat-completions")
        return row.optString("type") == "chat" &&
            endpoint?.optString("base_url") == BASE
    }

    fun candidates(transport: GoTransport, key: String? = null): List<GoModel> {
        val catalog = transport.open(GoEndpoint.MODELS, key, null, null).limited().use { JSONObject(it.readText()) }
        val rows = catalog.getJSONArray("data")
        val validId = Regex("[A-Za-z0-9._-]{1,100}")
        val seen = mutableSetOf<String>()
        return buildList {
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val id = row.opt("id") as? String ?: continue
                if (!seen.add(id)) throw GoDenied()
                if (!validId.matches(id) || !free(row)) continue
                val policy = row.optJSONObject("go") ?: continue
                val training = policy.opt("training") as? Boolean ?: continue
                add(GoModel(id, training, policy.optBoolean("limited_regions")))
            }
        }.sortedWith(compareBy(GoModel::training, GoModel::limitedRegions, GoModel::name))
    }

    fun check(transport: GoTransport, key: String, selected: GoModel, allowTraining: Boolean = false) {
        if (selected.training && !allowTraining) throw GoDenied()
        // Recheck the exact selection, including its policy, before every message.
        if (selected !in candidates(transport, key)) throw GoDenied()
        val usage = transport.open(GoEndpoint.USAGE, key, null, null).limited()
            .use { JSONObject(it.readText()).getJSONObject("usage") }
        if (listOf("rolling", "weekly", "monthly").any { usage.optJSONObject(it)?.optString("status") != "ok" }) {
            throw GoDenied()
        }
    }
}

/** One explicit question only. Project metadata, file data, tools and history never enter the payload. */
internal class GoReply(
    private val selected: GoModel,
    private val key: String,
    private val transport: GoTransport = GoHttps,
    private val allowTraining: Boolean = false,
    private val stillSelected: () -> Boolean = { true },
) {
    val name get() = selected.name

    fun stream(prompt: String, project: String, session: Long): Flow<String> = flow {
        require(GoAccount.validToken(key))
        GoCatalog.check(transport, key, selected, allowTraining)
        currentCoroutineContext().ensureActive()
        val conversation = UUID.nameUUIDFromBytes("apk-workbench/$project/$session".toByteArray()).toString()
        val payload = JSONObject().put("model", name).put("stream", true).put("max_tokens", 512)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
        if (!stillSelected()) throw GoDenied()
        transport.open(GoEndpoint.CHAT, key, conversation, payload.toString()).limited().use { input ->
            var any = false
            while (true) {
                currentCoroutineContext().ensureActive()
                val line = input.readLine() ?: throw GoUnavailable()
                if (!line.startsWith("data:")) continue
                val data = line.substring(5).trim()
                if (data == "[DONE]") {
                    if (!any) throw GoUnavailable()
                    break
                }
                val event = JSONObject(data)
                if (event.has("error")) throw GoUnavailable()
                val choices = event.getJSONArray("choices")
                if (choices.length() == 0) continue
                val choice = choices.getJSONObject(0)
                val delta = choice.optJSONObject("delta")
                if (delta?.has("tool_calls") == true || delta?.has("function_call") == true) throw GoDenied()
                val content = delta?.opt("content") as? String
                if (!content.isNullOrEmpty()) {
                    any = true
                    emit(content)
                }
                if (choice.optString("finish_reason") in listOf("length", "content_filter", "error")) {
                    throw GoUnavailable()
                }
            }
        }
    }
}
