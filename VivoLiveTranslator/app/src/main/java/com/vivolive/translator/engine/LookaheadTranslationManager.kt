package com.vivolive.translator.engine

import android.content.Context
import android.net.Uri
import com.vivolive.translator.ai.ApiException
import com.vivolive.translator.ai.GeminiTranslationEngine
import com.vivolive.translator.ai.GroqTranslationEngine
import com.vivolive.translator.ai.TranslationEngine
import com.vivolive.translator.audio.AudioChunkExtractor
import com.vivolive.translator.audio.UnsupportedAudioTrackException
import com.vivolive.translator.config.AppPrefs
import com.vivolive.translator.config.EngineType
import com.vivolive.translator.model.SubtitleTimelineStore
import com.vivolive.translator.model.TranslationStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class LookaheadTranslationManager(
    private val context: Context,
    private val videoUri: Uri,
    private val prefs: AppPrefs,
    val timelineStore: SubtitleTimelineStore,
    private val positionProvider: () -> Long,
    private val durationProvider: () -> Long
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _status = MutableStateFlow(TranslationStatus("جاري التجهيز..."))
    val status: StateFlow<TranslationStatus> = _status.asStateFlow()

    private val completedChunks = ConcurrentHashMap.newKeySet<Int>()
    private val failedAttempts = ConcurrentHashMap<Int, Int>()

    private var workerJob: Job? = null
    private var isLiveEnabled = true
    private var detectedLanguageLabel = ""
    private var lastWorkerStartChunk = -1

    fun start() {
        if (!isLiveEnabled) return
        if (!prefs.hasValidKey()) {
            _status.value = TranslationStatus(
                message = "اضبط مفتاح الـ API من الإعدادات لتفعيل الترجمة",
                isError = true
            )
            return
        }
        if (workerJob?.isActive == true) return
        launchWorker()
    }

    fun setEnabled(enabled: Boolean) {
        isLiveEnabled = enabled
        if (!enabled) {
            workerJob?.cancel()
            workerJob = null
            _status.value = TranslationStatus("الترجمة الفورية متوقفة", detectedLanguage = detectedLanguageLabel)
        } else {
            start()
        }
    }

    fun onPlayerSeek(newPositionMs: Long) {
        if (!isLiveEnabled || !prefs.hasValidKey()) return
        val chunkMs = prefs.chunkDurationSec * 1000L
        val targetChunk = (newPositionMs.coerceAtLeast(0L) / chunkMs).toInt()
        if (!completedChunks.contains(targetChunk) && targetChunk != lastWorkerStartChunk) {
            workerJob?.cancel()
            workerJob = null
            launchWorker()
        }
    }

    fun release() {
        workerJob?.cancel()
        scope.cancel()
        cleanupCacheFiles()
    }

    private fun launchWorker() {
        val engine = buildEngine()
        val chunkDurationMs = prefs.chunkDurationSec * 1000L
        val lookaheadCount = prefs.lookaheadChunks

        workerJob = scope.launch {
            while (isActive && isLiveEnabled) {
                val totalDurationMs = durationProvider()
                if (totalDurationMs <= 0L) {
                    _status.value = TranslationStatus("في انتظار بيانات الفيديو...", isProcessing = true)
                    delay(400L)
                    continue
                }

                val currentPosMs = positionProvider().coerceAtLeast(0L)
                val currentChunk = (currentPosMs / chunkDurationMs).toInt()
                lastWorkerStartChunk = currentChunk

                val maxChunk = ((totalDurationMs - 1L) / chunkDurationMs).toInt().coerceAtLeast(0)
                val windowEnd = (currentChunk + lookaheadCount).coerceAtMost(maxChunk)

                var nextChunkToProcess: Int? = null
                for (c in currentChunk..windowEnd) {
                    val tries = failedAttempts[c] ?: 0
                    if (!completedChunks.contains(c) && tries < 2) {
                        nextChunkToProcess = c
                        break
                    }
                }

                if (nextChunkToProcess == null) {
                    val bufferedUntil = computeBufferedUntil(currentChunk, chunkDurationMs, totalDurationMs)
                    _status.value = TranslationStatus(
                        message = "متزامن ومستعد (مخزون حتى ${formatShortTime(bufferedUntil)})",
                        detectedLanguage = detectedLanguageLabel,
                        bufferedUntilMs = bufferedUntil,
                        isProcessing = false
                    )
                    delay(900L)
                    continue
                }

                val chunkIdx = nextChunkToProcess
                val startMs = chunkIdx * chunkDurationMs
                val clipDurationMs = (totalDurationMs - startMs).coerceIn(500L, chunkDurationMs)

                _status.value = TranslationStatus(
                    message = "ترجمة استباقية (${formatShortTime(startMs)})...",
                    detectedLanguage = detectedLanguageLabel,
                    isProcessing = true
                )

                val tempWav = File(context.cacheDir, "chunk_${chunkIdx}.wav")
                try {
                    val extracted = AudioChunkExtractor.extractChunkToWav(
                        context = context,
                        videoUri = videoUri,
                        startMs = startMs,
                        durationMs = clipDurationMs,
                        outWavFile = tempWav
                    )

                    if (extracted.isSilent || extracted.wavFile == null) {
                        completedChunks.add(chunkIdx)
                    } else {
                        val contextLines = timelineStore.getRecentContextBefore(startMs, limit = 2)
                        val result = engine.translateChunk(
                            wavFile = extracted.wavFile,
                            chunkStartMs = extracted.actualStartMs,
                            previousContextLines = contextLines
                        )

                        if (result.detectedLanguage.isNotBlank() && result.detectedLanguage != "none") {
                            detectedLanguageLabel = result.detectedLanguage
                        }

                        timelineStore.replaceRange(
                            rangeStartMs = startMs,
                            rangeEndMs = startMs + chunkDurationMs,
                            newCues = result.cues
                        )
                        completedChunks.add(chunkIdx)
                        failedAttempts.remove(chunkIdx)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (unsupported: UnsupportedAudioTrackException) {
                    _status.value = TranslationStatus(
                        message = unsupported.message ?: "صيغة الصوت غير مدعومة",
                        isError = true
                    )
                    break
                } catch (apiEx: ApiException) {
                    if (apiEx.httpCode == 401 || apiEx.httpCode == 403) {
                        _status.value = TranslationStatus(
                            message = "مفتاح الـ API مرفوض (${apiEx.httpCode}) — راجع الإعدادات",
                            isError = true
                        )
                        break
                    }
                    val count = (failedAttempts[chunkIdx] ?: 0) + 1
                    failedAttempts[chunkIdx] = count
                    _status.value = TranslationStatus(
                        message = "تأخير مؤقت من الخادم (${apiEx.httpCode})، جاري المحاولة...",
                        detectedLanguage = detectedLanguageLabel,
                        isError = true
                    )
                    delay(3_000L)
                } catch (t: Throwable) {
                    val count = (failedAttempts[chunkIdx] ?: 0) + 1
                    failedAttempts[chunkIdx] = count
                    _status.value = TranslationStatus(
                        message = "تعذر الاتصال: ${t.localizedMessage ?: "خطأ شبكة"}",
                        detectedLanguage = detectedLanguageLabel,
                        isError = true
                    )
                    delay(3_500L)
                } finally {
                    runCatching { if (tempWav.exists()) tempWav.delete() }
                }
            }
        }
    }

    private fun buildEngine(): TranslationEngine {
        return when (prefs.engineType) {
            EngineType.GROQ -> GroqTranslationEngine(
                apiKey = prefs.groqApiKey,
                llmModel = prefs.groqLlmModel
            )
            EngineType.GEMINI -> GeminiTranslationEngine(
                apiKey = prefs.geminiApiKey,
                model = prefs.geminiModel
            )
        }
    }

    private fun computeBufferedUntil(startChunk: Int, chunkDurationMs: Long, totalDurationMs: Long): Long {
        var c = startChunk
        while (completedChunks.contains(c)) {
            c++
        }
        return (c * chunkDurationMs).coerceAtMost(totalDurationMs)
    }

    private fun formatShortTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return "%02d:%02d".format(min, sec)
    }

    private fun cleanupCacheFiles() {
        runCatching {
            context.cacheDir.listFiles()?.forEach { file ->
                if (file.name.startsWith("chunk_") && file.name.endsWith(".wav")) {
                    file.delete()
                }
            }
        }
    }
}