package com.vivolive.translator.ai

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.vivolive.translator.model.SubtitleCue
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

class GroqTranslationEngine(
    private val apiKey: String,
    private val llmModel: String
) : TranslationEngine {

    private data class RawSegment(
        val id: Int,
        val startSec: Double,
        val endSec: Double,
        val text: String
    )

    override suspend fun translateChunk(
        wavFile: File,
        chunkStartMs: Long,
        previousContextLines: List<String>
    ): TranslationResult {
        val (detectedLang, segments) = transcribeWithWhisper(wavFile)
        if (segments.isEmpty()) {
            return TranslationResult(emptyList(), detectedLang)
        }

        val arabicMap = translateSegmentsToArabic(detectedLang, segments, previousContextLines)

        val cues = segments.mapNotNull { seg ->
            val translated = arabicMap[seg.id]?.trim().orEmpty()
            if (translated.isBlank()) return@mapNotNull null

            val sMs = chunkStartMs + (seg.startSec * 1000.0).toLong().coerceAtLeast(0L)
            val eMs = chunkStartMs + (seg.endSec * 1000.0).toLong()
                .coerceAtLeast(((seg.startSec + 0.8) * 1000.0).toLong())

            SubtitleCue(
                id = "groq_${chunkStartMs}_${seg.id}",
                startMs = sMs,
                endMs = eMs,
                textAr = "\u200F$translated",
                sourceText = seg.text,
                detectedLang = detectedLang
            )
        }

        return TranslationResult(cues, detectedLang)
    }

    private suspend fun transcribeWithWhisper(wavFile: File): Pair<String, List<RawSegment>> {
        val requestBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                wavFile.name,
                wavFile.asRequestBody("audio/wav".toMediaType())
            )
            .addFormDataPart("model", "whisper-large-v3-turbo")
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("temperature", "0")
            .addFormDataPart("timestamp_granularities[]", "segment")
            .build()

        val request = Request.Builder()
            .url("https://api.groq.com/openai/v1/audio/transcriptions")
            .addHeader("Authorization", "Bearer $apiKey")
            .post(requestBody)
            .build()

        val (code, body) = executeWithRetry(request)
        if (code !in 200..299) {
            throw ApiException(code, "خطأ من Groq Whisper ($code): ${extractErrorMessage(body)}")
        }

        val root = JsonParser.parseString(body).asJsonObject
        val lang = root.get("language")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        val segmentsArr = root.getAsJsonArray("segments") ?: return lang to emptyList()

        val list = mutableListOf<RawSegment>()
        for (i in 0 until segmentsArr.size()) {
            val obj = segmentsArr[i].asJsonObject
            val noSpeechProb = obj.get("no_speech_prob")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0
            val text = obj.get("text")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
            if (text.isBlank() || noSpeechProb > 0.78) continue

            val start = obj.get("start")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0
            val end = obj.get("end")?.takeIf { !it.isJsonNull }?.asDouble ?: (start + 2.0)

            list.add(RawSegment(id = i, startSec = start, endSec = end, text = text))
        }
        return lang to list
    }

    private suspend fun translateSegmentsToArabic(
        detectedLang: String,
        segments: List<RawSegment>,
        previousContextLines: List<String>
    ): Map<Int, String> {
        val payload = JsonObject().apply {
            addProperty("detected_language", detectedLang.ifBlank { "auto" })
            add("previous_context", JsonArray().apply {
                previousContextLines.forEach { add(it) }
            })
            add("lines", JsonArray().apply {
                segments.forEach { seg ->
                    add(JsonObject().apply {
                        addProperty("id", seg.id)
                        addProperty("text", seg.text)
                    })
                }
            })
        }

        val sysPrompt = """
            You are an expert movie subtitle translator.
            Translate every entry in "lines" from the spoken language into natural, concise, fluent Arabic movie subtitles (فصحى بسيطة مناسبة لترجمة الأفلام).
            Keep each subtitle easy to read fast on screen. Use "previous_context" ONLY to resolve pronouns and tone; do NOT include it in your output.
            Return ONLY valid JSON matching exactly:
            {"translations": [{"id": 0, "ar": "النص المترجم"}]}
        """.trimIndent()

        val requestJson = JsonObject().apply {
            addProperty("model", llmModel)
            addProperty("temperature", 0.15)
            add("response_format", JsonObject().apply { addProperty("type", "json_object") })
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "system")
                    addProperty("content", sysPrompt)
                })
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", payload.toString())
                })
            })
        }

        val request = Request.Builder()
            .url("https://api.groq.com/openai/v1/chat/completions")
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(requestJson.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val (code, body) = executeWithRetry(request)
        if (code !in 200..299) {
            throw ApiException(code, "خطأ من Groq Translation ($code): ${extractErrorMessage(body)}")
        }

        val root = JsonParser.parseString(body).asJsonObject
        val content = root.getAsJsonArray("choices")
            ?.firstOrNull()?.asJsonObject
            ?.getAsJsonObject("message")
            ?.get("content")?.asString
            ?: return emptyMap()

        val cleanJson = stripMarkdownFences(content)
        val parsed = JsonParser.parseString(cleanJson).asJsonObject
        val arr = parsed.getAsJsonArray("translations") ?: return emptyMap()

        val map = mutableMapOf<Int, String>()
        for (item in arr) {
            val obj = item.asJsonObject
            val id = obj.get("id")?.takeIf { !it.isJsonNull }?.asInt ?: continue
            val ar = obj.get("ar")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            if (ar.isNotBlank()) map[id] = ar
        }
        return map
    }

    private suspend fun executeWithRetry(request: Request): Pair<Int, String> {
        var result = HttpClientProvider.client.awaitTextResponse(request)
        if (result.first == 429 || result.first == 503) {
            delay(2_200L)
            result = HttpClientProvider.client.awaitTextResponse(request)
        }
        return result
    }

    private fun stripMarkdownFences(raw: String): String {
        return raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
    }

    private fun extractErrorMessage(body: String): String {
        return runCatching {
            JsonParser.parseString(body).asJsonObject
                .getAsJsonObject("error")
                ?.get("message")?.asString
        }.getOrNull() ?: body.take(160)
    }
}