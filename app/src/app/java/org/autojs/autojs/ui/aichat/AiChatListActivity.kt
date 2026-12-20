package org.autojs.autojs.ui.aichat

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import kotlinx.coroutines.Dispatchers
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

class AiChatListActivity : BaseActivity() {

    private lateinit var toolbar: ThemeColorToolbar
    private lateinit var bannerStatus: TextView
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyView: View
    private lateinit var fabNewChat: ExtendedFloatingActionButton

    private val sessions = mutableListOf<AiChatSession>()
    private lateinit var adapter: SessionAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ai_chat_list)

        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        toolbar.setNavigationOnClickListener { finish() }

        bannerStatus = findViewById(R.id.banner_status)
        recyclerView = findViewById(R.id.recycler_sessions)
        emptyView = findViewById(R.id.empty_view)
        fabNewChat = findViewById(R.id.fab_new_chat)

        adapter = SessionAdapter(
            items = sessions,
            onOpen = { AiChatActivity.launch(this, it.id) },
            onRun = { runScriptQuick(it) },
            onDelete = { confirmDelete(it) },
        )
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        fabNewChat.setOnClickListener { showCreateDialog() }
        bannerStatus.setOnClickListener { AiSettingsActivity.launch(this) }
    }

    override fun onStart() {
        super.onStart()
        toolbar.navigationIcon?.setTint(ThemeColorManager.getDayOrNightColorByLuminance(this))
    }

    override fun onResume() {
        super.onResume()
        refreshList()
        refreshBanner()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_ai_chat_list, menu)
        toolbar.setMenuIconsColorByThemeColorLuminance(this)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.action_ai_settings) {
            AiSettingsActivity.launch(this)
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun refreshBanner() {
        val cfg = AiConfigStore.loadActive(this)
        val keyStatus = if (cfg.apiKey.isBlank()) "No API Key (tap to configure)" else "${cfg.provider.displayName} • ${cfg.model}"
        bannerStatus.text = "AI: $keyStatus  |  Detecting root..."
        lifecycleScope.launch(Dispatchers.IO) {
            val rootStr = if (DeviceInspector.isRooted()) "Root: YES" else "Root: NO"
            val a11yStr = if (DeviceInspector.isAccessibilityRunning()) "A11y: ON" else "A11y: OFF"
            withContext(Dispatchers.Main) {
                bannerStatus.text = "AI: $keyStatus  |  $rootStr  |  $a11yStr"
            }
        }
    }

    private fun refreshList() {
        sessions.clear()
        sessions.addAll(AiSessionStore.loadAll(this))
        adapter.notifyDataSetChanged()
        emptyView.visibility = if (sessions.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showCreateDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val input = EditText(this).apply {
            hint = "e.g. 1dm_movie_downloader"
            isSingleLine = true
        }
        container.addView(input)

        AlertDialog.Builder(this)
            .setTitle("New Automation Chat")
            .setMessage("Enter the script name. This chat will only edit and test that specific .js file.")
            .setView(container)
            .setPositiveButton("Create") { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                if (raw.isEmpty()) {
                    Toast.makeText(this, "Please enter a script name", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val session = AiSessionStore.createSession(this, raw)
                refreshList()
                AiChatActivity.launch(this, session.id)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun runScriptQuick(session: AiChatSession) {
        val f = File(session.scriptPath)
        if (!f.exists()) {
            Toast.makeText(this, "Script file not created yet", Toast.LENGTH_SHORT).show()
            return
        }
        val cfg = ExecutionConfig(workingDirectory = f.parentFile?.absolutePath ?: WorkingDirectoryUtils.path)
        AutoJs.instance.scriptEngineService.execute(ScriptExecutionTask(JavaScriptFileSource(f), null, cfg))
        Toast.makeText(this, "Running ${session.scriptName}.js", Toast.LENGTH_SHORT).show()
    }

    private fun confirmDelete(session: AiChatSession) {
        AlertDialog.Builder(this)
            .setTitle("Delete Chat?")
            .setMessage("Delete chat history for '${session.scriptName}'? (The .js script file stays on disk.)")
            .setPositiveButton("Delete") { _, _ ->
                AiSessionStore.delete(this, session.id)
                refreshList()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private class SessionAdapter(
        private val items: List<AiChatSession>,
        private val onOpen: (AiChatSession) -> Unit,
        private val onRun: (AiChatSession) -> Unit,
        private val onDelete: (AiChatSession) -> Unit,
    ) : RecyclerView.Adapter<SessionAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvName: TextView = v.findViewById(R.id.tv_script_name)
            val tvFile: TextView = v.findViewById(R.id.tv_script_file)
            val tvLast: TextView = v.findViewById(R.id.tv_last_message)
            val btnRun: ImageButton = v.findViewById(R.id.btn_run_item)
            val btnDelete: ImageButton = v.findViewById(R.id.btn_delete_item)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_ai_chat_session, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val s = items[position]
            holder.tvName.text = s.scriptName
            holder.tvFile.text = File(s.scriptPath).name
            val last = s.messages.lastOrNull { it.role != "tool" }?.content
                ?: "Tap to describe your automation..."
            holder.tvLast.text = last
            holder.itemView.setOnClickListener { onOpen(s) }
            holder.btnRun.setOnClickListener { onRun(s) }
            holder.btnDelete.setOnClickListener { onDelete(s) }
        }
    }

    companion object {
        @JvmStatic
        fun launch(context: Context) {
            Intent(context, AiChatListActivity::class.java).startSafely(context)
        }
    }
}
