package com.vivolive.translator.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlin.math.sqrt

data class ExtractedAudioChunk(
    val wavFile: File?,
    val actualStartMs: Long,
    val durationMs: Long,
    val isSilent: Boolean
)

class UnsupportedAudioTrackException(message: String) : Exception(message)

object AudioChunkExtractor {

    private const val TARGET_SAMPLE_RATE = 16_000
    private const val SILENCE_RMS_THRESHOLD = 55.0

    suspend fun extractChunkToWav(
        context: Context,
        videoUri: Uri,
        startMs: Long,
        durationMs: Long,
        outWavFile: File
    ): ExtractedAudioChunk = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null

        try {
            extractor.setDataSource(context, videoUri, null)

            var selectedTrack = -1
            var selectedFormat: MediaFormat? = null
            var lastCodecError: Throwable? = null

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    try {
                        val candidate = MediaCodec.createDecoderByType(mime)
                        candidate.configure(format, null, null, 0)
                        decoder = candidate
                        selectedTrack = i
                        selectedFormat = format
                        break
                    } catch (t: Throwable) {
                        lastCodecError = t
                    }
                }
            }

            if (selectedTrack < 0 || decoder == null || selectedFormat == null) {
                val detail = lastCodecError?.localizedMessage ?: "لم يتم العثور على مسار صوتي مدعوم في ملف الفيديو"
                throw UnsupportedAudioTrackException("صيغة الصوت غير مدعومة على هذا الجهاز ($detail)")
            }

            extractor.selectTrack(selectedTrack)

            val startUs = startMs.coerceAtLeast(0L) * 1000L
            val endUs = (startMs + durationMs).coerceAtLeast(0L) * 1000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            decoder.start()

            var outputSampleRate = if (selectedFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                selectedFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                48_000
            }
            var outputChannelCount = if (selectedFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                selectedFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else {
                2
            }
            var outputPcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            val monoSamples = ShortGrowableBuffer(outputSampleRate * (durationMs / 1000).toInt().coerceAtLeast(1))
            val bufferInfo = MediaCodec.BufferInfo()
            val timeoutUs = 10_000L

            var inputDone = false
            var sendEosNext = false
            var outputDone = false
            var firstKeptPtsUs = -1L

            while (!outputDone) {
                coroutineContext.ensureActive()

                if (!inputDone) {
                    val inputIndex = decoder.dequeueInputBuffer(timeoutUs)
                    if (inputIndex >= 0) {
                        val inputBuf = decoder.getInputBuffer(inputIndex)
                        if (inputBuf != null) {
                            if (sendEosNext) {
                                decoder.queueInputBuffer(
                                    inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val sampleSize = extractor.readSampleData(inputBuf, 0)
                                if (sampleSize < 0) {
                                    decoder.queueInputBuffer(
                                        inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    inputDone = true
                                } else {
                                    val sampleTimeUs = extractor.sampleTime
                                    decoder.queueInputBuffer(inputIndex, 0, sampleSize, sampleTimeUs, 0)
                                    if (sampleTimeUs > endUs + 200_000L) {
                                        sendEosNext = true
                                    }
                                    extractor.advance()
                                }
                            }
                        }
                    }
                }

                val outputIndex = decoder.dequeueOutputBuffer(bufferInfo, timeoutUs)
                when {
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = decoder.outputFormat
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            outputSampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            outputChannelCount = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            outputPcmEncoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }

                    outputIndex >= 0 -> {
                        val outBuf = decoder.getOutputBuffer(outputIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            val ptsUs = bufferInfo.presentationTimeUs
                            if (ptsUs >= startUs && ptsUs <= endUs) {
                                if (firstKeptPtsUs < 0L) {
                                    firstKeptPtsUs = ptsUs
                                }
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                appendDownmixedMono(
                                    outBuf,
                                    outputChannelCount,
                                    outputPcmEncoding,
                                    monoSamples
                                )
                            }
                        }
                        decoder.releaseOutputBuffer(outputIndex, false)

                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (isEos || bufferInfo.presentationTimeUs > endUs) {
                            outputDone = true
                        }
                    }
                }
            }

            val actualStartMs = if (firstKeptPtsUs >= 0L) firstKeptPtsUs / 1000L else startMs

            if (monoSamples.size == 0) {
                return@withContext ExtractedAudioChunk(
                    wavFile = null,
                    actualStartMs = actualStartMs,
                    durationMs = 0L,
                    isSilent = true
                )
            }

            val resampled = resampleLinear(monoSamples.data, monoSamples.size, outputSampleRate, TARGET_SAMPLE_RATE)
            val actualDurationMs = (resampled.size * 1000L) / TARGET_SAMPLE_RATE

            if (computeRms(resampled) < SILENCE_RMS_THRESHOLD) {
                return@withContext ExtractedAudioChunk(
                    wavFile = null,
                    actualStartMs = actualStartMs,
                    durationMs = actualDurationMs,
                    isSilent = true
                )
            }

            writeWav16kMono(outWavFile, resampled)

            ExtractedAudioChunk(
                wavFile = outWavFile,
                actualStartMs = actualStartMs,
                durationMs = actualDurationMs,
                isSilent = false
            )
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun appendDownmixedMono(
        buffer: ByteBuffer,
        channels: Int,
        pcmEncoding: Int,
        dest: ShortGrowableBuffer
    ) {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val floatBuf = buffer.asFloatBuffer()
            val frameCount = floatBuf.remaining() / channels
            for (f in 0 until frameCount) {
                var sum = 0f
                for (c in 0 until channels) {
                    sum += floatBuf.get()
                }
                val avg = (sum / channels).coerceIn(-1f, 1f)
                dest.add((avg * 32767f).toInt().toShort())
            }
        } else {
            val shortBuf = buffer.asShortBuffer()
            val frameCount = shortBuf.remaining() / channels
            for (f in 0 until frameCount) {
                var sum = 0
                for (c in 0 until channels) {
                    sum += shortBuf.get().toInt()
                }
                dest.add((sum / channels).coerceIn(-32768, 32767).toShort())
            }
        }
    }

    private fun resampleLinear(
        input: ShortArray,
        inputLength: Int,
        srcRate: Int,
        dstRate: Int
    ): ShortArray {
        if (srcRate == dstRate || inputLength <= 1) {
            return input.copyOf(inputLength)
        }
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLength = (inputLength / ratio).toInt().coerceAtLeast(1)
        val out = ShortArray(outLength)
        for (i in 0 until outLength) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, inputLength - 1)
            val idx1 = (idx0 + 1).coerceAtMost(inputLength - 1)
            val frac = srcPos - idx0
            val s = input[idx0] + (input[idx1] - input[idx0]) * frac
            out[i] = s.toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    private fun computeRms(samples: ShortArray): Double {
        if (samples.isEmpty()) return 0.0
        var sumSq = 0.0
        for (s in samples) {
            val d = s.toDouble()
            sumSq += d * d
        }
        return sqrt(sumSq / samples.size)
    }

    private fun writeWav16kMono(file: File, samples: ShortArray) {
        val dataByteSize = samples.size * 2
        val totalFileSizeMinus8 = 36 + dataByteSize
        val byteRate = TARGET_SAMPLE_RATE * 2

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalFileSizeMinus8)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1.toShort())
            putShort(1.toShort())
            putInt(TARGET_SAMPLE_RATE)
            putInt(byteRate)
            putShort(2.toShort())
            putShort(16.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataByteSize)
        }

        val pcmBytes = ByteBuffer.allocate(dataByteSize).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) {
            pcmBytes.putShort(s)
        }

        FileOutputStream(file).use { fos ->
            fos.write(header.array())
            fos.write(pcmBytes.array())
        }
    }

    private class ShortGrowableBuffer(initialCapacity: Int) {
        var data = ShortArray(initialCapacity.coerceAtLeast(4096))
            private set
        var size = 0
            private set

        fun add(value: Short) {
            if (size >= data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = value
        }
    }
}