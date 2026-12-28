package com.vivolive.translator.ai

import android.util.Base64
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.vivolive.translator.model.SubtitleCue
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

class GeminiTranslationEngine(
    private val apiKey: String,
    private val model: String
) : TranslationEngine {

    override suspend fun translateChunk(
        wavFile: File,
        chunkStartMs: Long,
        previousContextLines: List<String>
    ): TranslationResult {
        val base64Audio = Base64.encodeToString(wavFile.readBytes(), Base64.NO_WRAP)

        val contextNote = if (previousContextLines.isEmpty()) {
            "None"
        } else {
            previousContextLines.joinToString(" | ")
        }

        val prompt = """
            Listen to this movie audio clip carefully.
            1. Detect whatever language is spoken in the speech.
            2. Transcribe and translate every spoken dialogue line into concise, natural Arabic movie subtitles.
            3. Ignore background music, silence, and sound effects. Do not invent dialogue.
            4. Previous context (for pronouns/tone only, do NOT include in output): $contextNote
            Return ONLY valid JSON:
            {
              "detected_language": "language_name",
              "cues": [
                {"start_sec": 0.4, "end_sec": 2.9, "ar": "النص العربي", "src": "original text"}
              ]
            }
            If there is no speech, return {"detected_language": "none", "cues": []}.
        """.trimIndent()

        val bodyJson = JsonObject().apply {
            add("contents", JsonArray().apply {
                add(JsonObject().apply {
                    add("parts", JsonArray().apply {
                        add(JsonObject().apply {
                            add("inline_data", JsonObject().apply {
                                addProperty("mime_type", "audio/wav")
                                addProperty("data", base64Audio)
                            })
                        })
                        add(JsonObject().apply {
                            addProperty("text", prompt)
                        })
                    })
                })
            })
            add("generationConfig", JsonObject().apply {
                addProperty("temperature", 0.1)
                addProperty("responseMimeType", "application/json")
            })
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
            .build()

        var (code, respBody) = HttpClientProvider.client.awaitTextResponse(request)
        if (code == 429 || code == 503) {
            delay(2_200L)
            val retry = HttpClientProvider.client.awaitTextResponse(request)
            code = retry.first
            respBody = retry.second
        }

        if (code !in 200..299) {
            throw ApiException(code, "خطأ من Gemini ($code): ${respBody.take(180)}")
        }

        val root = JsonParser.parseString(respBody).asJsonObject
        val text = root.getAsJsonArray("candidates")
            ?.firstOrNull()?.asJsonObject
            ?.getAsJsonObject("content")
            ?.getAsJsonArray("parts")
            ?.firstOrNull()?.asJsonObject
            ?.get("text")?.asString
            ?: return TranslationResult(emptyList(), "")

        val clean = text.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val parsed = JsonParser.parseString(clean).asJsonObject
        val lang = parsed.get("detected_language")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        val arr = parsed.getAsJsonArray("cues") ?: return TranslationResult(emptyList(), lang)

        val cues = mutableListOf<SubtitleCue>()
        for (i in 0 until arr.size()) {
            val obj = arr[i].asJsonObject
            val ar = obj.get("ar")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
            if (ar.isBlank()) continue
            val src = obj.get("src")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
            val startSec = (obj.get("start_sec")?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0).coerceAtLeast(0.0)
            val endSec = (obj.get("end_sec")?.takeIf { !it.isJsonNull }?.asDouble ?: (startSec + 2.5))
                .coerceAtLeast(startSec + 0.8)

            cues.add(
                SubtitleCue(
                    id = "gem_${chunkStartMs}_$i",
                    startMs = chunkStartMs + (startSec * 1000.0).toLong(),
                    endMs = chunkStartMs + (endSec * 1000.0).toLong(),
                    textAr = "\u200F$ar",
                    sourceText = src,
                    detectedLang = lang
                )
            )
        }
        return TranslationResult(cues, lang)
    }
}