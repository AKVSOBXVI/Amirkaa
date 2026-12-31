package com.aistudio.ghaddalbasar.khfpzm.audio

import com.example.domain.model.AudioSensitivity
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

enum class AudioAlertLevel {
    QUIET,
    NORMAL,
    WARNING,
    ALERT
}

enum class AudioAcousticContext {
    QUIET,
    SPEECH_LIKE,
    TONAL_OR_MUSIC,
    HIGH_ENERGY,
    BROADBAND_NOISE
}

data class AudioAnalysisResult(
    val rmsDb: Float,
    val normalizedLevel: Float,
    val zeroCrossingRate: Float,
    val harmonicityScore: Float,
    val sustainedFrames: Int,
    val alertLevel: AudioAlertLevel,
    val shouldTriggerAction: Boolean,
    val reasonAr: String,
    val acousticContext: AudioAcousticContext = AudioAcousticContext.QUIET,
    val genderInferredFromVoice: Boolean = false,
    val identityInferredFromVoice: Boolean = false,
    val canTriggerBlurAlone: Boolean = false
)

/**
 * Strictly local, on-device PCM 16-bit audio analyzer for Sound Guard.
 * Zero audio is ever recorded, saved to disk, or uploaded to any server.
 *
 * Privacy & fairness invariants:
 * - Never infers a speaker's gender or identity from voice.
 * - Never triggers or removes visual blur on its own (`canTriggerBlurAlone = false`).
 * - Processes short RAM buffers locally only when the user enables Sound Guard & grants consent.
 */
