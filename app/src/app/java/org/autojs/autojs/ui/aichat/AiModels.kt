package org.autojs.autojs.ui.aichat

import android.content.Context
import org.autojs.autojs.util.WorkingDirectoryUtils
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class AiChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: String, // "user", "assistant", "tool"
    val content: String,
    val toolName: String = "",
    val timestamp: Long = System.currentTimeMillis(),
)

data class AiChatSession(
    val id: String = UUID.randomUUID().toString(),
    val scriptName: String,
    val scriptPath: String,
    val createdAt: Long = System.currentTimeMillis(),
    var updatedAt: Long = System.currentTimeMillis(),
    val messages: MutableList<AiChatMessage> = mutableListOf(),
)

object AiSessionStore {

    private const val FILE_NAME = "autojs6_x_ai_sessions.json"

    private fun storeFile(context: Context): File = File(context.applicationContext.filesDir, FILE_NAME)

    fun sanitizeScriptName(raw: String): String {
        val cleaned = raw.trim()
            .removeSuffix(".js")
            .replace(Regex("[/\\:*?\"<>|\r\n]+"), "_")
            .trim()
        return cleaned.ifEmpty { "automation_${System.currentTimeMillis() % 10000}" }
    }

    fun createSession(context: Context, rawName: String): AiChatSession {
        val safeName = sanitizeScriptName(rawName)
        val dir = File(WorkingDirectoryUtils.path)
        if (!dir.exists()) dir.mkdirs()
        val scriptFile = File(dir, "$safeName.js")
        if (!scriptFile.exists()) {
            runCatching {
                scriptFile.writeText("// AutoJs6 X AI Automation: $safeName\n", Charsets.UTF_8)
            }
        }
        val session = AiChatSession(
            scriptName = safeName,
            scriptPath = scriptFile.absolutePath,
        )
        val all = loadAll(context).toMutableList()
        all.add(0, session)
        saveAll(context, all)
        return session
    }

    @Synchronized
    fun loadAll(context: Context): List<AiChatSession> {
        val file = storeFile(context)
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val msgs = mutableListOf<AiChatMessage>()
                    val mArr = obj.optJSONArray("messages") ?: JSONArray()
                    for (j in 0 until mArr.length()) {
                        val m = mArr.getJSONObject(j)
                        msgs.add(
                            AiChatMessage(
                                id = m.optString("id", UUID.randomUUID().toString()),
                                role = m.optString("role", "assistant"),
                                content = m.optString("content", ""),
                                toolName = m.optString("toolName", ""),
                                timestamp = m.optLong("timestamp", System.currentTimeMillis()),
                            )
                        )
                    }
                    add(
                        AiChatSession(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            scriptName = obj.optString("scriptName", "Untitled"),
                            scriptPath = obj.optString("scriptPath", ""),
                            createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                            updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                            messages = msgs,
                        )
                    )
                }
            }.sortedByDescending { it.updatedAt }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun getById(context: Context, id: String): AiChatSession? =
        loadAll(context).firstOrNull { it.id == id }

    @Synchronized
    fun upsert(context: Context, session: AiChatSession) {
        session.updatedAt = System.currentTimeMillis()
        val all = loadAll(context).toMutableList()
        val idx = all.indexOfFirst { it.id == session.id }
        if (idx >= 0) all[idx] = session else all.add(0, session)
        saveAll(context, all)
    }

    @Synchronized
    fun delete(context: Context, sessionId: String) {
        val all = loadAll(context).filterNot { it.id == sessionId }
        saveAll(context, all)
    }

    @Synchronized
    private fun saveAll(context: Context, sessions: List<AiChatSession>) {
        val arr = JSONArray()
        for (s in sessions) {
            val obj = JSONObject()
                .put("id", s.id)
                .put("scriptName", s.scriptName)
                .put("scriptPath", s.scriptPath)
                .put("createdAt", s.createdAt)
                .put("updatedAt", s.updatedAt)
            val mArr = JSONArray()
            for (m in s.messages) {
                mArr.put(
                    JSONObject()
                        .put("id", m.id)
                        .put("role", m.role)
                        .put("content", m.content)
                        .put("toolName", m.toolName)
                        .put("timestamp", m.timestamp)
                )
            }
            obj.put("messages", mArr)
            arr.put(obj)
        }
        storeFile(context).writeText(arr.toString(), Charsets.UTF_8)
    }
}
