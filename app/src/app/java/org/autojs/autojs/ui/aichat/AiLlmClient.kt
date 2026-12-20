package org.autojs.autojs.ui.aichat

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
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
    val toolCalls: List<AgentToolCall>,
    val rawGeminiParts: JSONArray? = null,
)

object AiLlmClient {

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    fun fetchModels(provider: AiProvider, apiKey: String, baseUrl: String): List<String> {
        val cleanBase = baseUrl.trim().trimEnd('/').ifEmpty { provider.defaultBaseUrl }
        val reqBuilder = Request.Builder()
        when (provider) {
            AiProvider.GEMINI -> {
                reqBuilder.url("$cleanBase/models?key=$apiKey&pageSize=100")
            }
            AiProvider.CLAUDE -> {
                reqBuilder.url("$cleanBase/models?limit=100")
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", "2023-06-01")
            }
            AiProvider.OPENAI -> {
                reqBuilder.url("$cleanBase/models")
                    .header("Authorization", "Bearer $apiKey")
            }
        }
        httpClient.newCall(reqBuilder.get().build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code}: ${body.take(400)}")
            }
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

    class AiApiException(
        val httpCode: Int,
        val retryable: Boolean,
        val userMessage: String,
    ) : IOException(userMessage)

    private fun parseFriendlyError(provider: String, code: Int, body: String): AiApiException {
        val retryable = code == 429 || code == 500 || code == 502 || code == 503 || code == 504
        val parsed = runCatching {
            val root = JSONObject(body)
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

    fun chatWithTools(
        config: AiRuntimeConfig,
        systemPrompt: String,
        messages: List<LlmTurnMessage>,
        tools: List<AgentToolSpec>,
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
                    AiProvider.GEMINI -> callGemini(config, systemPrompt, messages, tools)
                    AiProvider.CLAUDE -> callClaude(config, systemPrompt, messages, tools)
                    AiProvider.OPENAI -> callOpenAi(config, systemPrompt, messages, tools)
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

    private fun callGemini(
        config: AiRuntimeConfig,
        systemPrompt: String,
        messages: List<LlmTurnMessage>,
        tools: List<AgentToolSpec>,
    ): LlmTurnResponse {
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

        val url = "${config.baseUrl}/models/${config.model}:generateContent?key=${config.apiKey}"
        val req = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw parseFriendlyError("Gemini", resp.code, body)
            val root = JSONObject(body)
            val candidates = root.optJSONArray("candidates")
                ?: throw IOException("Gemini returned no candidates: ${body.take(400)}")
            val content = candidates.getJSONObject(0).optJSONObject("content")
                ?: throw IOException("Gemini candidate missing content")
            val parts = content.optJSONArray("parts") ?: JSONArray()
            val textSb = StringBuilder()
            val calls = mutableListOf<AgentToolCall>()
            for (idx in 0 until parts.length()) {
                val p = parts.getJSONObject(idx)
                if (p.has("text") && !p.optBoolean("thought", false)) {
                    textSb.append(p.optString("text"))
                }
                val fc = p.optJSONObject("functionCall")
                if (fc != null) {
                    calls.add(
                        AgentToolCall(
                            id = "gemini_${System.nanoTime()}_$idx",
                            name = fc.optString("name"),
                            arguments = fc.optJSONObject("args") ?: JSONObject(),
                        )
                    )
                }
            }
            return LlmTurnResponse(textSb.toString().trim(), calls, parts)
        }
    }

    private fun callClaude(
        config: AiRuntimeConfig,
        systemPrompt: String,
        messages: List<LlmTurnMessage>,
        tools: List<AgentToolSpec>,
    ): LlmTurnResponse {
        val msgArr = JSONArray()
        var i = 0
        while (i < messages.size) {
            val m = messages[i]
            when (m.role) {
                "user" -> {
                    msgArr.put(JSONObject().put("role", "user").put("content", m.text))
                    i++
                }
                "assistant" -> {
                    val blocks = JSONArray()
                    if (m.text.isNotBlank()) {
                        blocks.put(JSONObject().put("type", "text").put("text", m.text))
                    }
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
            .put("system", systemPrompt)
            .put("messages", msgArr)
            .put("tools", toolArr)

        val req = Request.Builder()
            .url("${config.baseUrl}/messages")
            .header("x-api-key", config.apiKey)
            .header("anthropic-version", "2023-06-01")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw parseFriendlyError("Claude", resp.code, body)
            val root = JSONObject(body)
            val content = root.optJSONArray("content") ?: JSONArray()
            val textSb = StringBuilder()
            val calls = mutableListOf<AgentToolCall>()
            for (idx in 0 until content.length()) {
                val block = content.getJSONObject(idx)
                when (block.optString("type")) {
                    "text" -> textSb.append(block.optString("text"))
                    "tool_use" -> {
                        calls.add(
                            AgentToolCall(
                                id = block.optString("id"),
                                name = block.optString("name"),
                                arguments = block.optJSONObject("input") ?: JSONObject(),
                            )
                        )
                    }
                }
            }
            return LlmTurnResponse(textSb.toString().trim(), calls)
        }
    }

    private fun callOpenAi(
        config: AiRuntimeConfig,
        systemPrompt: String,
        messages: List<LlmTurnMessage>,
        tools: List<AgentToolSpec>,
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
            .put("messages", msgArr)
            .put("tools", toolArr)

        val req = Request.Builder()
            .url("${config.baseUrl}/chat/completions")
            .header("Authorization", "Bearer ${config.apiKey}")
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw parseFriendlyError("OpenAI", resp.code, body)
            val root = JSONObject(body)
            val choices = root.optJSONArray("choices")
                ?: throw IOException("OpenAI returned no choices: ${body.take(400)}")
            val msg = choices.getJSONObject(0).getJSONObject("message")
            val text = msg.optString("content", "").let { if (it == "null") "" else it }
            val calls = mutableListOf<AgentToolCall>()
            val tcs = msg.optJSONArray("tool_calls")
            if (tcs != null) {
                for (idx in 0 until tcs.length()) {
                    val tc = tcs.getJSONObject(idx)
                    val fn = tc.getJSONObject("function")
                    val argsRaw = fn.optString("arguments", "{}")
                    val argsJson = runCatching { JSONObject(argsRaw) }.getOrElse { JSONObject() }
                    calls.add(
                        AgentToolCall(
                            id = tc.optString("id"),
                            name = fn.optString("name"),
                            arguments = argsJson,
                        )
                    )
                }
            }
            return LlmTurnResponse(text.trim(), calls)
        }
    }
}
