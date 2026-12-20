package org.autojs.autojs.ui.aichat

import android.content.Context
import org.autojs.autojs.AutoJs
import org.autojs.autojs.execution.ExecutionConfig
import org.autojs.autojs.execution.ScriptExecution
import org.autojs.autojs.execution.ScriptExecutionTask
import org.autojs.autojs.execution.SimpleScriptExecutionListener
import org.autojs.autojs.script.JavaScriptFileSource
import org.autojs.autojs.util.WorkingDirectoryUtils
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

interface AiAgentLiveListener {
    fun onStatus(status: String)
    fun onThoughtStart()
    fun onThoughtDelta(fullThought: String, elapsedSec: Int)
    fun onThoughtFinish(fullThought: String, elapsedSec: Int)
    fun onAssistantDelta(fullText: String)
    fun onAssistantFinish(fullText: String)
    fun onToolStart(toolName: String, actionLabel: String): String
    fun onToolUpdate(toolMessageId: String, toolName: String, liveBody: String)
    fun onToolFinish(toolMessageId: String, toolName: String, finalBody: String)
}

class AiAgentRunner(
    private val context: Context,
    private val session: AiChatSession,
    private val listener: AiAgentLiveListener,
) {

    private val cancelled = AtomicBoolean(false)

    @Volatile
    private var activeExecution: ScriptExecution? = null

    fun cancel() {
        cancelled.set(true)
        runCatching { activeExecution?.engine?.forceStop() }
    }

    private fun buildTools(): List<AgentToolSpec> = listOf(
        AgentToolSpec(
            name = "read_script",
            description = "Read the current JavaScript code of this chat's bound automation script.",
            parametersSchema = JSONObject().put("type", "object").put("properties", JSONObject()),
        ),
        AgentToolSpec(
            name = "write_script",
            description = "Write or replace the JavaScript code of ONLY this chat's bound automation script.",
            parametersSchema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "code",
                        JSONObject().put("type", "string").put("description", "Full AutoJs6 JavaScript code for this script.")
                    )
                )
                .put("required", JSONArray().put("code")),
        ),
        AgentToolSpec(
            name = "run_script",
            description = "Execute this chat's bound script in AutoJs6 and return console output, return value, exceptions, and post-run foreground state.",
            parametersSchema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "timeout_sec",
                        JSONObject().put("type", "integer").put("description", "Max seconds to wait for script completion (default 35).")
                    )
                ),
        ),
        AgentToolSpec(
            name = "stop_script",
            description = "Force-stop the currently running execution of this script if still active.",
            parametersSchema = JSONObject().put("type", "object").put("properties", JSONObject()),
        ),
        AgentToolSpec(
            name = "get_ui_tree",
            description = "Inspect the live Android UI hierarchy on screen (package, view IDs, texts, descriptions, clickable flags, bounds, and center coordinates).",
            parametersSchema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "max_nodes",
                        JSONObject().put("type", "integer").put("description", "Max UI nodes to include (default 150).")
                    )
                ),
        ),
        AgentToolSpec(
            name = "list_installed_apps",
            description = "Search installed Android apps on this phone by name or package substring to get exact package names (e.g. '1dm', 'chrome', 'youtube').",
            parametersSchema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "query",
                        JSONObject().put("type", "string").put("description", "Optional filter query; empty returns top launchable apps.")
                    )
                ),
        ),
        AgentToolSpec(
            name = "run_shell",
            description = "Execute any shell command on the phone (with root via su -c when rooted, or normal sh). Useful for am start, dumpsys, input tap/swipe/text, settings, or diagnostics.",
            parametersSchema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("command", JSONObject().put("type", "string").put("description", "Shell command to execute."))
                        .put("root", JSONObject().put("type", "boolean").put("description", "Run via su -c if device is rooted (default true)."))
                )
                .put("required", JSONArray().put("command")),
        ),
        AgentToolSpec(
            name = "get_device_info",
            description = "Refresh device telemetry: root status, Shizuku, Accessibility, screen resolution, DPI, Android version, and current foreground app.",
            parametersSchema = JSONObject().put("type", "object").put("properties", JSONObject()),
        ),
    )

    private fun buildSystemPrompt(): String {
        val deviceJson = DeviceInspector.getDeviceInfoJson(context).toString(2)
        val currentCode = runCatching {
            val f = File(session.scriptPath)
            if (f.exists()) f.readText(Charsets.UTF_8) else ""
        }.getOrDefault("")

        return buildString {
            appendLine("You are AutoJs6 X's autonomous Android automation engineer.")
            appendLine("You are strictly bound to ONE automation script for this chat:")
            appendLine("- Script Name: ${session.scriptName}")
            appendLine("- Script Path: ${session.scriptPath}")
            appendLine("NEVER modify or target any other script file. Only read, write, and run this bound script.")
            appendLine()
            appendLine("LIVE DEVICE TELEMETRY (auto-detected):")
            appendLine(deviceJson)
            appendLine()
            appendLine("CURRENT SCRIPT CONTENT:")
            appendLine("```javascript")
            appendLine(currentCode.take(12000))
            appendLine("```")
            appendLine()
            appendLine("HOW TO WORK:")
            appendLine("1. Understand the user's request completely. If they mention apps (e.g., 1DM, browser, etc.), call list_installed_apps first to get the exact package name.")
            appendLine("2. You have FULL, unrestricted access to AutoJs6 JavaScript APIs AND all tools (write_script, run_script, get_ui_tree, run_shell, list_installed_apps, get_device_info).")
            appendLine("3. If is_rooted is true, freely use shell(..., true), new RootAutomator(), input tap/swipe/text, am start, or combine Root + Accessibility (auto.waitFor(), text(), textContains(), desc(), id(), click(), swipe(), sleep(), app.launchPackage()).")
            appendLine("4. ALWAYS self-test your script! Write with write_script, run with run_script, inspect console logs & live UI via get_ui_tree, fix any issues, and re-test until it works cleanly end-to-end.")
            appendLine("5. Include clear console.log(...) progress lines in the script so live execution progress is visible.")
            appendLine("6. When the user sends follow-up messages, update ONLY this bound script and re-verify.")
        }
    }

    private fun describeToolAction(name: String, args: JSONObject): String = when (name) {
        "list_installed_apps" -> {
            val q = args.optString("query", "").trim()
            if (q.isEmpty()) "Scanning installed apps..." else "Finding installed apps matching '$q'..."
        }
        "read_script" -> "Reading ${session.scriptName}.js..."
        "write_script" -> {
            val lines = args.optString("code", "").lines().size
            "Writing ${session.scriptName}.js ($lines lines)..."
        }
        "run_script" -> "Running ${session.scriptName}.js live on device..."
        "stop_script" -> "Stopping ${session.scriptName}.js..."
        "get_ui_tree" -> "Inspecting live screen UI hierarchy..."
        "run_shell" -> "Running shell: ${args.optString("command", "").take(60)}"
        "get_device_info" -> "Checking root, screen & foreground state..."
        else -> "Running $name..."
    }

    fun runTurn(userPrompt: String) {
        val config = AiConfigStore.loadActive(context)
        val tools = buildTools()
        val systemPrompt = buildSystemPrompt()

        val llmMessages = mutableListOf<LlmTurnMessage>()
        for (m in session.messages) {
            when (m.role) {
                "user" -> llmMessages.add(LlmTurnMessage(role = "user", text = m.content))
                "assistant" -> if (m.content.isNotBlank()) {
                    llmMessages.add(LlmTurnMessage(role = "assistant", text = m.content))
                }
            }
        }
        if (llmMessages.lastOrNull()?.role != "user" || llmMessages.lastOrNull()?.text != userPrompt) {
            llmMessages.add(LlmTurnMessage(role = "user", text = userPrompt))
        }

        val maxSteps = config.maxSteps
        var actionsDone = 0

        for (round in 1..maxSteps) {
            if (cancelled.get()) {
                listener.onAssistantFinish("Stopped by user.")
                return
            }

            val roundStartMs = System.currentTimeMillis()
            val statusPrefix = if (actionsDone == 0) "Thinking" else "Analyzing results & planning next action"
            listener.onStatus("$statusPrefix (${config.model})...")

            val thoughtBuf = StringBuilder()
            val textBuf = StringBuilder()
            var thoughtStarted = false

            val streamCb = object : LlmStreamCallbacks {
                override fun onThoughtDelta(delta: String) {
                    if (!thoughtStarted) {
                        thoughtStarted = true
                        listener.onThoughtStart()
                    }
                    thoughtBuf.append(delta)
                    val sec = ((System.currentTimeMillis() - roundStartMs) / 1000L).toInt()
                    listener.onThoughtDelta(thoughtBuf.toString(), sec)
                    listener.onStatus("Thinking... (${sec}s)")
                }

                override fun onTextDelta(delta: String) {
                    if (thoughtStarted) {
                        val sec = ((System.currentTimeMillis() - roundStartMs) / 1000L).toInt().coerceAtLeast(1)
                        listener.onThoughtFinish(thoughtBuf.toString(), sec)
                        thoughtStarted = false
                    }
                    textBuf.append(delta)
                    listener.onAssistantDelta(textBuf.toString())
                    listener.onStatus("Writing response...")
                }

                override fun onToolCallDetected(toolName: String) {
                    if (thoughtStarted) {
                        val sec = ((System.currentTimeMillis() - roundStartMs) / 1000L).toInt().coerceAtLeast(1)
                        listener.onThoughtFinish(thoughtBuf.toString(), sec)
                        thoughtStarted = false
                    }
                    listener.onStatus("Preparing action: $toolName...")
                }
            }

            val response = AiLlmClient.chatWithTools(
                config = config,
                systemPrompt = systemPrompt,
                messages = llmMessages,
                tools = tools,
                callbacks = streamCb,
                isCancelled = { cancelled.get() },
                onRetryWait = { attempt, maxRetries, waitSec, reason ->
                    listener.onStatus("Server busy ($reason) — retrying $attempt/$maxRetries in ${waitSec}s...")
                },
            )

            if (thoughtStarted) {
                val sec = ((System.currentTimeMillis() - roundStartMs) / 1000L).toInt().coerceAtLeast(1)
                listener.onThoughtFinish(thoughtBuf.toString(), sec)
                thoughtStarted = false
            }

            if (cancelled.get()) {
                listener.onAssistantFinish("Stopped by user.")
                return
            }

            if (response.toolCalls.isEmpty()) {
                val finalText = response.text.ifBlank { "Done! Script updated at ${session.scriptPath}." }
                listener.onAssistantFinish(finalText)
                return
            }

            llmMessages.add(
                LlmTurnMessage(
                    role = "assistant",
                    text = response.text,
                    toolCalls = response.toolCalls,
                    rawGeminiParts = response.rawGeminiParts,
                )
            )
            if (response.text.isNotBlank()) {
                listener.onAssistantFinish(response.text)
            }

            for (tc in response.toolCalls) {
                if (cancelled.get()) {
                    listener.onAssistantFinish("Stopped by user.")
                    return
                }
                actionsDone++
                val actionLabel = describeToolAction(tc.name, tc.arguments)
                listener.onStatus(actionLabel)
                val msgId = listener.onToolStart(tc.name, actionLabel)

                val resultText = executeTool(tc.name, tc.arguments, msgId)
                val preview = buildToolPreview(tc.name, tc.arguments, resultText)
                listener.onToolFinish(msgId, tc.name, preview)

                llmMessages.add(
                    LlmTurnMessage(
                        role = "tool_result",
                        text = resultText,
                        toolCallId = tc.id,
                        toolName = tc.name,
                    )
                )
            }
        }
        listener.onAssistantFinish("Reached max autonomous actions ($maxSteps). Send 'continue' to keep refining ${session.scriptName}.js, or raise Max Steps in AI API Settings.")
    }

    private fun buildToolPreview(name: String, args: JSONObject, result: String): String {
        return when (name) {
            "write_script" -> {
                val lines = args.optString("code").lines().size
                "Saved ${session.scriptName}.js ($lines lines) -> $result"
            }
            "run_shell" -> "$ ${args.optString("command")}\n${result.take(1200)}"
            else -> result.take(1500)
        }
    }

    private fun executeTool(name: String, args: JSONObject, msgId: String): String {
        return runCatching {
            when (name) {
                "read_script" -> {
                    val f = File(session.scriptPath)
                    if (f.exists()) f.readText(Charsets.UTF_8) else "(script file does not exist yet)"
                }
                "write_script" -> {
                    val code = args.optString("code", "")
                    val f = File(session.scriptPath)
                    f.parentFile?.mkdirs()
                    f.writeText(code, Charsets.UTF_8)
                    "OK: Wrote ${code.length} chars (${code.lines().size} lines) to ${f.absolutePath}"
                }
                "run_script" -> {
                    val timeoutSec = args.optInt("timeout_sec", 35).coerceIn(5, 180)
                    runBoundScriptLive(timeoutSec, msgId)
                }
                "stop_script" -> {
                    val exec = activeExecution
                    if (exec != null) {
                        exec.engine?.forceStop()
                        activeExecution = null
                        "OK: Stopped script execution."
                    } else {
                        "No active execution from this chat."
                    }
                }
                "get_ui_tree" -> {
                    val maxNodes = args.optInt("max_nodes", 150).coerceIn(20, 400)
                    DeviceInspector.dumpUiTree(maxNodes)
                }
                "list_installed_apps" -> {
                    val q = args.optString("query", "")
                    DeviceInspector.listInstalledApps(context, q, 80).toString(2)
                }
                "run_shell" -> {
                    val cmd = args.optString("command", "")
                    val useRoot = args.optBoolean("root", true) && DeviceInspector.isRooted()
                    val r = DeviceInspector.runShell(cmd, useRoot = useRoot, timeoutSec = 25)
                    JSONObject()
                        .put("used_root", useRoot)
                        .put("exit_code", r.exitCode)
                        .put("stdout", r.stdout.take(10000))
                        .put("stderr", r.stderr.take(4000))
                        .toString(2)
                }
                "get_device_info" -> DeviceInspector.getDeviceInfoJson(context).toString(2)
                else -> "Unknown tool: $name"
            }
        }.getOrElse { e ->
            "Tool error ($name): ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    private fun runBoundScriptLive(timeoutSec: Int, msgId: String): String {
        val file = File(session.scriptPath)
        if (!file.exists()) return "ERROR: Script file not found at ${file.absolutePath}"

        val console = AutoJs.instance.globalConsole
        val beforeLastId = console.snapshotLogEntries().lastOrNull()?.id ?: Int.MIN_VALUE

        val latch = CountDownLatch(1)
        var status = "running"
        var returnVal = ""
        var errorText = ""

        val listenerExec = object : SimpleScriptExecutionListener() {
            override fun onSuccess(execution: ScriptExecution?, result: Any?) {
                status = "success"
                returnVal = result?.toString().orEmpty()
                latch.countDown()
            }

            override fun onException(execution: ScriptExecution?, e: Throwable?) {
                status = "exception"
                errorText = e?.stackTraceToString()?.take(4000) ?: "Unknown exception"
                latch.countDown()
            }
        }

        val config = ExecutionConfig(
            workingDirectory = file.parentFile?.absolutePath ?: WorkingDirectoryUtils.path,
        )
        val task = ScriptExecutionTask(JavaScriptFileSource(file), listenerExec, config)
        val execution = AutoJs.instance.scriptEngineService.execute(task)
        activeExecution = execution

        val startMs = System.currentTimeMillis()
        var lastLogSnapshot = ""
        while (latch.count > 0) {
            if (cancelled.get()) {
                status = "stopped_by_user"
                runCatching { execution.engine?.forceStop() }
                break
            }
            val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000L).toInt()
            if (elapsedSec >= timeoutSec) {
                status = "timeout_stopped"
                runCatching { execution.engine?.forceStop() }
                break
            }
            val liveEntries = console.snapshotLogEntries().filter { it.id > beforeLastId }
            val liveText = liveEntries.joinToString("\n") { it.content.toString() }.take(3000)
            val latestLine = liveEntries.lastOrNull()?.content?.toString()?.take(70).orEmpty()
            listener.onStatus(
                if (latestLine.isNotEmpty()) "Running ${session.scriptName}.js (${elapsedSec}s) • $latestLine"
                else "Running ${session.scriptName}.js (${elapsedSec}s)..."
            )
            if (liveText != lastLogSnapshot && liveText.isNotEmpty()) {
                lastLogSnapshot = liveText
                listener.onToolUpdate(msgId, "run_script", "Live output (${elapsedSec}s):\n$liveText")
            }
            latch.await(500, TimeUnit.MILLISECONDS)
        }
        activeExecution = null

        val newLogs = console.snapshotLogEntries()
            .filter { it.id > beforeLastId }
            .joinToString("\n") { it.content.toString() }
            .take(8000)

        val (fgPkg, fgFocus) = DeviceInspector.getForegroundInfo()
        return JSONObject()
            .put("status", status)
            .put("return_value", returnVal)
            .put("error", errorText)
            .put("console_output", newLogs)
            .put("post_run_foreground_package", fgPkg)
            .put("post_run_foreground_focus", fgFocus)
            .toString(2)
    }
}
