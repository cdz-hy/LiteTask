package com.litetask.app.data.speech

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.litetask.app.util.AppLocaleManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/**
 * MiMo-V2.5-ASR 语音识别服务提供者。
 *
 * 针对 MiMo-V2.5-ASR 端到端上下文感知语音识别特性进行了专门优化：
 * 1. 录音过程中采用轻量 RMS VAD + 整句增量重传预览（覆盖更新而非 3 秒机械切段拼接），避免一句话被多个句号截断；
 * 2. 长语音（>30s 且自然停顿，或接近单次上限）才在静音停顿处切段提交；
 * 3. 停止录音时执行一次完整的终稿识别，保证尾音不丢失且标点自然连贯；
 * 4. 按语言环境显式指定 `asr_options.language`（中文场景使用 `"zh"`），并清理异常标点幻觉。
 */
class MimoAsrProvider @Inject constructor(
    @ApplicationContext private val appContext: Context
) : SpeechProvider {

    companion object {
        const val PROVIDER_ID = "mimo-asr"
        const val FIELD_BASE_URL = "baseUrl"
        const val FIELD_API_KEY = "apiKey"
        private const val TAG = "MimoAsr"

        private const val DEFAULT_BASE_URL = "https://api.xiaomimimo.com/v1"
        private const val MODEL = "mimo-v2.5-asr"
        private const val SAMPLE_RATE = MimoAsrAudioSupport.SAMPLE_RATE
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val BITS_PER_SAMPLE = MimoAsrAudioSupport.BITS_PER_SAMPLE
        private const val NUM_CHANNELS = MimoAsrAudioSupport.NUM_CHANNELS
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private val recordingActive = AtomicBoolean(false)
    private val audioRecordLock = Any()
    private var audioRecord: AudioRecord? = null

    override fun getProviderId() = PROVIDER_ID
    override fun getProviderName() = "MiMo ASR"
    override fun getDescription() =
        if (AppLocaleManager.isChinese()) "小米 MiMo-V2.5 语音识别" else "Xiaomi MiMo-V2.5 ASR"
    override fun getRequiredCredentials(): List<CredentialField> {
        val isZh = AppLocaleManager.isChinese()
        return listOf(
            CredentialField(
                FIELD_BASE_URL,
                "Base URL",
                false,
                false,
                if (isZh) "默认: $DEFAULT_BASE_URL" else "Default: $DEFAULT_BASE_URL"
            ),
            CredentialField(FIELD_API_KEY, "API Key", true, true, "MiMo API Key")
        )
    }

    override fun startRecognition(credentials: Map<String, String>): Flow<SpeechRecognitionResult> =
        startRecognitionInternal(credentials)

    private fun startRecognitionInternal(credentials: Map<String, String>): Flow<SpeechRecognitionResult> = callbackFlow {
        val baseUrl = credentials[FIELD_BASE_URL]?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_URL
        val apiKey = credentials[FIELD_API_KEY] ?: ""

        if (apiKey.isBlank()) {
            val msg = if (AppLocaleManager.isChinese()) "请配置 API Key" else "Please configure API Key"
            trySend(SpeechRecognitionResult.Error("CONFIG", msg))
            close()
            return@callbackFlow
        }

        recordingActive.set(true)
        val isClosed = AtomicBoolean(false)
        val finalEmitted = AtomicBoolean(false)
        val latestPreviewToken = AtomicLong(0L)
        val recognitionExecutor = Executors.newSingleThreadExecutor()
        val stateLock = Any()
        val committedSegments = mutableListOf<String>()
        var activeDraftText = ""
        var activeDraftSourceBytes = 0

        trySend(SpeechRecognitionResult.Started)

        fun buildCurrentFullText(): String = synchronized(stateLock) {
            MimoAsrAudioSupport.stitchTranscriptSegments(committedSegments, activeDraftText)
        }

        fun recognizePcmCleanly(pcmData: ByteArray, allowFallbackRaw: Boolean): String {
            val trimmed = MimoAsrAudioSupport.trimLeadingTrailingSilence(pcmData)
            val effectivePcm = when {
                trimmed.isNotEmpty() && MimoAsrAudioSupport.hasMeaningfulSpeech(trimmed) -> trimmed
                allowFallbackRaw && pcmData.size >= MimoAsrAudioSupport.BYTES_PER_SECOND / 4 &&
                    MimoAsrAudioSupport.hasMeaningfulSpeech(
                        pcm = pcmData,
                        threshold = MimoAsrAudioSupport.RMS_SPEECH_THRESHOLD * 0.65,
                        minActiveFrames = 1
                    ) -> pcmData
                else -> return ""
            }

            val chunks = MimoAsrAudioSupport.splitPcmAtSilenceBoundaries(effectivePcm)
            if (chunks.isEmpty()) return ""

            val recognizedParts = mutableListOf<String>()
            for (chunk in chunks) {
                if (isClosed.get()) return ""
                val wavData = convertPcmToWav(chunk)
                val raw = recognizeAudio(wavData, baseUrl, apiKey)
                val cleaned = raw?.let { MimoAsrAudioSupport.cleanTranscriptText(it) }.orEmpty()
                if (cleaned.isNotEmpty()) {
                    recognizedParts.add(cleaned)
                }
            }
            return MimoAsrAudioSupport.stitchTranscriptSegments(recognizedParts)
        }

        fun submitPreview(utteranceSnapshot: ByteArray) {
            if (utteranceSnapshot.isEmpty() || isClosed.get() || !recordingActive.get()) return
            val token = latestPreviewToken.incrementAndGet()
            val snapshotSize = utteranceSnapshot.size
            recognitionExecutor.submit {
                if (isClosed.get() || !recordingActive.get() || token != latestPreviewToken.get()) {
                    return@submit
                }
                try {
                    val cleaned = recognizePcmCleanly(utteranceSnapshot, allowFallbackRaw = false)
                    if (isClosed.get() || token != latestPreviewToken.get()) return@submit
                    if (cleaned.isNotEmpty()) {
                        val merged = synchronized(stateLock) {
                            activeDraftText = cleaned
                            activeDraftSourceBytes = snapshotSize
                            MimoAsrAudioSupport.stitchTranscriptSegments(committedSegments, activeDraftText)
                        }
                        if (!isClosed.get()) {
                            trySend(SpeechRecognitionResult.PartialResult(merged))
                        }
                    }
                } catch (e: AuthErrorException) {
                    Log.e(TAG, "Preview auth error", e)
                    if (!isClosed.get()) {
                        val fallback = if (AppLocaleManager.isChinese()) "API Key 无效" else "Invalid API Key"
                        trySend(SpeechRecognitionResult.Error("AUTH", e.message ?: fallback))
                        close()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Preview recognition error", e)
                }
            }
        }

        fun submitCommittedSegment(segmentPcm: ByteArray) {
            if (segmentPcm.isEmpty() || isClosed.get()) return
            // 使之前针对该段缓存的旧预览任务失效，避免乱序覆盖
            latestPreviewToken.incrementAndGet()
            recognitionExecutor.submit {
                if (isClosed.get()) return@submit
                try {
                    val cleaned = recognizePcmCleanly(segmentPcm, allowFallbackRaw = true)
                    val merged = synchronized(stateLock) {
                        if (cleaned.isNotEmpty()) {
                            committedSegments.add(cleaned)
                        }
                        activeDraftText = ""
                        activeDraftSourceBytes = 0
                        MimoAsrAudioSupport.stitchTranscriptSegments(committedSegments, activeDraftText)
                    }
                    if (!isClosed.get() && merged.isNotEmpty()) {
                        trySend(SpeechRecognitionResult.PartialResult(merged))
                    }
                } catch (e: AuthErrorException) {
                    Log.e(TAG, "Commit segment auth error", e)
                    if (!isClosed.get()) {
                        val fallback = if (AppLocaleManager.isChinese()) "API Key 无效" else "Invalid API Key"
                        trySend(SpeechRecognitionResult.Error("AUTH", e.message ?: fallback))
                        close()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Commit segment recognition error", e)
                }
            }
        }

        val recordingThread = Thread {
            val activeUtterancePcm = ByteArrayOutputStream()
            var utteranceStartMs: Long
            var firstSpeechTimeMs = 0L
            var lastSpeechTimeMs = 0L
            var lastPreviewSubmitMs: Long
            var lastPreviewSubmittedBytes = 0
            var consecutiveSpeechReads = 0
            var utteranceHasSpeech = false
            var audioInitFailed = false

            try {
                val bufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
                    .coerceAtLeast(4096)

                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE, CHANNEL, ENCODING, bufferSize
                )

                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    audioInitFailed = true
                    try {
                        recorder.release()
                    } catch (_: Exception) {}
                    val msg = if (AppLocaleManager.isChinese()) "音频录制初始化失败" else "Audio recorder initialization failed"
                    trySend(SpeechRecognitionResult.Error("AUDIO", msg))
                    close()
                    return@Thread
                }

                synchronized(audioRecordLock) {
                    audioRecord = recorder
                }
                recorder.startRecording()

                val readBuffer = ByteArray(1024) // 约 32ms/帧
                val startNow = System.currentTimeMillis()
                utteranceStartMs = startNow
                lastPreviewSubmitMs = startNow

                while (recordingActive.get() && !isClosed.get()) {
                    val read = try {
                        recorder.read(readBuffer, 0, readBuffer.size)
                    } catch (_: Exception) {
                        -1
                    }
                    if (read <= 0) {
                        if (!recordingActive.get() || isClosed.get()) break
                        continue
                    }

                    val now = System.currentTimeMillis()
                    activeUtterancePcm.write(readBuffer, 0, read)

                    val frameRms = MimoAsrAudioSupport.computePcm16Rms(readBuffer, 0, read)
                    if (frameRms >= MimoAsrAudioSupport.RMS_SPEECH_THRESHOLD) {
                        consecutiveSpeechReads++
                        lastSpeechTimeMs = now
                        if (consecutiveSpeechReads >= 2) {
                            if (!utteranceHasSpeech) {
                                utteranceHasSpeech = true
                                firstSpeechTimeMs = now
                            }
                        }
                    } else {
                        consecutiveSpeechReads = 0
                    }

                    val activeDurationMs = now - utteranceStartMs
                    val silenceDurationMs = if (lastSpeechTimeMs > 0L) now - lastSpeechTimeMs else 0L
                    val speechElapsedMs = if (firstSpeechTimeMs > 0L) now - firstSpeechTimeMs else 0L
                    val sinceLastPreviewMs = now - lastPreviewSubmitMs
                    val currentBytes = activeUtterancePcm.size()

                    // 1) 超长语音自然停顿，或接近单次上传安全上限时提交当前段落
                    val shouldCommitLongUtterance = utteranceHasSpeech && (
                        (activeDurationMs >= MimoAsrAudioSupport.COMMIT_LONG_UTTERANCE_MS &&
                            silenceDurationMs >= MimoAsrAudioSupport.COMMIT_PAUSE_MS) ||
                            activeDurationMs >= MimoAsrAudioSupport.HARD_COMMIT_UTTERANCE_MS
                        )

                    if (shouldCommitLongUtterance) {
                        val segment = activeUtterancePcm.toByteArray()
                        activeUtterancePcm.reset()
                        utteranceStartMs = now
                        firstSpeechTimeMs = 0L
                        lastSpeechTimeMs = 0L
                        lastPreviewSubmitMs = now
                        lastPreviewSubmittedBytes = 0
                        consecutiveSpeechReads = 0
                        utteranceHasSpeech = false
                        submitCommittedSegment(segment)
                        continue
                    }

                    // 2) 整句实时预览：在自然停顿或连续说话一定时长后，上传当前完整语句并覆盖刷新预览
                    val hasNewAudioSincePreview = currentBytes > lastPreviewSubmittedBytes + (MimoAsrAudioSupport.BYTES_PER_SECOND / 3)
                    if (utteranceHasSpeech && hasNewAudioSincePreview) {
                        val pauseTrigger = silenceDurationMs >= MimoAsrAudioSupport.PREVIEW_PAUSE_TRIGGER_MS &&
                            speechElapsedMs >= MimoAsrAudioSupport.PREVIEW_MIN_SPEECH_MS &&
                            sinceLastPreviewMs >= MimoAsrAudioSupport.PREVIEW_MIN_INTERVAL_MS
                        val continuousTrigger = sinceLastPreviewMs >= MimoAsrAudioSupport.PREVIEW_MAX_CONTINUOUS_MS &&
                            currentBytes >= MimoAsrAudioSupport.BYTES_PER_SECOND

                        if (pauseTrigger || continuousTrigger) {
                            lastPreviewSubmitMs = now
                            lastPreviewSubmittedBytes = currentBytes
                            submitPreview(activeUtterancePcm.toByteArray())
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Recording error", e)
                if (!isClosed.get()) {
                    val fallback = if (AppLocaleManager.isChinese()) "录音异常" else "Recording error"
                    trySend(SpeechRecognitionResult.Error("RECORD", e.message ?: fallback))
                }
            } finally {
                stopAudioCapture()
                if (!isClosed.get() && !audioInitFailed) {
                    val remainingPcm = activeUtterancePcm.toByteArray()
                    // 取消队列中尚未开始的旧预览，直接执行一次完整终稿识别
                    latestPreviewToken.incrementAndGet()
                    recognitionExecutor.submit {
                        if (isClosed.get()) return@submit
                        try {
                            val alreadyUpToDate = synchronized(stateLock) {
                                activeDraftText.isNotBlank() &&
                                    remainingPcm.size <= activeDraftSourceBytes + (MimoAsrAudioSupport.BYTES_PER_SECOND / 4)
                            }
                            if (!alreadyUpToDate && remainingPcm.isNotEmpty()) {
                                val finalDraft = recognizePcmCleanly(remainingPcm, allowFallbackRaw = true)
                                if (finalDraft.isNotEmpty()) {
                                    synchronized(stateLock) {
                                        activeDraftText = finalDraft
                                        activeDraftSourceBytes = remainingPcm.size
                                    }
                                }
                            }
                        } catch (e: AuthErrorException) {
                            Log.e(TAG, "Final pass auth error", e)
                            if (!isClosed.get()) {
                                finalEmitted.set(true)
                                val fallback = if (AppLocaleManager.isChinese()) "API Key 无效" else "Invalid API Key"
                                trySend(SpeechRecognitionResult.Error("AUTH", e.message ?: fallback))
                                close()
                                return@submit
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Final pass recognition error", e)
                        }

                        if (!isClosed.get() && finalEmitted.compareAndSet(false, true)) {
                            trySend(SpeechRecognitionResult.FinalResult(buildCurrentFullText()))
                            close()
                        }
                    }

                    recognitionExecutor.shutdown()
                    try {
                        recognitionExecutor.awaitTermination(15, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {}

                    if (!isClosed.get() && finalEmitted.compareAndSet(false, true)) {
                        trySend(SpeechRecognitionResult.FinalResult(buildCurrentFullText()))
                        close()
                    }
                } else {
                    recognitionExecutor.shutdownNow()
                }
            }
        }

        recordingThread.start()

        awaitClose {
            isClosed.set(true)
            stopRecognition()
            recognitionExecutor.shutdownNow()
        }
    }

    /**
     * 将 PCM 数据转换为 WAV 格式
     */
    private fun convertPcmToWav(pcmData: ByteArray): ByteArray {
        val totalDataLen = pcmData.size + 36
        val byteRate = SAMPLE_RATE * NUM_CHANNELS * BITS_PER_SAMPLE / 8
        val blockAlign = NUM_CHANNELS * BITS_PER_SAMPLE / 8

        val baos = ByteArrayOutputStream(pcmData.size + 44)
        val dos = DataOutputStream(baos)

        dos.writeBytes("RIFF")
        dos.writeIntLE(totalDataLen)
        dos.writeBytes("WAVE")

        dos.writeBytes("fmt ")
        dos.writeIntLE(16)
        dos.writeShortLE(1)
        dos.writeShortLE(NUM_CHANNELS)
        dos.writeIntLE(SAMPLE_RATE)
        dos.writeIntLE(byteRate)
        dos.writeShortLE(blockAlign)
        dos.writeShortLE(BITS_PER_SAMPLE)

        dos.writeBytes("data")
        dos.writeIntLE(pcmData.size)
        dos.write(pcmData)

        dos.flush()
        return baos.toByteArray()
    }

    private fun recognizeAudio(wavData: ByteArray, baseUrl: String, apiKey: String): String? {
        val audioBase64 = Base64.getEncoder().encodeToString(wavData)
        val dataUrl = "data:audio/wav;base64,$audioBase64"
        val language = MimoAsrAudioSupport.resolveAsrLanguage(AppLocaleManager.displayLocale())

        val requestBody = JSONObject().apply {
            put("model", MODEL)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", JSONArray().apply {
                        put(JSONObject().apply {
                            put("type", "input_audio")
                            put("input_audio", JSONObject().apply {
                                put("data", dataUrl)
                            })
                        })
                    })
                })
            })
            put("asr_options", JSONObject().apply {
                put("language", language)
            })
            put("stream", false)
        }

        val url = "${baseUrl.trimEnd('/')}/chat/completions"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(requestBody.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return client.newCall(request).execute().use { response ->
            val responseBody = response.body?.string() ?: return null
            if (!response.isSuccessful) {
                Log.e(TAG, "API error: ${response.code} - $responseBody")
                val isZh = AppLocaleManager.isChinese()
                if (response.code == 401 || response.code == 403) {
                    val msg = when {
                        response.code == 401 && isZh -> "API Key 无效"
                        response.code == 401 -> "Invalid API Key"
                        isZh -> "API Key 权限不足"
                        else -> "Insufficient API Key permissions"
                    }
                    throw AuthErrorException(msg)
                }
                throw Exception(if (isZh) "API 请求失败: ${response.code}" else "API request failed: ${response.code}")
            }
            parseResponse(responseBody)
        }
    }

    private fun parseResponse(responseBody: String): String? {
        return try {
            val json = JSONObject(responseBody)
            val choices = json.optJSONArray("choices") ?: return null
            if (choices.length() == 0) return null

            val message = choices.getJSONObject(0).optJSONObject("message") ?: return null
            val content = message.optString("content", "")
            content.takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
        } catch (e: Exception) {
            Log.e(TAG, "Response parse error", e)
            null
        }
    }

    override fun stopRecognition() {
        recordingActive.set(false)
        stopAudioCapture()
    }

    private fun stopAudioCapture() {
        synchronized(audioRecordLock) {
            try {
                audioRecord?.stop()
            } catch (_: Exception) {}
            try {
                audioRecord?.release()
            } catch (_: Exception) {}
            audioRecord = null
        }
    }

    override suspend fun validateCredentials(credentials: Map<String, String>) =
        withContext(Dispatchers.IO) {
            try {
                val baseUrl = credentials[FIELD_BASE_URL]?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_URL
                val apiKey = credentials[FIELD_API_KEY] ?: ""

                if (apiKey.isBlank()) {
                    val msg = if (AppLocaleManager.isChinese()) "请输入 API Key" else "Please enter API Key"
                    return@withContext Result.failure(Exception(msg))
                }

                val testWavData = generateSilentWav(durationMs = 100)
                val audioBase64 = Base64.getEncoder().encodeToString(testWavData)
                val dataUrl = "data:audio/wav;base64,$audioBase64"

                val requestBody = JSONObject().apply {
                    put("model", MODEL)
                    put("messages", JSONArray().apply {
                        put(JSONObject().apply {
                            put("role", "user")
                            put("content", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("type", "input_audio")
                                    put("input_audio", JSONObject().apply {
                                        put("data", dataUrl)
                                    })
                                })
                            })
                        })
                    })
                    put("asr_options", JSONObject().apply {
                        put("language", MimoAsrAudioSupport.resolveAsrLanguage(AppLocaleManager.displayLocale()))
                    })
                }

                val url = "${baseUrl.trimEnd('/')}/chat/completions"
                val request = Request.Builder()
                    .url(url)
                    .addHeader("Authorization", "Bearer $apiKey")
                    .addHeader("api-key", apiKey)
                    .addHeader("Content-Type", "application/json")
                    .post(requestBody.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        Result.success(true)
                    } else {
                        val errorBody = response.body?.string() ?: ""
                        Log.e(TAG, "Validate error: ${response.code} - $errorBody")
                        val errorMsg = try {
                            val json = JSONObject(errorBody)
                            json.optJSONObject("error")?.optString("message") ?: json.optString("message")
                        } catch (_: Exception) { null }
                        val isZh = AppLocaleManager.isChinese()
                        val userMessage = when (response.code) {
                            401 -> if (isZh) "API Key 无效" else "Invalid API Key"
                            403 -> if (isZh) "API Key 权限不足" else "Insufficient API Key permissions"
                            404 -> if (isZh) "接口地址错误，请检查 Base URL" else "Endpoint not found. Please check Base URL"
                            429 -> if (isZh) "请求过于频繁，请稍后再试" else "Too many requests. Please try again later"
                            else -> errorMsg ?: if (isZh) "连接失败: ${response.code}" else "Connection failed: ${response.code}"
                        }
                        Result.failure(Exception(userMessage))
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Validate exception", e)
                val prefix = if (AppLocaleManager.isChinese()) "连接异常: " else "Connection error: "
                Result.failure(Exception("$prefix${e.message}"))
            }
        }

    /**
     * 离线音频文件转文字（输入为 16kHz 16-bit 单声道 PCM）：
     * - 180 秒以内整段一次性上传识别，完整保留上下文与自然标点；
     * - 超过 180 秒时自动在静音谷底切分，再统一清洗拼接。
     */
    suspend fun transcribePcm(pcmData: ByteArray, credentials: Map<String, String>): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val baseUrl = credentials[FIELD_BASE_URL]?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_URL
                val apiKey = credentials[FIELD_API_KEY] ?: ""
                val isZh = AppLocaleManager.isChinese()
                if (apiKey.isBlank()) {
                    return@withContext Result.failure(
                        Exception(if (isZh) "请配置 MiMo API Key" else "Please configure MiMo API Key")
                    )
                }
                if (pcmData.isEmpty()) {
                    return@withContext Result.failure(
                        Exception(if (isZh) "音频内容为空" else "Audio content is empty")
                    )
                }

                val chunks = MimoAsrAudioSupport.splitPcmAtSilenceBoundaries(pcmData)
                val segments = mutableListOf<String>()
                for (slice in chunks) {
                    val trimmed = MimoAsrAudioSupport.trimLeadingTrailingSilence(slice)
                    val uploadPcm = if (trimmed.isNotEmpty()) trimmed else slice
                    val wav = convertPcmToWav(uploadPcm)
                    val raw = recognizeAudio(wav, baseUrl, apiKey)
                    val cleaned = raw?.let { MimoAsrAudioSupport.cleanTranscriptText(it) }.orEmpty()
                    if (cleaned.isNotEmpty()) {
                        segments.add(cleaned)
                    }
                }
                val finalText = MimoAsrAudioSupport.stitchTranscriptSegments(segments)
                if (finalText.isBlank()) {
                    Result.failure(Exception(if (isZh) "未识别出有效语音内容" else "No valid speech detected"))
                } else {
                    Result.success(finalText)
                }
            } catch (e: Exception) {
                Log.e(TAG, "transcribePcm error", e)
                Result.failure(e)
            }
        }

    /**
     * 生成指定时长的静音 WAV 音频（用于测试连接）
     */
    private fun generateSilentWav(durationMs: Int): ByteArray {
        val numSamples = SAMPLE_RATE * durationMs / 1000
        val pcmData = ByteArray(numSamples * 2) // 16-bit = 2 bytes per sample
        return convertPcmToWav(pcmData)
    }

    private class AuthErrorException(message: String) : Exception(message)
}

/**
 * DataOutputStream 扩展函数 - 写入小端序整数
 */
private fun DataOutputStream.writeIntLE(value: Int) {
    write(value and 0xFF)
    write((value shr 8) and 0xFF)
    write((value shr 16) and 0xFF)
    write((value shr 24) and 0xFF)
}

/**
 * DataOutputStream 扩展函数 - 写入小端序短整数
 */
private fun DataOutputStream.writeShortLE(value: Int) {
    write(value and 0xFF)
    write((value shr 8) and 0xFF)
}
