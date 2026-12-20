package org.autojs.autojs.ui.aichat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.autojs.autojs.AutoJs
import org.autojs.autojs.execution.ExecutionConfig
import org.autojs.autojs.execution.ScriptExecutionTask
import org.autojs.autojs.script.JavaScriptFileSource
import org.autojs.autojs.theme.ThemeColorManager
import org.autojs.autojs.theme.widget.ThemeColorToolbar
import org.autojs.autojs.ui.BaseActivity
import org.autojs.autojs.util.IntentUtils.startSafely
import org.autojs.autojs.util.ViewUtils.setMenuIconsColorByThemeColorLuminance
import org.autojs.autojs.util.WorkingDirectoryUtils
import org.autojs.autojs6.R
import java.io.File
import java.util.UUID

class AiChatActivity : BaseActivity() {

    private lateinit var toolbar: ThemeColorToolbar
    private lateinit var statusBar: View
    private lateinit var tvStatus: TextView
    private lateinit var btnStop: Button
    private lateinit var recycler: RecyclerView
    private lateinit var etPrompt: EditText
    private lateinit var btnSend: ImageButton

    private lateinit var session: AiChatSession
    private lateinit var adapter: MessageAdapter

    private var activeRunner: AiAgentRunner? = null
    private var activeJob: Job? = null

