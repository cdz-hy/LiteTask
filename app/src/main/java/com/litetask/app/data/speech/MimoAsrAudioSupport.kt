package com.litetask.app.data.speech

import java.util.Locale
import kotlin.math.sqrt

/**
 * 小米 MiMo-V2.5-ASR 语音预处理与文本整理纯逻辑工具。
 *
 * 设计依据小米 MiMo-V2.5-ASR 官方文档：
 * - 模型为端到端上下文感知语音识别模型，会自动生成自然标点，不适合做 3 秒机械切段再拼接；
 * - 单次请求支持最大 10 MB Base64 音频（16kHz/16bit 单声道 WAV 下安全上限约 180 秒）；
 * - 明确指定 `asr_options.language`（如中文环境指定 `"zh"`，可覆盖中英混读与常见方言）有助于提升准确率。
 */
object MimoAsrAudioSupport {

    const val SAMPLE_RATE = 16000
    const val NUM_CHANNELS = 1
    const val BITS_PER_SAMPLE = 16
    const val BYTES_PER_SAMPLE = BITS_PER_SAMPLE / 8
    const val BYTES_PER_SECOND = SAMPLE_RATE * NUM_CHANNELS * BYTES_PER_SAMPLE // 32,000 B/s

    /** 单次完整上传的安全时长上限（180 秒 ≈ 5.76 MB PCM ≈ 7.68 MB Base64 WAV < 10 MB 限制） */
    const val MAX_SINGLE_PASS_SECONDS = 180
    const val MAX_SINGLE_PASS_PCM_BYTES = MAX_SINGLE_PASS_SECONDS * BYTES_PER_SECOND

    /** 轻量 RMS 能量门限（16-bit PCM 幅值范围 0..32768） */
    const val RMS_SPEECH_THRESHOLD = 380.0

    /** 实时预览触发参数：整句重传替换，不再机械拼接 */
    const val PREVIEW_MIN_SPEECH_MS = 1200L
    const val PREVIEW_PAUSE_TRIGGER_MS = 700L
    const val PREVIEW_MAX_CONTINUOUS_MS = 4500L
    const val PREVIEW_MIN_INTERVAL_MS = 1600L

    /** 长语音分段提交参数：仅在长句自然停顿或接近上限时提交一段 */
    const val COMMIT_LONG_UTTERANCE_MS = 30_000L
    const val COMMIT_PAUSE_MS = 900L
    const val HARD_COMMIT_UTTERANCE_MS = 150_000L

    private val PURE_PUNCTUATION_REGEX = Regex("^[\\p{Punct}\\p{IsPunctuation}\\s，。！？、；：……—·《》「」『』（）【】“”‘’]+$")
    private val LEADING_PUNCTUATION_REGEX = Regex("^[\\s，。！？、；：,.;:!?]+")
    private val MULTI_PERIOD_ZH_REGEX = Regex("。{2,}")
    private val MULTI_COMMA_ZH_REGEX = Regex("，{2,}")
    private val MULTI_EXCLAMATION_ZH_REGEX = Regex("！{2,}")
    private val MULTI_QUESTION_ZH_REGEX = Regex("？{2,}")
    private val MIXED_COMMA_PERIOD_REGEX = Regex("[，,]+[。.]|[。.]+[，,]")
    private val MULTI_SPACE_REGEX = Regex("[ \\t]{2,}")

    /**
     * 计算 16-bit 小端序 PCM 片段的 RMS 均方根能量。
     */
    fun computePcm16Rms(pcm: ByteArray, offset: Int = 0, length: Int = pcm.size - offset): Double {
        val safeOffset = offset.coerceIn(0, pcm.size)
        val safeLength = length.coerceIn(0, pcm.size - safeOffset)
        val sampleCount = safeLength / 2
        if (sampleCount <= 0) return 0.0

        var sumSquares = 0.0
        var idx = safeOffset
        val end = safeOffset + sampleCount * 2
        while (idx < end) {
            val lo = pcm[idx].toInt() and 0xFF
            val hi = pcm[idx + 1].toInt()
            val sample = (hi shl 8) or lo
            sumSquares += sample.toDouble() * sample.toDouble()
            idx += 2
        }
        return sqrt(sumSquares / sampleCount)
    }

