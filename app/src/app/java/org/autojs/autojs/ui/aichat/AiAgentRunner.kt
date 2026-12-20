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

class AiAgentRunner(
    private val context: Context,
    private val session: AiChatSession,
    private val onStatus: (String) -> Unit,
    private val onToolEvent: (toolName: String, summary: String) -> Unit,
    private val onAssistantText: (String) -> Unit,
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
            parametersSchema = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()),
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
            parametersSchema = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()),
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
            parametersSchema = JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()),
        ),
    )

    private fun buildSystemPrompt(): String {
        val deviceJson = DeviceInspector.getDeviceInfoJson(context).toString(2)
        val currentCode = runCatching {
            val f = File(session.scriptPath)
            if (f.exists()) f.readText(Charsets.UTF_8) else ""
        }.getOrDefault("")

        return """
            You are AutoJs6 X's autonomous Android automation engineer.
            You are strictly bound to ONE automation script for this chat:
            - Script Name: ${session.scriptName}
            - Script Path: ${session.scriptPath}
            NEVER modify or target any other script file. Only read, write, and run this bound script.

            LIVE DEVICE TELEMETRY (auto-detected):
            $deviceJson

            CURRENT SCRIPT CONTENT:
            ```javascript
            ${currentCode.take(12000)}
            ```

            HOW TO WORK:
            1. Understand the user's request completely. If they mention apps (e.g., 1DM, browser, etc.), call `list_installed_apps` first to get the exact package name.
            2. You have FULL, unrestricted access to AutoJs6 JavaScript APIs AND the tools provided (`write_script`, `run_script`, `get_ui_tree`, `run_shell`, `list_installed_apps`, `get_device_info`).
            3. If `is_rooted` is true, you can freely use `shell("...", true)`, `new RootAutomator()`, `input tap/swipe/text`, `am start`, or combine Root + Accessibility (`auto.waitFor()`, `text()`, `textContains()`, `desc()`, `id()`, `className()`, `click()`, `swipe()`, `sleep()`, `app.launchPackage()`). If not rooted, use Accessibility / Shizuku APIs cleanly.
            4. ALWAYS self-test your script! Workflow:
               - Inspect apps / live UI tree as needed.
               - Write the script with `write_script`.
               - Run it with `run_script` and observe console logs, exceptions, and `get_ui_tree` to verify each screen transition and click actually worked.
               - If a selector fails, an element isn't found, or timing is off, inspect `get_ui_tree` to see the real view IDs/texts/bounds, update the script with `write_script`, and re-test with `run_script` until the automation works reliably end-to-end.
            5. Include clear `console.log(...)` progress messages in the script so every step is observable during testing.
            6. When the user sends follow-up messages in this chat, update ONLY this same script accordingly and re-verify it.
            7. Once verified and working, reply concisely explaining what the script does and confirming it was tested.
        """.trimIndent()
    }

    fun runTurn(userPrompt: String) {
        val config = AiConfigStore.loadActive(context)
        val tools = buildTools()
        val systemPrompt = buildSystemPrompt()

        // Convert persisted conversation history (user + assistant turns) into LLM history
        val llmMessages = mutableListOf<LlmTurnMessage>()
        for (m in session.messages) {
            when (m.role) {
                "user" -> llmMessages.add(LlmTurnMessage(role = "user", text = m.content))
                "assistant" -> if (m.content.isNotBlank()) {
                    llmMessages.add(LlmTurnMessage(role = "assistant", text = m.content))
                }
            }
        }
        // Ensure latest userPrompt is at the end
        if (llmMessages.lastOrNull()?.role != "user" || llmMessages.lastOrNull()?.text != userPrompt) {
            llmMessages.add(LlmTurnMessage(role = "user", text = userPrompt))
        }

        val maxSteps = config.maxSteps
        for (step in 1..maxSteps) {
            if (cancelled.get()) {
                onAssistantText("Stopped by user.")
                return
            }
            onStatus("Step $step/$maxSteps: Thinking (${config.provider.displayName} / ${config.model})...")
            val response = AiLlmClient.chatWithTools(
                config = config,
                systemPrompt = systemPrompt,
                messages = llmMessages,
                tools = tools,
                isCancelled = { cancelled.get() },
                onRetryWait = { attempt, maxRetries, waitSec, reason ->
                    onStatus("Server busy ($reason) — auto-retrying $attempt/$maxRetries in ${waitSec}s...")
                },
            )

            if (cancelled.get()) {
                onAssistantText("Stopped by user.")
                return
            }

            if (response.toolCalls.isEmpty()) {
                val finalText = response.text.ifBlank { "Done! Script updated at ${session.scriptPath}." }
                onAssistantText(finalText)
                return
            }

            // Record assistant tool-calling turn in LLM wire history
            llmMessages.add(
                LlmTurnMessage(
                    role = "assistant",
                    text = response.text,
                    toolCalls = response.toolCalls,
                    rawGeminiParts = response.rawGeminiParts,
                )
            )
            if (response.text.isNotBlank()) {
                onAssistantText(response.text)
            }

            // Execute each requested tool and feed results back
            for (tc in response.toolCalls) {
                if (cancelled.get()) {
                    onAssistantText("Stopped by user.")
                    return
                }
                onStatus("Step $step/$maxSteps: Running ${tc.name}...")
                val resultText = executeTool(tc.name, tc.arguments)
                val preview = buildToolPreview(tc.name, tc.arguments, resultText)
                onToolEvent(tc.name, preview)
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
        onAssistantText("Reached max autonomous steps ($maxSteps). You can send 'continue' to let me keep refining ${session.scriptName}.js, or increase Max Steps in AI API Settings.")
    }

    private fun buildToolPreview(name: String, args: JSONObject, result: String): String {
        return when (name) {
            "write_script" -> {
                val lines = args.optString("code").lines().size
                "Updated ${session.scriptName}.js ($lines lines) -> $result"
            }
            "run_shell" -> {
                "$ ${args.optString("command")}\n${result.take(400)}"
            }
            else -> result.take(500)
        }
    }

    private fun executeTool(name: String, args: JSONObject): String {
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
                    runBoundScript(timeoutSec)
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
                "get_device_info" -> {
                    DeviceInspector.getDeviceInfoJson(context).toString(2)
                }
                else -> "Unknown tool: $name"
            }
        }.getOrElse { e ->
            "Tool error ($name): ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    private fun runBoundScript(timeoutSec: Int): String {
        val file = File(session.scriptPath)
        if (!file.exists()) return "ERROR: Script file not found at ${file.absolutePath}"

        val console = AutoJs.instance.globalConsole
        val beforeLastId = console.snapshotLogEntries().lastOrNull()?.id ?: Int.MIN_VALUE

        val latch = CountDownLatch(1)
        var status = "running"
        var returnVal = ""
        var errorText = ""

        val listener = object : SimpleScriptExecutionListener() {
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
        val task = ScriptExecutionTask(JavaScriptFileSource(file), listener, config)
        val execution = AutoJs.instance.scriptEngineService.execute(task)
        activeExecution = execution

        val finished = latch.await(timeoutSec.toLong(), TimeUnit.SECONDS)
        if (!finished) {
            status = "timeout_stopped"
            runCatching { execution.engine?.forceStop() }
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
