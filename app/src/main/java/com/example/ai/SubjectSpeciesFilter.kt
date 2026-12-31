package com.example.ai

import android.graphics.Bitmap
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class BodySubjectAnalysis(
    val isHuman: Boolean = true,
    val isRevealingClothing: Boolean = false,
    val matchedLabels: List<String> = emptyList(),
    val explicitNudityDetected: Boolean = false,
    val underwearLingerieDetected: Boolean = false,
    val revealingConfidence: Float = 0f,
    val safeClothingDetected: Boolean = false
)

/**
 * On-device ML Kit image-labeling filter separating humans from animals/objects
 * and flagging high-confidence nudity/underwear/lingerie labels conservatively for
 * independent Shield Mode protection.
 *
 * Tight clothing, normal sportswear, suits, dresses, or body shapes ALONE are never
 * flagged as inappropriate content.
 */
class SubjectSpeciesFilter {
    private val labeler by lazy {
        ImageLabeling.getClient(
            ImageLabelerOptions.Builder()
                .setConfidenceThreshold(0.55f)
                .build()
        )
    }

    suspend fun analyzeBodySubjectCrop(bitmap: Bitmap): BodySubjectAnalysis {
        if (bitmap.isRecycled || bitmap.width < 16 || bitmap.height < 16) {
            return BodySubjectAnalysis()
        }
        return runCatching {
            val labels = labeler.process(InputImage.fromBitmap(bitmap, 0)).awaitResult()
            classifyLabels(labels.map { it.text to it.confidence })
        }.getOrDefault(BodySubjectAnalysis())
    }

    fun close() {
        runCatching { labeler.close() }
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { if (cont.isActive) cont.resume(it) }
        addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) }
        addOnCanceledListener { cont.cancel() }
    }

    companion object {
        private val ANIMAL_LABELS = setOf("cat", "dog", "bird", "animal", "pet", "horse", "deer")
        private val PERSON_LABELS = setOf("person", "human", "face", "man", "woman", "selfie", "portrait", "clothing")
        private val EXPLICIT_NUDITY_LABELS = setOf("nudity", "nude", "naked", "explicit", "topless")
        private val UNDERWEAR_LINGERIE_LABELS = setOf("lingerie", "underwear", "bra", "undergarment", "briefs", "panties")
        private val SWIMWEAR_REVEALING_LABELS = setOf("bikini", "swimwear", "swimsuit")
        private val SAFE_OR_NORMAL_CLOTHING_LABELS = setOf(
            "tight", "slim", "fitted", "leggings", "sportswear", "activewear", "athletic",
            "jeans", "trousers", "pants", "suit", "jacket", "coat", "shirt", "t-shirt",
            "sweater", "hoodie", "dress", "gown", "skirt", "hijab", "abaya", "thobe", "robe", "outerwear"
        )
        const val MIN_EXPLICIT_CONFIDENCE = 0.62f
        const val MIN_UNDERWEAR_CONFIDENCE = 0.68f
        const val MIN_SWIMWEAR_CONFIDENCE = 0.72f

        /**
         * Pure conservative label classifier exposed for deterministic unit testing.
         * Never triggers on tight/normal clothing labels or low-confidence noise.
         */
        fun classifyLabels(labels: List<Pair<String, Float>>): BodySubjectAnalysis {
            val cleaned = labels.mapNotNull { (raw, conf) ->
                val name = raw.trim().lowercase()
                if (name.isEmpty() || !conf.isFinite()) null else name to conf.coerceIn(0f, 1f)
            }
            val names = cleaned.map { it.first }
            val hasAnimal = names.any { it in ANIMAL_LABELS }
            val hasPerson = names.any { it in PERSON_LABELS }
            val safeClothing = names.any { it in SAFE_OR_NORMAL_CLOTHING_LABELS }

            val explicitConf = cleaned.filter { it.first in EXPLICIT_NUDITY_LABELS }.maxOfOrNull { it.second } ?: 0f
            val underwearConf = cleaned.filter { it.first in UNDERWEAR_LINGERIE_LABELS }.maxOfOrNull { it.second } ?: 0f
            val swimwearConf = cleaned.filter { it.first in SWIMWEAR_REVEALING_LABELS }.maxOfOrNull { it.second } ?: 0f

            val explicitHit = explicitConf >= MIN_EXPLICIT_CONFIDENCE
            val underwearHit = underwearConf >= MIN_UNDERWEAR_CONFIDENCE
            val swimwearHit = swimwearConf >= MIN_SWIMWEAR_CONFIDENCE && !safeClothing
            val maxConf = maxOf(explicitConf, underwearConf, swimwearConf)

            return BodySubjectAnalysis(
                isHuman = hasPerson || !hasAnimal,
                isRevealingClothing = explicitHit || underwearHit || swimwearHit,
                matchedLabels = names,
                explicitNudityDetected = explicitHit,
                underwearLingerieDetected = underwearHit,
                revealingConfidence = maxConf,
                safeClothingDetected = safeClothing
            )
        }
    }
}
