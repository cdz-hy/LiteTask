package com.litetask.app.data.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class MimoAsrAudioSupportTest {

    private fun generateConstantPcm(durationMs: Int, amplitude: Short): ByteArray {
        val sampleCount = (MimoAsrAudioSupport.SAMPLE_RATE * durationMs) / 1000
        val pcm = ByteArray(sampleCount * 2)
        val lo = (amplitude.toInt() and 0xFF).toByte()
        val hi = ((amplitude.toInt() shr 8) and 0xFF).toByte()
        for (i in 0 until sampleCount) {
            pcm[i * 2] = lo
            pcm[i * 2 + 1] = hi
        }
        return pcm
    }

    private fun concatPcm(vararg chunks: ByteArray): ByteArray {
        val total = chunks.sumOf { it.size }
        val result = ByteArray(total)
        var offset = 0
        for (chunk in chunks) {
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        return result
    }

    @Test
    fun `computePcm16Rms and hasMeaningfulSpeech distinguish silence from voice`() {
        val silence = generateConstantPcm(durationMs = 500, amplitude = 20)
        val speech = generateConstantPcm(durationMs = 500, amplitude = 2200)

        assertTrue(MimoAsrAudioSupport.computePcm16Rms(silence) < MimoAsrAudioSupport.RMS_SPEECH_THRESHOLD)
        assertFalse(MimoAsrAudioSupport.hasMeaningfulSpeech(silence))

        assertTrue(MimoAsrAudioSupport.computePcm16Rms(speech) > MimoAsrAudioSupport.RMS_SPEECH_THRESHOLD)
        assertTrue(MimoAsrAudioSupport.hasMeaningfulSpeech(speech))
    }

    @Test
    fun `trimLeadingTrailingSilence strips dead edges while preserving speech padding`() {
        val leadSilence = generateConstantPcm(durationMs = 1000, amplitude = 0)
        val speech = generateConstantPcm(durationMs = 600, amplitude = 2500)
        val tailSilence = generateConstantPcm(durationMs = 1000, amplitude = 0)
        val full = concatPcm(leadSilence, speech, tailSilence)

        val trimmed = MimoAsrAudioSupport.trimLeadingTrailingSilence(full, paddingMs = 200)
        assertTrue("Trimmed audio should be shorter than original", trimmed.size < full.size)
        assertTrue("Trimmed audio should retain full speech plus padding", trimmed.size >= speech.size)
        assertTrue(MimoAsrAudioSupport.hasMeaningfulSpeech(trimmed))
    }

    @Test
    fun `resolveAsrLanguage chooses zh for Chinese locales and en for English`() {
        assertEquals("zh", MimoAsrAudioSupport.resolveAsrLanguage(Locale.SIMPLIFIED_CHINESE))
        assertEquals("zh", MimoAsrAudioSupport.resolveAsrLanguage(Locale.TRADITIONAL_CHINESE))
        assertEquals("en", MimoAsrAudioSupport.resolveAsrLanguage(Locale.US))
        assertEquals("auto", MimoAsrAudioSupport.resolveAsrLanguage(Locale.JAPAN))
    }

    @Test
    fun `cleanTranscriptText filters punctuation hallucinations and collapses duplicates`() {
        assertEquals("", MimoAsrAudioSupport.cleanTranscriptText("。"))
        assertEquals("", MimoAsrAudioSupport.cleanTranscriptText("...，。！"))
        assertEquals("明天下午三点去医院复查。", MimoAsrAudioSupport.cleanTranscriptText("。明天下午三点去医院复查。。"))
        assertEquals("先买菜，再回家做饭。", MimoAsrAudioSupport.cleanTranscriptText("，先买菜，，再回家做饭，。"))
    }

    @Test
    fun `stitchTranscriptSegments joins Chinese cleanly and separates ASCII words`() {
        assertEquals(
            "明天上午九点开产品评审会。会后整理需求文档。",
            MimoAsrAudioSupport.stitchTranscriptSegments(
                committedSegments = listOf("明天上午九点开产品评审会。"),
                activeDraft = "。会后整理需求文档。。"
            )
        )
        assertEquals(
            "Check API limit",
            MimoAsrAudioSupport.stitchTranscriptSegments(
                committedSegments = listOf("Check API"),
                activeDraft = "limit"
            )
        )
    }

    @Test
    fun `splitPcmAtSilenceBoundaries keeps under-limit audio whole and cuts over-limit audio at silence valley`() {
        val shortAudio = generateConstantPcm(durationMs = 5000, amplitude = 1500)
        val singleChunks = MimoAsrAudioSupport.splitPcmAtSilenceBoundaries(shortAudio)
        assertEquals(1, singleChunks.size)
        assertEquals(shortAudio.size, singleChunks[0].size)

        // 构造总长 8 秒音频：前 3.2s 说话 + 0.8s 静音谷底（3.2s~4.0s）+ 后 4.0s 说话
        // 设置上限为 5 秒、搜索窗口为 2.5 秒（搜索区间 2.5s~5.0s），应精准落在 3.2s~4.0s 静音区切开
        val part1Speech = generateConstantPcm(durationMs = 3200, amplitude = 3000)
        val silenceValley = generateConstantPcm(durationMs = 800, amplitude = 10)
        val part2Speech = generateConstantPcm(durationMs = 4000, amplitude = 3000)
        val longAudio = concatPcm(part1Speech, silenceValley, part2Speech)

        val maxChunkBytes = 5 * MimoAsrAudioSupport.BYTES_PER_SECOND
        val chunks = MimoAsrAudioSupport.splitPcmAtSilenceBoundaries(
            pcmData = longAudio,
            maxChunkBytes = maxChunkBytes,
            searchWindowMs = 2500
        )

        assertEquals(2, chunks.size)
        assertEquals(longAudio.size, chunks.sumOf { it.size })
        val firstCutMs = chunks[0].size * 1000L / MimoAsrAudioSupport.BYTES_PER_SECOND
        assertTrue(
            "Expected cut inside 3200..4000ms silence valley, actual=${firstCutMs}ms",
            firstCutMs in 3200L..4000L
        )
    }
}