class AudioContentAnalyzer(
    private val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS
) {
    private var sustainedAlertFrames = 0
    private var lastTriggerTimestampMs = Long.MIN_VALUE / 2

    fun reset() {
        sustainedAlertFrames = 0
        lastTriggerTimestampMs = Long.MIN_VALUE / 2
    }

    fun analyzeFrame(
        pcmSamples: ShortArray,
        sampleCount: Int = pcmSamples.size,
        sensitivity: AudioSensitivity = AudioSensitivity.MEDIUM,
        nowMs: Long = 0L,
        isMediaPlaying: Boolean = false
    ): AudioAnalysisResult {
        val count = sampleCount.coerceIn(0, pcmSamples.size)
        if (count < 64) {
            sustainedAlertFrames = 0
            return AudioAnalysisResult(
                rmsDb = MIN_DB,
                normalizedLevel = 0f,
                zeroCrossingRate = 0f,
                harmonicityScore = 0f,
                sustainedFrames = 0,
                alertLevel = AudioAlertLevel.QUIET,
                shouldTriggerAction = false,
                reasonAr = "هادئ",
                acousticContext = AudioAcousticContext.QUIET,
                genderInferredFromVoice = false,
                identityInferredFromVoice = false,
                canTriggerBlurAlone = false
            )
        }

        // 1. RMS loudness (normalized -60 dBFS..0 dBFS -> 0f..1f)
        var sumSq = 0.0
        var zeroCrossings = 0
        var prev = pcmSamples[0].toInt()
        for (i in 0 until count) {
            val s = pcmSamples[i].toInt()
            val norm = s / 32768.0
            sumSq += norm * norm
            if ((s >= 0 && prev < 0) || (s < 0 && prev >= 0)) {
                zeroCrossings++
            }
            prev = s
        }
        val rms = sqrt(sumSq / count).toFloat()
        val rmsDb = if (rms > 1e-6f) (20.0 * log10(rms.toDouble())).toFloat().coerceIn(MIN_DB, 0f) else MIN_DB
        val normalizedLevel = ((rmsDb - MIN_DB) / (-MIN_DB)).coerceIn(0f, 1f)
        val zcr = zeroCrossings.toFloat() / (count - 1).toFloat()

        // 2. Autocorrelation voicing/harmonicity check in 120Hz..450Hz voice/melody band
        val minLag = max(8, sampleRateHz / 450)
        val maxLag = (sampleRateHz / 120).coerceAtMost(count / 2)
        val harmonicity = if (rmsDb > -48f && maxLag > minLag) {
            computePeakAutocorrelation(pcmSamples, count, minLag, maxLag)
        } else {
            0f
        }

        val (triggerDb, minHarmonicity, requiredSustained) = when (sensitivity) {
            AudioSensitivity.LOW -> Triple(-16f, 0.56f, 6)
            AudioSensitivity.MEDIUM -> Triple(-22f, 0.44f, 4)
            AudioSensitivity.HIGH -> Triple(-28f, 0.34f, 3)
        }

        // Active media playback slightly lowers threshold to catch loud music/vocals promptly.
        val effectiveTriggerDb = if (isMediaPlaying) triggerDb - 3f else triggerDb
        val isVocalOrMusicEnergy = harmonicity >= minHarmonicity && zcr in 0.02f..0.38f
        val isHighIntensitySpike = rmsDb >= (effectiveTriggerDb + 8f)
        val isSuspicious = (rmsDb >= effectiveTriggerDb && isVocalOrMusicEnergy) || isHighIntensitySpike

        if (isSuspicious) {
            sustainedAlertFrames++
        } else {
            sustainedAlertFrames = (sustainedAlertFrames - 1).coerceAtLeast(0)
        }

        val context = when {
            rmsDb < -45f -> AudioAcousticContext.QUIET
            isHighIntensitySpike -> AudioAcousticContext.HIGH_ENERGY
            harmonicity >= 0.62f && zcr in 0.02f..0.28f -> AudioAcousticContext.TONAL_OR_MUSIC
            harmonicity >= 0.30f && zcr in 0.03f..0.35f -> AudioAcousticContext.SPEECH_LIKE
            else -> AudioAcousticContext.BROADBAND_NOISE
        }

        val level = when {
            rmsDb < -45f -> AudioAlertLevel.QUIET
            sustainedAlertFrames >= requiredSustained -> AudioAlertLevel.ALERT
            isSuspicious || rmsDb >= (effectiveTriggerDb - 5f) -> AudioAlertLevel.WARNING
            else -> AudioAlertLevel.NORMAL
        }

        val cooldownElapsed = (nowMs - lastTriggerTimestampMs) >= cooldownMs
        val shouldTrigger = level == AudioAlertLevel.ALERT && cooldownElapsed
        if (shouldTrigger) {
            lastTriggerTimestampMs = nowMs
        }

        val reason = when {
            level == AudioAlertLevel.ALERT && isHighIntensitySpike -> "رُصد مستوى صوت مرتفع ومستمر"
            level == AudioAlertLevel.ALERT -> "رُصد مقطع صوتي أو موسيقي مستمر غير مناسب"
            level == AudioAlertLevel.WARNING -> "مراقبة نشاط صوتي مرتفع…"
            level == AudioAlertLevel.QUIET -> "هادئ • لا يوجد نشاط"
            else -> "مراقبة محلية طبيعية"
        }

        return AudioAnalysisResult(
            rmsDb = rmsDb,
            normalizedLevel = normalizedLevel,
            zeroCrossingRate = zcr,
            harmonicityScore = harmonicity,
            sustainedFrames = sustainedAlertFrames,
            alertLevel = level,
            shouldTriggerAction = shouldTrigger,
            reasonAr = reason,
            acousticContext = context,
            genderInferredFromVoice = false,
            identityInferredFromVoice = false,
            canTriggerBlurAlone = false
        )
    }

    private fun computePeakAutocorrelation(
        samples: ShortArray,
        count: Int,
        minLag: Int,
        maxLag: Int
    ): Float {
        // Subsample step=2 for very fast CPU efficiency on live audio threads.
        val stride = 2
        val evalLen = (count - maxLag).coerceAtLeast(0)
        if (evalLen < 32) return 0f

        var energy0 = 0.0
        var i = 0
        while (i < evalLen) {
            val x = samples[i].toDouble()
            energy0 += x * x
            i += stride
        }
        if (energy0 <= 1e-3) return 0f

        var peakCorr = 0f
        var lag = minLag
        while (lag <= maxLag) {
            var sum = 0.0
            var energyLag = 0.0
            var j = 0
            while (j < evalLen) {
                val a = samples[j].toDouble()
                val b = samples[j + lag].toDouble()
                sum += a * b
                energyLag += b * b
                j += stride
            }
            val denom = sqrt(energy0 * energyLag)
            if (denom > 1e-3) {
                val corr = abs(sum / denom).toFloat()
                if (corr > peakCorr) peakCorr = corr
            }
            lag += 2
        }
        return peakCorr.coerceIn(0f, 1f)
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ = 16_000
        const val DEFAULT_COOLDOWN_MS = 4_000L
        const val MIN_DB = -60f
    }
}
