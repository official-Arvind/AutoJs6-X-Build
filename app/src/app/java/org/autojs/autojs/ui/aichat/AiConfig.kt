package org.autojs.autojs.ui.aichat

import android.content.Context

enum class AiProvider(
    val id: String,
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
) {
    GEMINI(
        id = "gemini",
        displayName = "Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-2.5-flash",
    ),
    CLAUDE(
        id = "claude",
        displayName = "Claude",
        defaultBaseUrl = "https://api.anthropic.com/v1",
        defaultModel = "claude-sonnet-4-20250514",
    ),
    OPENAI(
        id = "openai",
        displayName = "OpenAI",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o",
    );

    companion object {
        fun fromId(id: String?): AiProvider = entries.firstOrNull { it.id == id } ?: GEMINI
    }
}

data class AiRuntimeConfig(
    val provider: AiProvider,
    val apiKey: String,
    val baseUrl: String,
    val model: String,
    val maxSteps: Int,
)

object AiConfigStore {

    private const val PREFS_NAME = "autojs6_x_ai_config"
    private const val KEY_ACTIVE_PROVIDER = "active_provider"
    private const val KEY_MAX_STEPS = "max_steps"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getActiveProvider(context: Context): AiProvider =
        AiProvider.fromId(prefs(context).getString(KEY_ACTIVE_PROVIDER, AiProvider.GEMINI.id))

    fun setActiveProvider(context: Context, provider: AiProvider) {
        prefs(context).edit().putString(KEY_ACTIVE_PROVIDER, provider.id).apply()
    }

    fun getApiKey(context: Context, provider: AiProvider): String =
        prefs(context).getString("api_key_${provider.id}", "")?.trim().orEmpty()

    fun setApiKey(context: Context, provider: AiProvider, key: String) {
        prefs(context).edit().putString("api_key_${provider.id}", key.trim()).apply()
    }

    fun getBaseUrl(context: Context, provider: AiProvider): String =
        prefs(context).getString("base_url_${provider.id}", "")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: provider.defaultBaseUrl

    fun setBaseUrl(context: Context, provider: AiProvider, url: String) {
        prefs(context).edit().putString("base_url_${provider.id}", url.trim().trimEnd('/')).apply()
    }

    fun getModel(context: Context, provider: AiProvider): String =
        prefs(context).getString("model_${provider.id}", "")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: provider.defaultModel

    fun setModel(context: Context, provider: AiProvider, model: String) {
        prefs(context).edit().putString("model_${provider.id}", model.trim()).apply()
    }

    fun getMaxSteps(context: Context): Int =
        prefs(context).getInt(KEY_MAX_STEPS, 25).coerceIn(3, 80)

    fun setMaxSteps(context: Context, steps: Int) {
        prefs(context).edit().putInt(KEY_MAX_STEPS, steps.coerceIn(3, 80)).apply()
    }

    fun loadActive(context: Context): AiRuntimeConfig {
        val provider = getActiveProvider(context)
        return AiRuntimeConfig(
            provider = provider,
            apiKey = getApiKey(context, provider),
            baseUrl = getBaseUrl(context, provider),
            model = getModel(context, provider),
            maxSteps = getMaxSteps(context),
        )
    }
}
