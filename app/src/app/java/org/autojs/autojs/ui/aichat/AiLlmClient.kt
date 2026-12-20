package org.autojs.autojs.ui.aichat

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

data class AgentToolSpec(
    val name: String,
    val description: String,
    val parametersSchema: JSONObject,
)

data class AgentToolCall(
    val id: String,
    val name: String,
    val arguments: JSONObject,
)

data class LlmTurnMessage(
    val role: String, // "user", "assistant", "tool_result"
    val text: String = "",
    val toolCalls: List<AgentToolCall> = emptyList(),
    val toolCallId: String = "",
    val toolName: String = "",
    val rawGeminiParts: JSONArray? = null,
)

data class LlmTurnResponse(
    val text: String,
    val thought: String,
    val toolCalls: List<AgentToolCall>,
    val rawGeminiParts: JSONArray? = null,
)

interface LlmStreamCallbacks {
    fun onThoughtDelta(delta: String) {}
    fun onTextDelta(delta: String) {}
    fun onToolCallDetected(toolName: String) {}
}

object AiLlmClient {

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    class AiApiException(
        val httpCode: Int,
        val retryable: Boolean,
        val userMessage: String,
    ) : IOException(userMessage)

    private fun parseFriendlyError(provider: String, code: Int, body: String): AiApiException {
        val retryable = code == 429 || code == 500 || code == 502 || code == 503 || code == 504
        val parsed = runCatching {
            val trimmed = body.trim()
            val root = if (trimmed.startsWith("[")) JSONArray(trimmed).getJSONObject(0) else JSONObject(trimmed)
            val errObj = root.optJSONObject("error")
            if (errObj != null) {
                val msg = errObj.optString("message").trim()
                val status = errObj.optString("status").ifBlank { errObj.optString("type") }.trim()
                if (msg.isNotBlank()) {
                    if (status.isNotBlank()) "$provider $code ($status): $msg" else "$provider $code: $msg"
                } else null
            } else null
        }.getOrNull()
        val finalMsg = parsed ?: "$provider HTTP $code: ${body.take(300).trim()}"
        return AiApiException(code, retryable, finalMsg)
    }

    fun fetchModels(provider: AiProvider, apiKey: String, baseUrl: String): List<String> {
        val cleanBase = baseUrl.trim().trimEnd('/').ifEmpty { provider.defaultBaseUrl }
        val reqBuilder = Request.Builder()
        when (provider) {
            AiProvider.GEMINI -> reqBuilder.url("$cleanBase/models?key=$apiKey&pageSize=100")
            AiProvider.CLAUDE -> reqBuilder.url("$cleanBase/models?limit=100")
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
            AiProvider.OPENAI -> reqBuilder.url("$cleanBase/models")
                .header("Authorization", "Bearer $apiKey")
        }
        httpClient.newCall(reqBuilder.get().build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw parseFriendlyError(provider.displayName, resp.code, body)
            val root = JSONObject(body)
            return when (provider) {
                AiProvider.GEMINI -> {
                    val arr = root.optJSONArray("models") ?: JSONArray()
                    buildList {
                        for (i in 0 until arr.length()) {
                            val m = arr.getJSONObject(i)
                            val methods = m.optJSONArray("supportedGenerationMethods")
                            var canGen = methods == null
                            if (methods != null) {
                                for (k in 0 until methods.length()) {
                                    if (methods.optString(k) == "generateContent") canGen = true
                                }
                            }
                            if (canGen) {
                                val id = m.optString("name").removePrefix("models/")
                                if (id.isNotBlank()) add(id)
                            }
                        }
                    }.distinct().sorted()
                }
                AiProvider.CLAUDE, AiProvider.OPENAI -> {
                    val arr = root.optJSONArray("data") ?: JSONArray()
                    buildList {
                        for (i in 0 until arr.length()) {
                            val id = arr.getJSONObject(i).optString("id")
                            if (id.isNotBlank()) add(id)
                        }
                    }.distinct().sorted()
                }
            }
        }
    }

