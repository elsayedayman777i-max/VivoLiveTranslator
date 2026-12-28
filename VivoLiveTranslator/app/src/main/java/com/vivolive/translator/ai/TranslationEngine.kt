package com.vivolive.translator.ai

import com.vivolive.translator.model.SubtitleCue
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class TranslationResult(
    val cues: List<SubtitleCue>,
    val detectedLanguage: String
)

class ApiException(val httpCode: Int, message: String) : Exception(message)

interface TranslationEngine {
    suspend fun translateChunk(
        wavFile: File,
        chunkStartMs: Long,
        previousContextLines: List<String>
    ): TranslationResult
}

object HttpClientProvider {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(35, TimeUnit.SECONDS)
            .readTimeout(50, TimeUnit.SECONDS)
            .build()
    }
}

suspend fun OkHttpClient.awaitTextResponse(request: Request): Pair<Int, String> =
    suspendCancellableCoroutine { cont ->
        val call = newCall(request)
        cont.invokeOnCancellation { call.cancel() }

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { res ->
                    val code = res.code
                    val body = res.body?.string().orEmpty()
                    if (cont.isActive) cont.resume(code to body)
                }
            }
        })
    }