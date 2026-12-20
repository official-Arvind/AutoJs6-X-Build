package org.autojs.autojs.ui.aichat

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.autojs.autojs.theme.ThemeColorManager
import org.autojs.autojs.theme.widget.ThemeColorToolbar
import org.autojs.autojs.ui.BaseActivity
import org.autojs.autojs.util.IntentUtils.startSafely
import org.autojs.autojs6.R

class AiSettingsActivity : BaseActivity() {

    private lateinit var toolbar: ThemeColorToolbar
    private lateinit var rgProvider: RadioGroup
    private lateinit var rbGemini: RadioButton
    private lateinit var rbClaude: RadioButton
    private lateinit var rbOpenAi: RadioButton
    private lateinit var etApiKey: TextInputEditText
    private lateinit var etBaseUrl: TextInputEditText
    private lateinit var etModel: TextInputEditText
    private lateinit var etMaxSteps: TextInputEditText
    private lateinit var btnFetchModels: Button
    private lateinit var btnSave: Button
    private lateinit var tvDeviceSummary: TextView

    private var selectedProvider: AiProvider = AiProvider.GEMINI

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ai_settings)

        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        toolbar.setNavigationOnClickListener { finish() }

        rgProvider = findViewById(R.id.rg_provider)
        rbGemini = findViewById(R.id.rb_gemini)
        rbClaude = findViewById(R.id.rb_claude)
        rbOpenAi = findViewById(R.id.rb_openai)
        etApiKey = findViewById(R.id.et_api_key)
        etBaseUrl = findViewById(R.id.et_base_url)
        etModel = findViewById(R.id.et_model)
        etMaxSteps = findViewById(R.id.et_max_steps)
        btnFetchModels = findViewById(R.id.btn_fetch_models)
        btnSave = findViewById(R.id.btn_save)
        tvDeviceSummary = findViewById(R.id.tv_device_summary)

        selectedProvider = AiConfigStore.getActiveProvider(this)
        when (selectedProvider) {
            AiProvider.GEMINI -> rbGemini.isChecked = true
            AiProvider.CLAUDE -> rbClaude.isChecked = true
            AiProvider.OPENAI -> rbOpenAi.isChecked = true
        }
        loadFieldsFor(selectedProvider)
        etMaxSteps.setText(AiConfigStore.getMaxSteps(this).toString())

        rgProvider.setOnCheckedChangeListener { _, checkedId ->
            // Persist current provider edits before switching
            saveCurrentProviderFields(selectedProvider)
            selectedProvider = when (checkedId) {
                R.id.rb_claude -> AiProvider.CLAUDE
                R.id.rb_openai -> AiProvider.OPENAI
                else -> AiProvider.GEMINI
            }
            loadFieldsFor(selectedProvider)
        }

        btnFetchModels.setOnClickListener { fetchModelsFromApi() }

        btnSave.setOnClickListener {
            saveCurrentProviderFields(selectedProvider)
            AiConfigStore.setActiveProvider(this, selectedProvider)
            val steps = etMaxSteps.text?.toString()?.trim()?.toIntOrNull() ?: 25
            AiConfigStore.setMaxSteps(this, steps)
            Toast.makeText(this, "Saved ${selectedProvider.displayName} settings", Toast.LENGTH_SHORT).show()
            finish()
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val summary = DeviceInspector.formatHumanSummary(this@AiSettingsActivity)
            withContext(Dispatchers.Main) {
                tvDeviceSummary.text = summary
            }
        }
    }

    override fun onStart() {
        super.onStart()
        toolbar.navigationIcon?.setTint(ThemeColorManager.getDayOrNightColorByLuminance(this))
    }

    private fun loadFieldsFor(provider: AiProvider) {
        etApiKey.setText(AiConfigStore.getApiKey(this, provider))
        etBaseUrl.setText(AiConfigStore.getBaseUrl(this, provider))
        etModel.setText(AiConfigStore.getModel(this, provider))
    }

    private fun saveCurrentProviderFields(provider: AiProvider) {
        AiConfigStore.setApiKey(this, provider, etApiKey.text?.toString().orEmpty())
        AiConfigStore.setBaseUrl(this, provider, etBaseUrl.text?.toString().orEmpty())
        AiConfigStore.setModel(this, provider, etModel.text?.toString().orEmpty())
    }

    private fun fetchModelsFromApi() {
        val apiKey = etApiKey.text?.toString()?.trim().orEmpty()
        val baseUrl = etBaseUrl.text?.toString()?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            Toast.makeText(this, "Enter your ${selectedProvider.displayName} API key first", Toast.LENGTH_SHORT).show()
            return
        }
        btnFetchModels.isEnabled = false
        btnFetchModels.text = "Fetching..."
        lifecycleScope.launch(Dispatchers.IO) {
            val result = runCatching {
                AiLlmClient.fetchModels(selectedProvider, apiKey, baseUrl)
            }
            withContext(Dispatchers.Main) {
                btnFetchModels.isEnabled = true
                btnFetchModels.setText(R.string.text_ai_fetch_models)
                result.onSuccess { models ->
                    if (models.isEmpty()) {
                        Toast.makeText(this@AiSettingsActivity, "No models returned by API", Toast.LENGTH_SHORT).show()
                        return@onSuccess
                    }
                    val items = models.toTypedArray()
                    AlertDialog.Builder(this@AiSettingsActivity)
                        .setTitle("Select ${selectedProvider.displayName} Model (${models.size})")
                        .setItems(items) { _, which ->
                            etModel.setText(items[which])
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }.onFailure { err ->
                    AlertDialog.Builder(this@AiSettingsActivity)
                        .setTitle("Failed to fetch models")
                        .setMessage(err.message ?: err.toString())
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }
    }

    companion object {
        @JvmStatic
        fun launch(context: Context) {
            Intent(context, AiSettingsActivity::class.java).startSafely(context)
        }
    }
}