    fun chatWithTools(
        config: AiRuntimeConfig,
        systemPrompt: String,
        messages: List<LlmTurnMessage>,
        tools: List<AgentToolSpec>,
        callbacks: LlmStreamCallbacks = object : LlmStreamCallbacks {},
        isCancelled: () -> Boolean = { false },
        onRetryWait: (attempt: Int, maxAttempts: Int, waitSec: Int, reason: String) -> Unit = { _, _, _, _ -> },
    ): LlmTurnResponse {
        if (config.apiKey.isBlank()) {
            throw IOException("API key is empty. Open AI API Settings and configure ${config.provider.displayName}.")
        }
        val maxAttempts = 4
        val backoffSecs = intArrayOf(2, 5, 10)
        var lastError: Exception? = null
        for (attempt in 1..maxAttempts) {
            if (isCancelled()) throw IOException("Stopped by user.")
            try {
                return when (config.provider) {
                    AiProvider.GEMINI -> callGeminiStream(config, systemPrompt, messages, tools, callbacks, isCancelled)
                    AiProvider.CLAUDE -> callClaudeStream(config, systemPrompt, messages, tools, callbacks, isCancelled)
                    AiProvider.OPENAI -> callOpenAiStream(config, systemPrompt, messages, tools, callbacks, isCancelled)
                }
            } catch (e: AiApiException) {
                lastError = e
                if (!e.retryable || attempt >= maxAttempts) throw e
                val waitSec = backoffSecs[(attempt - 1).coerceAtMost(backoffSecs.lastIndex)]
                onRetryWait(attempt, maxAttempts - 1, waitSec, "HTTP ${e.httpCode}")
                for (tick in 0 until waitSec * 4) {
                    if (isCancelled()) throw IOException("Stopped by user.")
                    Thread.sleep(250)
                }
            } catch (e: IOException) {
                if (e.message == "Stopped by user.") throw e
                lastError = e
                if (attempt >= maxAttempts) throw e
                val waitSec = backoffSecs[(attempt - 1).coerceAtMost(backoffSecs.lastIndex)]
                onRetryWait(attempt, maxAttempts - 1, waitSec, e.javaClass.simpleName)
                for (tick in 0 until waitSec * 4) {
                    if (isCancelled()) throw IOException("Stopped by user.")
                    Thread.sleep(250)
                }
            }
        }
        throw lastError ?: IOException("Request failed after retries.")
    }

    private fun buildGeminiPayload(
        systemPrompt: String,
        messages: List<LlmTurnMessage>,
        tools: List<AgentToolSpec>,
        includeThoughts: Boolean,
    ): JSONObject {
        val contents = JSONArray()
        var i = 0
        while (i < messages.size) {
            val m = messages[i]
            when (m.role) {
                "user" -> {
                    contents.put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", m.text)))
                    )
                    i++
                }
                "assistant" -> {
                    val parts = if (m.rawGeminiParts != null && m.rawGeminiParts.length() > 0) {
                        m.rawGeminiParts
                    } else {
                        JSONArray().apply {
                            if (m.text.isNotBlank()) put(JSONObject().put("text", m.text))
                            for (tc in m.toolCalls) {
                                put(
                                    JSONObject().put(
                                        "functionCall",
                                        JSONObject().put("name", tc.name).put("args", tc.arguments)
                                    )
                                )
                            }
                        }
                    }
                    contents.put(JSONObject().put("role", "model").put("parts", parts))
                    i++
                }
                "tool_result" -> {
                    val parts = JSONArray()
                    while (i < messages.size && messages[i].role == "tool_result") {
                        val tr = messages[i]
                        parts.put(
                            JSONObject().put(
                                "functionResponse",
                                JSONObject()
                                    .put("name", tr.toolName)
                                    .put("response", JSONObject().put("result", tr.text))
                            )
                        )
                        i++
                    }
                    contents.put(JSONObject().put("role", "user").put("parts", parts))
                }
                else -> i++
            }
        }

        val decls = JSONArray()
        for (t in tools) {
            decls.put(
                JSONObject()
                    .put("name", t.name)
                    .put("description", t.description)
                    .put("parameters", t.parametersSchema)
            )
        }

