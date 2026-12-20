package org.autojs.autojs.ui.aichat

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
        toolbar.subtitle = File(session.scriptPath).name
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        toolbar.setNavigationOnClickListener { finish() }

        statusBar = findViewById(R.id.agent_status_bar)
        tvStatus = findViewById(R.id.tv_agent_status)
        btnStop = findViewById(R.id.btn_stop_agent)
        recycler = findViewById(R.id.recycler_messages)
        etPrompt = findViewById(R.id.et_prompt)
        btnSend = findViewById(R.id.btn_send)

        adapter = MessageAdapter(session.messages)
        recycler.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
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
                    content = "Ready to build `${session.scriptName}.js`. Tell me step-by-step what you want automated—I'll detect your device/root capabilities, write the script, run it live, inspect the UI, and refine it until it works."
                )
            )
        }
    }

    override fun onStart() {
        super.onStart()
        toolbar.navigationIcon?.setTint(ThemeColorManager.getDayOrNightColorByLuminance(this))
    }

    override fun onDestroy() {
        activeRunner?.cancel()
        super.onDestroy()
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
                session.messages.clear()
                AiSessionStore.upsert(this, session)
                adapter.notifyDataSetChanged()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun showScriptViewerDialog() {
        val f = File(session.scriptPath)
        val content = if (f.exists()) f.readText(Charsets.UTF_8) else "(File not written yet)"
        val tv = TextView(this).apply {
            text = content
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(36, 24, 36, 24)
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("${session.scriptName}.js")
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .show()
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
        setRunningState(true, "Starting AI agent (${cfg.provider.displayName} / ${cfg.model})...")

        val runner = AiAgentRunner(
            context = applicationContext,
            session = session,
            onStatus = { status ->
                runOnUiThread { tvStatus.text = status }
            },
            onToolEvent = { toolName, summary ->
                runOnUiThread {
                    appendMessage(AiChatMessage(role = "tool", toolName = toolName, content = summary))
                }
            },
            onAssistantText = { reply ->
                runOnUiThread {
                    appendMessage(AiChatMessage(role = "assistant", content = reply))
                }
            },
        )
        activeRunner = runner

        activeJob = lifecycleScope.launch(Dispatchers.IO) {
            val res = runCatching { runner.runTurn(text) }
            withContext(Dispatchers.Main) {
                res.onFailure { err ->
                    appendMessage(
                        AiChatMessage(
                            role = "assistant",
                            content = "Error: ${err.message ?: err.toString()}"
                        )
                    )
                }
                activeRunner = null
                setRunningState(false, "")
            }
        }
    }

    private fun setRunningState(running: Boolean, status: String) {
        statusBar.visibility = if (running) View.VISIBLE else View.GONE
        tvStatus.text = status
        btnSend.isEnabled = !running
        etPrompt.isEnabled = !running
    }

    private fun appendMessage(msg: AiChatMessage) {
        session.messages.add(msg)
        AiSessionStore.upsert(this, session)
        adapter.notifyItemInserted(session.messages.size - 1)
        recycler.scrollToPosition(session.messages.size - 1)
    }

    private class MessageAdapter(
        private val items: List<AiChatMessage>,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        companion object {
            private const val TYPE_USER = 1
            private const val TYPE_ASSISTANT = 2
            private const val TYPE_TOOL = 3
        }

        override fun getItemViewType(position: Int): Int = when (items[position].role) {
            "user" -> TYPE_USER
            "tool" -> TYPE_TOOL
            else -> TYPE_ASSISTANT
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_USER -> TextVH(inf.inflate(R.layout.item_ai_message_user, parent, false))
                TYPE_TOOL -> ToolVH(inf.inflate(R.layout.item_ai_message_tool, parent, false))
                else -> TextVH(inf.inflate(R.layout.item_ai_message_assistant, parent, false))
            }
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val m = items[position]
            when (holder) {
                is TextVH -> holder.tv.text = m.content
                is ToolVH -> {
                    holder.header.text = "Tool: ${m.toolName}"
                    holder.body.text = m.content
                }
            }
        }

        class TextVH(v: View) : RecyclerView.ViewHolder(v) {
            val tv: TextView = v.findViewById(R.id.tv_message)
        }

        class ToolVH(v: View) : RecyclerView.ViewHolder(v) {
            val header: TextView = v.findViewById(R.id.tv_tool_header)
            val body: TextView = v.findViewById(R.id.tv_tool_body)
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