    /**
     * 判断 PCM 音频中是否包含有效语音（按 100ms 帧统计，过滤纯静音与瞬时点击杂音）。
     */
    fun hasMeaningfulSpeech(
        pcm: ByteArray,
        threshold: Double = RMS_SPEECH_THRESHOLD,
        minActiveFrames: Int = 2
    ): Boolean {
        if (pcm.size < 2) return false
        val frameBytes = (BYTES_PER_SECOND / 10) and 1.inv() // 100ms = 3200 bytes
        if (pcm.size <= frameBytes) {
            return computePcm16Rms(pcm) >= threshold
        }

        var activeFrames = 0
        var offset = 0
        while (offset < pcm.size) {
            val len = (pcm.size - offset).coerceAtMost(frameBytes)
            if (len >= 2 && computePcm16Rms(pcm, offset, len) >= threshold) {
                activeFrames++
                if (activeFrames >= minActiveFrames) return true
            }
            offset += frameBytes
        }
        return false
    }

    /**
     * 裁切首尾过长的静音段，同时保留一定前导/尾随缓冲（默认 240ms），防止切掉起音或尾音。
     */
    fun trimLeadingTrailingSilence(
        pcm: ByteArray,
        threshold: Double = RMS_SPEECH_THRESHOLD,
        paddingMs: Int = 240
    ): ByteArray {
        if (pcm.size < 2) return pcm
        val frameBytes = (BYTES_PER_SECOND / 20) and 1.inv() // 50ms = 1600 bytes
        var firstSpeechOffset = -1
        var lastSpeechEnd = -1

        var offset = 0
        while (offset < pcm.size) {
            val len = (pcm.size - offset).coerceAtMost(frameBytes)
            if (len >= 2 && computePcm16Rms(pcm, offset, len) >= threshold) {
                if (firstSpeechOffset < 0) firstSpeechOffset = offset
                lastSpeechEnd = (offset + len).coerceAtMost(pcm.size)
            }
            offset += frameBytes
        }

        if (firstSpeechOffset < 0 || lastSpeechEnd <= firstSpeechOffset) {
            return ByteArray(0)
        }

        val padBytes = ((BYTES_PER_SECOND * paddingMs) / 1000) and 1.inv()
        val start = (firstSpeechOffset - padBytes).coerceAtLeast(0) and 1.inv()
        val end = (lastSpeechEnd + padBytes).coerceAtMost(pcm.size) and 1.inv()
        if (end <= start) return ByteArray(0)
        return pcm.copyOfRange(start, end)
    }

    /**
     * 按当前语言环境选择 MiMo `asr_options.language` 参数。
     * 官方文档指出中文场景明确指定 `"zh"` 可支持中文、中英混合与多种方言，准确率优于 `"auto"`。
     */
    fun resolveAsrLanguage(locale: Locale = com.litetask.app.util.AppLocaleManager.displayLocale()): String {
        return when (locale.language.lowercase(Locale.ROOT)) {
            "zh" -> "zh"
            "en" -> "en"
            else -> "auto"
        }
    }

    /**
     * 清理单次 ASR 返回的文本：过滤纯标点幻觉、修复重复标点与前导孤立标点。
     */
    fun cleanTranscriptText(raw: String): String {
        val normalized = raw
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .trim()

        if (normalized.isEmpty()) return ""
        if (PURE_PUNCTUATION_REGEX.matches(normalized)) return ""

        var cleaned = normalized
            .replace(MULTI_SPACE_REGEX, " ")
            .replace(MIXED_COMMA_PERIOD_REGEX, "。")
            .replace(MULTI_PERIOD_ZH_REGEX, "。")
            .replace(MULTI_COMMA_ZH_REGEX, "，")
            .replace(MULTI_EXCLAMATION_ZH_REGEX, "！")
            .replace(MULTI_QUESTION_ZH_REGEX, "？")
            .replace(LEADING_PUNCTUATION_REGEX, "")
            .trim()

        if (cleaned.isEmpty() || PURE_PUNCTUATION_REGEX.matches(cleaned)) return ""
        return cleaned
    }