        val payload = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("contents", contents)
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))

        if (includeThoughts) {
            payload.put(
                "generationConfig",
                JSONObject().put("thinkingConfig", JSONObject().put("includeThoughts", true))
            )
        }
        return payload
    }

    private fun callGeminiStream(
        config: AiRuntimeConfig,
        systemPrompt: String,
        messages: List<LlmTurnMessage>,
        tools: List<AgentToolSpec>,
        callbacks: LlmStreamCallbacks,
        isCancelled: () -> Boolean,
    ): LlmTurnResponse {
        val url = "${config.baseUrl}/models/${config.model}:streamGenerateContent?alt=sse&key=${config.apiKey}"
        var payload = buildGeminiPayload(systemPrompt, messages, tools, includeThoughts = true)

        fun executeOnce(bodyObj: JSONObject): LlmTurnResponse {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "text/event-stream")
                .post(bodyObj.toString().toRequestBody(jsonMediaType))
                .build()
            val call = httpClient.newCall(req)
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody = resp.body?.string().orEmpty()
                    throw parseFriendlyError("Gemini", resp.code, errBody)
                }
                val stream = resp.body?.byteStream() ?: throw IOException("Empty Gemini stream")
                val textSb = StringBuilder()
                val thoughtSb = StringBuilder()
                val calls = mutableListOf<AgentToolCall>()
                val rawParts = JSONArray()

                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        if (isCancelled()) {
                            call.cancel()
                            throw IOException("Stopped by user.")
                        }
                        val l = line!!.trim()
                        if (!l.startsWith("data:")) continue
                        val data = l.removePrefix("data:").trim()
                        if (data.isEmpty() || data == "[DONE]") continue
                        val chunk = runCatching { JSONObject(data) }.getOrNull() ?: continue
                        val cand = chunk.optJSONArray("candidates")?.optJSONObject(0) ?: continue
                        val parts = cand.optJSONObject("content")?.optJSONArray("parts") ?: continue
                        for (idx in 0 until parts.length()) {
                            val p = parts.getJSONObject(idx)
                            val isThought = p.optBoolean("thought", false)
                            if (p.has("text")) {
                                val t = p.optString("text", "")
                                if (t.isNotEmpty()) {
                                    if (isThought) {
                                        thoughtSb.append(t)
                                        callbacks.onThoughtDelta(t)
                                    } else {
                                        textSb.append(t)
                                        callbacks.onTextDelta(t)
                                    }
                                }
                            }
                            val fc = p.optJSONObject("functionCall")
                            if (fc != null) {
                                rawParts.put(p)
                                val name = fc.optString("name")
                                callbacks.onToolCallDetected(name)
                                calls.add(
                                    AgentToolCall(
                                        id = "gemini_${System.nanoTime()}_${calls.size}",
                                        name = name,
                                        arguments = fc.optJSONObject("args") ?: JSONObject(),
                                    )
                                )
                            } else if (p.has("thoughtSignature")) {
                                rawParts.put(p)
                            }
                        }
                    }
                }
                val finalRawParts = JSONArray().apply {
                    if (textSb.isNotEmpty()) put(JSONObject().put("text", textSb.toString()))
                    for (k in 0 until rawParts.length()) put(rawParts.get(k))
                }
                return LlmTurnResponse(textSb.toString().trim(), thoughtSb.toString().trim(), calls, finalRawParts)
            }
        }

        return try {
            executeOnce(payload)
        } catch (e: AiApiException) {
            // Fallback cleanly if a specific Gemini model rejects thinkingConfig (HTTP 400)
            if (e.httpCode == 400 && e.userMessage.contains("thinking", ignoreCase = true)) {
                payload = buildGeminiPayload(systemPrompt, messages, tools, includeThoughts = false)
                executeOnce(payload)
            } else {
                throw e
            }
        }
    }

    private fun callClaudeStream(
        config: AiRuntimeConfig,
        systemPrompt: String,
        messages: List<LlmTurnMessage>,
        tools: List<AgentToolSpec>,
        callbacks: LlmStreamCallbacks,
        isCancelled: () -> Boolean,
    ): LlmTurnResponse {
        val msgArr = JSONArray()
        var i = 0
        while (i < messages.size) {
            val m = messages[i]
            when (m.role) {
                "user" -> { msgArr.put(JSONObject().put("role", "user").put("content", m.text)); i++ }
                "assistant" -> {
                    val blocks = JSONArray()
                    if (m.text.isNotBlank()) blocks.put(JSONObject().put("type", "text").put("text", m.text))
                    for (tc in m.toolCalls) {
                        blocks.put(
                            JSONObject()
                                .put("type", "tool_use")
                                .put("id", tc.id)
                                .put("name", tc.name)
                                .put("input", tc.arguments)
                        )
                    }
                    msgArr.put(JSONObject().put("role", "assistant").put("content", blocks))
                    i++
                }
                "tool_result" -> {
                    val blocks = JSONArray()
                    while (i < messages.size && messages[i].role == "tool_result") {
                        val tr = messages[i]
                        blocks.put(
                            JSONObject()
                                .put("type", "tool_result")
                                .put("tool_use_id", tr.toolCallId)
                                .put("content", tr.text)
                        )
                        i++
                    }
                    msgArr.put(JSONObject().put("role", "user").put("content", blocks))
                }
                else -> i++
            }
        }

        val toolArr = JSONArray()
        for (t in tools) {
            toolArr.put(
                JSONObject()
                    .put("name", t.name)
                    .put("description", t.description)
                    .put("input_schema", t.parametersSchema)
            )
        }

        val payload = JSONObject()
            .put("model", config.model)
            .put("max_tokens", 8192)
            .put("stream", true)
            .put("system", systemPrompt)
            .put("messages", msgArr)
            .put("tools", toolArr)

        val req = Request.Builder()
            .url("${config.baseUrl}/messages")
            .header("x-api-key", config.apiKey)
            .header("anthropic-version", "2023-06-01")
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        val call = httpClient.newCall(req)
        call.execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string().orEmpty()
                throw parseFriendlyError("Claude", resp.code, errBody)
            }
            val stream = resp.body?.byteStream() ?: throw IOException("Empty Claude stream")
            val textSb = StringBuilder()
            val thoughtSb = StringBuilder()
            val calls = mutableListOf<AgentToolCall>()
            var curToolId = ""
            var curToolName = ""
            val curToolJson = StringBuilder()

            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { br ->
                var line: String?
                while (br.readLine().also { line = it } != null) {
                    if (isCancelled()) {
                        call.cancel()
                        throw IOException("Stopped by user.")
                    }
                    val l = line!!.trim()
                    if (!l.startsWith("data:")) continue
                    val data = l.removePrefix("data:").trim()
                    if (data.isEmpty() || data == "[DONE]") continue
                    val ev = runCatching { JSONObject(data) }.getOrNull() ?: continue
                    when (ev.optString("type")) {
                        "content_block_start" -> {
                            val cb = ev.optJSONObject("content_block") ?: continue
                            if (cb.optString("type") == "tool_use") {
                                curToolId = cb.optString("id")
                                curToolName = cb.optString("name")
                                curToolJson.setLength(0)
                                callbacks.onToolCallDetected(curToolName)
                            }
                        }
                        "content_block_delta" -> {
                            val delta = ev.optJSONObject("delta") ?: continue
                            when (delta.optString("type")) {
                                "text_delta" -> {
                                    val t = delta.optString("text", "")
                                    if (t.isNotEmpty()) { textSb.append(t); callbacks.onTextDelta(t) }
                                }
                                "thinking_delta" -> {
                                    val th = delta.optString("thinking", "")
                                    if (th.isNotEmpty()) { thoughtSb.append(th); callbacks.onThoughtDelta(th) }
                                }
                                "input_json_delta" -> {
                                    curToolJson.append(delta.optString("partial_json", ""))
                                }
                            }
                        }
                        "content_block_stop" -> {
                            if (curToolName.isNotEmpty()) {
                                val args = runCatching { JSONObject(curToolJson.toString().ifBlank { "{}" }) }.getOrElse { JSONObject() }
                                calls.add(AgentToolCall(curToolId, curToolName, args))
                                curToolId = ""
                                curToolName = ""
                                curToolJson.setLength(0)
                            }
                        }
                    }
                }
            }
            return LlmTurnResponse(textSb.toString().trim(), thoughtSb.toString().trim(), calls)
        }
    }

    private fun callOpenAiStream(
        config: AiRuntimeConfig,
        systemPrompt: String,
        messages: List<LlmTurnMessage>,
        tools: List<AgentToolSpec>,
        callbacks: LlmStreamCallbacks,
        isCancelled: () -> Boolean,
    ): LlmTurnResponse {
        val msgArr = JSONArray()
        msgArr.put(JSONObject().put("role", "system").put("content", systemPrompt))
        for (m in messages) {
            when (m.role) {
                "user" -> msgArr.put(JSONObject().put("role", "user").put("content", m.text))
                "assistant" -> {
                    val obj = JSONObject().put("role", "assistant")
                    if (m.text.isNotBlank()) obj.put("content", m.text) else obj.put("content", JSONObject.NULL)
                    if (m.toolCalls.isNotEmpty()) {
                        val tcs = JSONArray()
                        for (tc in m.toolCalls) {
                            tcs.put(
                                JSONObject()
                                    .put("id", tc.id)
                                    .put("type", "function")
                                    .put(
                                        "function",
                                        JSONObject()
                                            .put("name", tc.name)
                                            .put("arguments", tc.arguments.toString())
                                    )
                            )
                        }
                        obj.put("tool_calls", tcs)
                    }
                    msgArr.put(obj)
                }
                "tool_result" -> {
                    msgArr.put(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", m.toolCallId)
                            .put("content", m.text)
                    )
                }
            }
        }

        val toolArr = JSONArray()
        for (t in tools) {
            toolArr.put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", t.name)
                            .put("description", t.description)
                            .put("parameters", t.parametersSchema)
                    )
            )
        }

        val payload = JSONObject()
            .put("model", config.model)
            .put("stream", true)
            .put("messages", msgArr)
            .put("tools", toolArr)

        val req = Request.Builder()
            .url("${config.baseUrl}/chat/completions")
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        val call = httpClient.newCall(req)
        call.execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string().orEmpty()
                throw parseFriendlyError("OpenAI", resp.code, errBody)
            }
            val stream = resp.body?.byteStream() ?: throw IOException("Empty OpenAI stream")
            val textSb = StringBuilder()
            val thoughtSb = StringBuilder()
            val tcIds = LinkedHashMap<Int, String>()
            val tcNames = LinkedHashMap<Int, String>()
            val tcArgs = LinkedHashMap<Int, StringBuilder>()

            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { br ->
                var line: String?
                while (br.readLine().also { line = it } != null) {
                    if (isCancelled()) {
                        call.cancel()
                        throw IOException("Stopped by user.")
                    }
                    val l = line!!.trim()
                    if (!l.startsWith("data:")) continue
                    val data = l.removePrefix("data:").trim()
                    if (data.isEmpty() || data == "[DONE]") continue
                    val ev = runCatching { JSONObject(data) }.getOrNull() ?: continue
                    val delta = ev.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta") ?: continue

                    val r = delta.optString("reasoning_content", "").let { if (it == "null") "" else it }
                    if (r.isNotEmpty()) { thoughtSb.append(r); callbacks.onThoughtDelta(r) }

                    val c = delta.optString("content", "").let { if (it == "null") "" else it }
                    if (c.isNotEmpty()) { textSb.append(c); callbacks.onTextDelta(c) }

                    val tcs = delta.optJSONArray("tool_calls")
                    if (tcs != null) {
                        for (k in 0 until tcs.length()) {
                            val tc = tcs.getJSONObject(k)
                            val idx = tc.optInt("index", k)
                            val id = tc.optString("id", "")
                            if (id.isNotEmpty()) tcIds[idx] = id
                            val fn = tc.optJSONObject("function")
                            if (fn != null) {
                                val nm = fn.optString("name", "")
                                if (nm.isNotEmpty() && !tcNames.containsKey(idx)) {
                                    tcNames[idx] = nm
                                    callbacks.onToolCallDetected(nm)
                                }
                                val argChunk = fn.optString("arguments", "")
                                if (argChunk.isNotEmpty()) {
                                    tcArgs.getOrPut(idx) { StringBuilder() }.append(argChunk)
                                }
                            }
                        }
                    }
                }
            }

            val calls = tcNames.keys.sorted().map { idx ->
                val raw = tcArgs[idx]?.toString().orEmpty().ifBlank { "{}" }
                AgentToolCall(
                    id = tcIds[idx] ?: "openai_$idx",
                    name = tcNames[idx].orEmpty(),
                    arguments = runCatching { JSONObject(raw) }.getOrElse { JSONObject() },
                )
            }
            return LlmTurnResponse(textSb.toString().trim(), thoughtSb.toString().trim(), calls)
        }
    }
}
