package com.vivolive.translator.config

import android.content.Context
import android.content.SharedPreferences

enum class EngineType {
    GROQ,
    GEMINI
}

class AppPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("vivo_live_translator_prefs", Context.MODE_PRIVATE)

    var engineType: EngineType
        get() = runCatching {
            EngineType.valueOf(prefs.getString(KEY_ENGINE, EngineType.GROQ.name) ?: EngineType.GROQ.name)
        }.getOrDefault(EngineType.GROQ)
        set(value) = prefs.edit().putString(KEY_ENGINE, value.name).apply()

    var groqApiKey: String
        get() = prefs.getString(KEY_GROQ_API, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_GROQ_API, value.trim()).apply()

    var groqLlmModel: String
        get() = prefs.getString(KEY_GROQ_MODEL, DEFAULT_GROQ_LLM)?.trim()
            .takeIf { !it.isNullOrEmpty() } ?: DEFAULT_GROQ_LLM
        set(value) = prefs.edit().putString(KEY_GROQ_MODEL, value.trim()).apply()

    var geminiApiKey: String
        get() = prefs.getString(KEY_GEMINI_API, "")?.trim().orEmpty()
        set(value) = prefs.edit().putString(KEY_GEMINI_API, value.trim()).apply()

    var geminiModel: String
        get() = prefs.getString(KEY_GEMINI_MODEL, DEFAULT_GEMINI_MODEL)?.trim()
            .takeIf { !it.isNullOrEmpty() } ?: DEFAULT_GEMINI_MODEL
        set(value) = prefs.edit().putString(KEY_GEMINI_MODEL, value.trim()).apply()

    var subtitleSizeSp: Float
        get() = prefs.getFloat(KEY_SUB_SIZE, 22f).coerceIn(14f, 36f)
        set(value) = prefs.edit().putFloat(KEY_SUB_SIZE, value.coerceIn(14f, 36f)).apply()

    var chunkDurationSec: Int
        get() = prefs.getInt(KEY_CHUNK_SEC, 15).coerceIn(10, 25)
        set(value) = prefs.edit().putInt(KEY_CHUNK_SEC, value.coerceIn(10, 25)).apply()

    var lookaheadChunks: Int
        get() = prefs.getInt(KEY_LOOKAHEAD, 3).coerceIn(1, 5)
        set(value) = prefs.edit().putInt(KEY_LOOKAHEAD, value.coerceIn(1, 5)).apply()

    fun activeApiKey(): String = when (engineType) {
        EngineType.GROQ -> groqApiKey
        EngineType.GEMINI -> geminiApiKey
    }

    fun hasValidKey(): Boolean = activeApiKey().isNotBlank()

    companion object {
        private const val KEY_ENGINE = "engine_type"
        private const val KEY_GROQ_API = "groq_api_key"
        private const val KEY_GROQ_MODEL = "groq_llm_model"
        private const val KEY_GEMINI_API = "gemini_api_key"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_SUB_SIZE = "subtitle_size_sp"
        private const val KEY_CHUNK_SEC = "chunk_duration_sec"
        private const val KEY_LOOKAHEAD = "lookahead_chunks"

        const val DEFAULT_GROQ_LLM = "llama-3.3-70b-versatile"
        const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
    }
}