    /**
     * 拼接已提交的长语音段落与当前整句草稿，避免段间重复标点或英文粘连。
     */
    fun stitchTranscriptSegments(committedSegments: List<String>, activeDraft: String = ""): String {
        val parts = buildList {
            committedSegments.forEach { seg ->
                val cleaned = cleanTranscriptText(seg)
                if (cleaned.isNotEmpty()) add(cleaned)
            }
            val draft = cleanTranscriptText(activeDraft)
            if (draft.isNotEmpty()) add(draft)
        }
        if (parts.isEmpty()) return ""
        if (parts.size == 1) return parts[0]

        val sb = StringBuilder(parts[0])
        for (i in 1 until parts.size) {
            val next = parts[i]
            if (next.isEmpty()) continue
            val prevLast = sb.lastOrNull()
            val nextFirst = next.first()
            if (prevLast != null && isAsciiWordChar(prevLast) && isAsciiWordChar(nextFirst)) {
                sb.append(' ')
            }
            sb.append(next)
        }
        return cleanTranscriptText(sb.toString())
    }

    /**
     * 按静音谷底切分超长 PCM（16kHz/16bit 单声道）。
     * - 未超过 `maxChunkBytes`（默认 180 秒）时直接整段返回，完整保留上下文与自然断句；
     * - 超过上限时，在每段尾部 `searchWindowMs`（默认 10 秒）窗口内寻找最低能量 200ms 停顿点切分。
     */
    fun splitPcmAtSilenceBoundaries(
        pcmData: ByteArray,
        maxChunkBytes: Int = MAX_SINGLE_PASS_PCM_BYTES,
        searchWindowMs: Int = 10_000
    ): List<ByteArray> {
        val alignedTotal = pcmData.size and 1.inv()
        if (alignedTotal <= 0) return emptyList()

        val alignedMax = maxChunkBytes.coerceAtLeast(BYTES_PER_SECOND) and 1.inv()
        if (alignedTotal <= alignedMax) {
            return listOf(if (alignedTotal == pcmData.size) pcmData else pcmData.copyOf(alignedTotal))
        }

        val frameBytes = ((BYTES_PER_SECOND / 5) and 1.inv()).coerceAtLeast(2) // 200ms = 6400 bytes
        val searchWindowBytes = ((BYTES_PER_SECOND * searchWindowMs) / 1000)
            .coerceAtMost(alignedMax / 2) and 1.inv()

        val chunks = mutableListOf<ByteArray>()
        var start = 0
        while (start < alignedTotal) {
            val remaining = alignedTotal - start
            if (remaining <= alignedMax) {
                chunks.add(pcmData.copyOfRange(start, alignedTotal))
                break
            }

            val hardEnd = start + alignedMax
            val windowStart = (hardEnd - searchWindowBytes).coerceAtLeast(start + frameBytes) and 1.inv()
            var bestCut = hardEnd
            var lowestRms = Double.MAX_VALUE

            var cursor = windowStart
            while (cursor + frameBytes <= hardEnd) {
                val rms = computePcm16Rms(pcmData, cursor, frameBytes)
                if (rms < lowestRms) {
                    lowestRms = rms
                    bestCut = (cursor + frameBytes / 2) and 1.inv()
                }
                cursor += frameBytes
            }

            val safeCut = bestCut.coerceIn(start + 2, hardEnd) and 1.inv()
            chunks.add(pcmData.copyOfRange(start, safeCut))
            start = safeCut
        }
        return chunks
    }

    private fun isAsciiWordChar(ch: Char): Boolean {
        return ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'
    }
}