    private var streamingThoughtId: String? = null
    private var streamingAssistantId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ai_chat)

        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID).orEmpty()
        val loaded = AiSessionStore.getById(this, sessionId)
        if (loaded == null) {
            Toast.makeText(this, "Chat session not found", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        session = loaded

        toolbar = findViewById(R.id.toolbar)
        toolbar.title = session.scriptName
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        toolbar.setNavigationOnClickListener { finish() }

        statusBar = findViewById(R.id.agent_status_bar)
        tvStatus = findViewById(R.id.tv_agent_status)
        btnStop = findViewById(R.id.btn_stop_agent)
        recycler = findViewById(R.id.recycler_messages)
        etPrompt = findViewById(R.id.et_prompt)
        btnSend = findViewById(R.id.btn_send)

        adapter = MessageAdapter(
            items = session.messages,
            onCopy = { copyToClipboard(it) },
            onRetry = { retryLastPrompt() },
            onSwitchModel = { AiSettingsActivity.launch(this) },
        )
        recycler.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        recycler.itemAnimator = null
        recycler.adapter = adapter

        btnSend.setOnClickListener { sendCurrentPrompt() }
        btnStop.setOnClickListener {
            activeRunner?.cancel()
            activeJob?.cancel()
            setRunningState(false, "")
        }

        if (session.messages.isEmpty()) {
            appendMessage(
                AiChatMessage(
                    role = "assistant",
                    content = "Ready to build **${session.scriptName}.js**. Describe step-by-step what you want automated—I'll show live thinking, inspect your apps and UI, write the script, run it live, and refine it until it works."
                )
            )
        }
    }

    override fun onStart() {
        super.onStart()
        toolbar.navigationIcon?.setTint(ThemeColorManager.getDayOrNightColorByLuminance(this))
    }

    override fun onResume() {
        super.onResume()
        refreshToolbarSubtitle()
    }

    override fun onDestroy() {
        activeRunner?.cancel()
        super.onDestroy()
    }

    private fun refreshToolbarSubtitle() {
        val cfg = AiConfigStore.loadActive(this)
        val fileName = File(session.scriptPath).name
        toolbar.subtitle = "$fileName • ${cfg.model}"
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_ai_chat, menu)
        toolbar.setMenuIconsColorByThemeColorLuminance(this)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_run_script -> {
                val f = File(session.scriptPath)
                if (!f.exists()) {
                    Toast.makeText(this, "Script file does not exist yet", Toast.LENGTH_SHORT).show()
                } else {
                    val cfg = ExecutionConfig(workingDirectory = f.parentFile?.absolutePath ?: WorkingDirectoryUtils.path)
                    AutoJs.instance.scriptEngineService.execute(ScriptExecutionTask(JavaScriptFileSource(f), null, cfg))
                    Toast.makeText(this, "Running ${session.scriptName}.js", Toast.LENGTH_SHORT).show()
                }
                true
            }
            R.id.action_view_script -> {
                showScriptViewerDialog()
                true
            }
            R.id.action_ai_settings -> {
                AiSettingsActivity.launch(this)
                true
            }
            R.id.action_clear_chat -> {
                AlertDialog.Builder(this)
                    .setTitle("Clear Chat History?")
                    .setMessage("This clears messages in this chat. Your ${session.scriptName}.js file stays intact.")
                    .setPositiveButton("Clear") { _, _ ->
                        session.messages.clear()
                        AiSessionStore.upsert(this, session)
                        adapter.notifyDataSetChanged()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun showScriptViewerDialog() {
        val f = File(session.scriptPath)
        val content = if (f.exists()) f.readText(Charsets.UTF_8) else "(File not written yet)"
        val lines = content.lines().size
        val tv = TextView(this).apply {
            text = content
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(36, 24, 36, 24)
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("${session.scriptName}.js ($lines lines)")
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton("Copy") { _, _ -> copyToClipboard(content) }
            .show()
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("AutoJs6 X", text))
        Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
    }

    private fun sendCurrentPrompt() {
        val text = etPrompt.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return

        val cfg = AiConfigStore.loadActive(this)
        if (cfg.apiKey.isBlank()) {
            Toast.makeText(this, "Set your API key in AI API Settings first", Toast.LENGTH_LONG).show()
            AiSettingsActivity.launch(this)
            return
        }

        etPrompt.setText("")
        appendMessage(AiChatMessage(role = "user", content = text))
        executeAgentForPrompt(text)
    }

    private fun retryLastPrompt() {
        if (activeJob?.isActive == true) return
        val lastUser = session.messages.lastOrNull { it.role == "user" }?.content
        if (lastUser.isNullOrBlank()) {
            Toast.makeText(this, "Nothing to retry yet", Toast.LENGTH_SHORT).show()
            return
        }
        var removed = false
        while (session.messages.isNotEmpty() && session.messages.last().role == "error") {
            session.messages.removeAt(session.messages.lastIndex)
            removed = true
        }
        if (removed) {
            AiSessionStore.upsert(this, session)
            adapter.notifyDataSetChanged()
        }
        executeAgentForPrompt(lastUser)
    }

    private fun executeAgentForPrompt(promptText: String) {
        val cfg = AiConfigStore.loadActive(this)
        if (cfg.apiKey.isBlank()) {
            Toast.makeText(this, "Set your API key in AI API Settings first", Toast.LENGTH_LONG).show()
            AiSettingsActivity.launch(this)
            return
        }

        streamingThoughtId = null
        streamingAssistantId = null
        setRunningState(true, "Connecting to ${cfg.provider.displayName} (${cfg.model})...")

        val liveListener = object : AiAgentLiveListener {
            override fun onStatus(status: String) {
                runOnUiThread { tvStatus.text = status }
            }

            override fun onThoughtStart() {
                runOnUiThread {
                    val id = UUID.randomUUID().toString()
                    streamingThoughtId = id
                    appendMessage(AiChatMessage(id = id, role = "thinking", toolName = "Thinking...", content = ""), persist = false)
                }
            }

            override fun onThoughtDelta(fullThought: String, elapsedSec: Int) {
                runOnUiThread {
                    val id = streamingThoughtId ?: return@runOnUiThread
                    updateMessageInPlace(id, toolName = "Thinking... (${elapsedSec}s)", content = fullThought, persist = false)
                }
            }

            override fun onThoughtFinish(fullThought: String, elapsedSec: Int) {
                runOnUiThread {
                    val id = streamingThoughtId ?: return@runOnUiThread
                    updateMessageInPlace(id, toolName = "Thought for ${elapsedSec}s", content = fullThought, persist = true)
                    streamingThoughtId = null
                }
            }

            override fun onAssistantDelta(fullText: String) {
                runOnUiThread {
                    val id = streamingAssistantId
                    if (id == null) {
                        val newId = UUID.randomUUID().toString()
                        streamingAssistantId = newId
                        appendMessage(AiChatMessage(id = newId, role = "assistant", content = fullText), persist = false)
                    } else {
                        updateMessageInPlace(id, content = fullText, persist = false)
                    }
                }
            }

            override fun onAssistantFinish(fullText: String) {
                runOnUiThread {
                    val id = streamingAssistantId
                    if (id == null) {
                        appendMessage(AiChatMessage(role = "assistant", content = fullText), persist = true)
                    } else {
                        updateMessageInPlace(id, content = fullText, persist = true)
                        streamingAssistantId = null
                    }
                }
            }

            override fun onToolStart(toolName: String, actionLabel: String): String {
                val id = UUID.randomUUID().toString()
                runOnUiThread {
                    streamingAssistantId = null
                    appendMessage(
                        AiChatMessage(id = id, role = "tool", toolName = "Running • $toolName", content = actionLabel),
                        persist = false,
                    )
                }
                return id
            }

            override fun onToolUpdate(toolMessageId: String, toolName: String, liveBody: String) {
                runOnUiThread {
                    updateMessageInPlace(toolMessageId, toolName = "Running • $toolName", content = liveBody, persist = false)
                }
            }

            override fun onToolFinish(toolMessageId: String, toolName: String, finalBody: String) {
                runOnUiThread {
                    updateMessageInPlace(toolMessageId, toolName = "Done • $toolName", content = finalBody, persist = true)
                }
            }
        }

        val runner = AiAgentRunner(
            context = applicationContext,
            session = session,
            listener = liveListener,
        )
        activeRunner = runner

        activeJob = lifecycleScope.launch(Dispatchers.IO) {
            val res = runCatching { runner.runTurn(promptText) }
            withContext(Dispatchers.Main) {
                res.onFailure { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() } ?: err.toString()
                    appendMessage(AiChatMessage(role = "error", content = msg), persist = true)
                }
                streamingThoughtId = null
                streamingAssistantId = null
                activeRunner = null
                setRunningState(false, "")
            }
        }
    }

    private fun setRunningState(running: Boolean, status: String) {
        statusBar.visibility = if (running) View.VISIBLE else View.GONE
        tvStatus.text = status
        btnSend.isEnabled = !running
        btnSend.alpha = if (running) 0.45f else 1.0f
        etPrompt.isEnabled = !running
    }

    private fun appendMessage(msg: AiChatMessage, persist: Boolean = true) {
        session.messages.add(msg)
        if (persist) AiSessionStore.upsert(this, session)
        adapter.notifyItemInserted(session.messages.size - 1)
        recycler.scrollToPosition(session.messages.size - 1)
    }

    private fun updateMessageInPlace(id: String, toolName: String? = null, content: String, persist: Boolean) {
        val idx = session.messages.indexOfLast { it.id == id }
        if (idx < 0) return
        val old = session.messages[idx]
        session.messages[idx] = old.copy(
            toolName = toolName ?: old.toolName,
            content = content,
        )
        if (persist) AiSessionStore.upsert(this, session)
        adapter.notifyItemChanged(idx)
        if (idx == session.messages.lastIndex) {
            recycler.scrollToPosition(idx)
        }
    }

    private class MessageAdapter(
        private val items: List<AiChatMessage>,
        private val onCopy: (String) -> Unit,
        private val onRetry: () -> Unit,
        private val onSwitchModel: () -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private val expandedCards = HashSet<String>()

        companion object {
            private const val TYPE_USER = 1
            private const val TYPE_ASSISTANT = 2
            private const val TYPE_TOOL = 3
            private const val TYPE_ERROR = 4
            private const val TYPE_THINKING = 5
        }

        override fun getItemViewType(position: Int): Int = when (items[position].role) {
            "user" -> TYPE_USER
            "tool" -> TYPE_TOOL
            "error" -> TYPE_ERROR
            "thinking" -> TYPE_THINKING
            else -> TYPE_ASSISTANT
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_USER -> UserVH(inf.inflate(R.layout.item_ai_message_user, parent, false))
                TYPE_TOOL -> ToolVH(inf.inflate(R.layout.item_ai_message_tool, parent, false))
                TYPE_ERROR -> ErrorVH(inf.inflate(R.layout.item_ai_message_error, parent, false))
                TYPE_THINKING -> ThinkingVH(inf.inflate(R.layout.item_ai_message_thinking, parent, false))
                else -> AssistantVH(inf.inflate(R.layout.item_ai_message_assistant, parent, false))
            }
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val m = items[position]
            when (holder) {
                is UserVH -> {
                    holder.tv.text = m.content
                    holder.time.text = AiTextFormatter.formatTime(m.timestamp)
                }
                is AssistantVH -> {
                    holder.tv.text = AiTextFormatter.formatMarkdown(m.content)
                    holder.time.text = AiTextFormatter.formatTime(m.timestamp)
                    holder.btnCopy.setOnClickListener { onCopy(m.content) }
                }
                is ThinkingVH -> {
                    val isLive = m.toolName.startsWith("Thinking")
                    val expanded = isLive || expandedCards.contains(m.id)
                    holder.header.text = m.toolName.ifBlank { "Thinking..." }
                    holder.body.text = m.content
                    holder.body.maxLines = if (expanded) 120 else 3
                    holder.toggle.text = if (isLive) "Live" else if (expanded) "Tap to collapse" else "Tap to expand"
                    holder.card.setOnClickListener {
                        if (!isLive) {
                            if (expandedCards.contains(m.id)) expandedCards.remove(m.id) else expandedCards.add(m.id)
                            notifyItemChanged(holder.bindingAdapterPosition)
                        }
                    }
                }
                is ToolVH -> {
                    val isLive = m.toolName.startsWith("Running")
                    val expanded = isLive || expandedCards.contains(m.id)
                    holder.header.text = m.toolName.ifBlank { "Tool" }
                    holder.body.text = m.content
                    holder.body.maxLines = if (expanded) 100 else 4
                    holder.toggle.text = if (isLive) "Live" else if (expanded) "Tap to collapse" else "Tap to expand"
                    holder.card.setOnClickListener {
                        if (!isLive) {
                            if (expandedCards.contains(m.id)) expandedCards.remove(m.id) else expandedCards.add(m.id)
                            notifyItemChanged(holder.bindingAdapterPosition)
                        }
                    }
                }
                is ErrorVH -> {
                    holder.body.text = m.content
                    holder.btnRetry.setOnClickListener { onRetry() }
                    holder.btnSwitch.setOnClickListener { onSwitchModel() }
                }
            }
        }

        class UserVH(v: View) : RecyclerView.ViewHolder(v) {
            val tv: TextView = v.findViewById(R.id.tv_message)
            val time: TextView = v.findViewById(R.id.tv_time)
        }

        class AssistantVH(v: View) : RecyclerView.ViewHolder(v) {
            val tv: TextView = v.findViewById(R.id.tv_message)
            val time: TextView = v.findViewById(R.id.tv_time)
            val btnCopy: TextView = v.findViewById(R.id.btn_copy)
        }

        class ThinkingVH(v: View) : RecyclerView.ViewHolder(v) {
            val card: View = v.findViewById(R.id.thinking_card)
            val header: TextView = v.findViewById(R.id.tv_thinking_header)
            val toggle: TextView = v.findViewById(R.id.tv_thinking_toggle)
            val body: TextView = v.findViewById(R.id.tv_thinking_body)
        }

        class ToolVH(v: View) : RecyclerView.ViewHolder(v) {
            val card: View = v.findViewById(R.id.tool_card)
            val header: TextView = v.findViewById(R.id.tv_tool_header)
            val toggle: TextView = v.findViewById(R.id.tv_tool_toggle)
            val body: TextView = v.findViewById(R.id.tv_tool_body)
        }

        class ErrorVH(v: View) : RecyclerView.ViewHolder(v) {
            val body: TextView = v.findViewById(R.id.tv_error_body)
            val btnRetry: TextView = v.findViewById(R.id.btn_retry)
            val btnSwitch: TextView = v.findViewById(R.id.btn_switch_model)
        }
    }

    companion object {
        private const val EXTRA_SESSION_ID = "extra_session_id"

        @JvmStatic
        fun launch(context: Context, sessionId: String) {
            Intent(context, AiChatActivity::class.java)
                .putExtra(EXTRA_SESSION_ID, sessionId)
                .startSafely(context)
        }
    }
}
