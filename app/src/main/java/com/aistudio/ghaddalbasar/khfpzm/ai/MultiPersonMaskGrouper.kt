package com.aistudio.ghaddalbasar.khfpzm.ai

import android.graphics.PointF
import android.graphics.RectF
import kotlin.math.max
import kotlin.math.min

/**
 * Distinct soft-Gaussian blur presentation modes requested by Ghadd Al-Basar:
 * - [MEDIATOR_CONTOUR]: soft natural Gaussian blur following facial/head contour (camera, photos, video, browser).
 * - [SHIELD_BOX]: soft-edged rounded rectangular/square natural Gaussian blur covering the full target area (screen shield).
 */
enum class BlurRenderMode {
    MEDIATOR_CONTOUR,
    SHIELD_BOX
}

/**
 * Output region after multi-person proximity clustering:
 * - Close or overlapping targets merge into ONE continuous unified region (zero gaps, zero flicker).
 * - Separated targets remain strictly independent individual masks carrying each face's exact
 *   identity orientation (`rollAngleDeg`, `yawAngleDeg`), scale velocities, and contour.
 */
data class GroupedBlurRegion(
    val groupId: String,
    val memberIds: List<String>,
    val bounds: RectF,
    val contour: List<PointF> = emptyList(),
    val isMergedGroup: Boolean = memberIds.size > 1,
    val isOverrideLingerieBody: Boolean = false,
    val requiredIntensity: Float = 0.85f,
    val isStaticFrozen: Boolean = false,
    val velocityX: Float = 0f,
    val velocityY: Float = 0f,
    val rollAngleDeg: Float = 0f,
    val yawAngleDeg: Float = 0f,
    val velocityW: Float = 0f,
    val velocityH: Float = 0f,
    val isSmartLocked: Boolean = false,
    val excludeBeard: Boolean = false,
    val isFullBody: Boolean = false,
    val isFeaturesOnly: Boolean = false
)

/**
 * Clusters close/overlapping detections using Union-Find so adjacent people receive
 * a single continuous blur while separated people keep independent masks.
 */
object MultiPersonMaskGrouper {

    const val DEFAULT_GAP_FACTOR_X = 0.45f
    const val DEFAULT_GAP_FACTOR_Y = 0.55f
    const val MIN_GAP_NORM_X = 0.045f
    const val MIN_GAP_NORM_Y = 0.055f

    fun groupFocusedMasks(masks: List<FocusedBlurMask>): List<GroupedBlurRegion> {
        val valid = masks.filter {
            it.trackingId >= 0 && SingleLayerBlurCoordinator.isValidFiniteNonEmptyRect(it.targetNormBounds)
        }
        if (valid.isEmpty()) return emptyList()
        if (valid.size == 1) {
            val m = valid[0]
            return listOf(
                GroupedBlurRegion(
                    groupId = m.trackingId.toString(),
                    memberIds = listOf(m.trackingId.toString()),
                    bounds = RectF(m.targetNormBounds),
                    contour = m.targetNormContour,
                    isMergedGroup = false,
                    isOverrideLingerieBody = m.isOverrideLingerieBody,
                    requiredIntensity = if (m.isOverrideLingerieBody) 1.0f else m.requiredBlurIntensity,
                    isStaticFrozen = m.isStaticFrozen,
                    velocityX = m.velocityX,
                    velocityY = m.velocityY,
                    rollAngleDeg = m.headEulerAngleZ,
                    yawAngleDeg = m.headEulerAngleY,
                    excludeBeard = m.beardMustacheScore > 0.12f,
                    isFullBody = m.isOverrideLingerieBody || m.blurMode == com.aistudio.ghaddalbasar.khfpzm.audit.BlurMode.BODY,
                    isFeaturesOnly = m.blurMode == com.aistudio.ghaddalbasar.khfpzm.audit.BlurMode.EYES
                )
            )
        }

        val clusters = clusterIndices(valid.map { it.targetNormBounds })
        return clusters.map { indices ->
            val members = indices.map { valid[it] }
            val sortedIds = members.map { it.trackingId }.sorted()
            val union = RectF(members[0].targetNormBounds)
            var hasOverride = false
            var maxIntensity = 0f
            var allStatic = true
            var sumVx = 0f
            var sumVy = 0f
            var sumRoll = 0f
            var sumYaw = 0f
            for (m in members) {
                union.union(m.targetNormBounds)
                if (m.isOverrideLingerieBody) hasOverride = true
                maxIntensity = max(maxIntensity, if (m.isOverrideLingerieBody) 1.0f else m.requiredBlurIntensity)
                if (!m.isStaticFrozen) allStatic = false
                sumVx += m.velocityX
                sumVy += m.velocityY
                sumRoll += m.headEulerAngleZ
                sumYaw += m.headEulerAngleY
            }
            val clamped = RectF(
                union.left.coerceIn(0f, 1f),
                union.top.coerceIn(0f, 1f),
                union.right.coerceIn(0f, 1f),
                union.bottom.coerceIn(0f, 1f)
            )
            val contour = if (members.size == 1) members[0].targetNormContour else emptyList()
            val single = members.size == 1
            GroupedBlurRegion(
                groupId = if (sortedIds.size == 1) sortedIds[0].toString() else "grp_${sortedIds.joinToString("_")}",
                memberIds = sortedIds.map { it.toString() },
                bounds = clamped,
                contour = contour,
                isMergedGroup = members.size > 1,
                isOverrideLingerieBody = hasOverride,
                requiredIntensity = if (hasOverride) 1.0f else maxIntensity.coerceIn(0.25f, 1.0f),
                isStaticFrozen = allStatic,
                velocityX = if (allStatic) 0f else sumVx / members.size,
                velocityY = if (allStatic) 0f else sumVy / members.size,
                rollAngleDeg = if (single) members[0].headEulerAngleZ else sumRoll / members.size,
                yawAngleDeg = if (single) members[0].headEulerAngleY else sumYaw / members.size,
                excludeBeard = single && members[0].beardMustacheScore > 0.12f,
                isFullBody = hasOverride || members.any { it.blurMode == com.aistudio.ghaddalbasar.khfpzm.audit.BlurMode.BODY }
            )
        }
    }

    fun groupSingleLayerFrames(frames: List<SingleLayerFrame>): List<GroupedBlurRegion> {
        val valid = frames.filter {
            SingleLayerBlurCoordinator.isRealTrackId(it.trackId) &&
                SingleLayerBlurCoordinator.isValidFiniteNonEmptyRect(it.unifiedBounds)
        }
        if (valid.isEmpty()) return emptyList()
        if (valid.size == 1) {
            val f = valid[0]
            return listOf(
                GroupedBlurRegion(
                    groupId = f.trackId,
                    memberIds = listOf(f.trackId),
                    bounds = RectF(f.unifiedBounds),
                    contour = f.contour,
                    isMergedGroup = false,
                    isOverrideLingerieBody = f.isOverrideLingerieBody,
                    requiredIntensity = if (f.isOverrideLingerieBody) 1.0f else 0.85f,
                    isStaticFrozen = f.isStaticFrozen,
                    velocityX = f.velocityX,
                    velocityY = f.velocityY,
                    rollAngleDeg = f.rollAngleDeg,
                    yawAngleDeg = f.yawAngleDeg,
                    velocityW = f.velocityW,
                    velocityH = f.velocityH
                )
            )
        }

        val clusters = clusterIndices(valid.map { it.unifiedBounds })
        return clusters.map { indices ->
            val members = indices.map { valid[it] }
            val sortedIds = members.map { it.trackId }.sorted()
            val union = RectF(members[0].unifiedBounds)
            var hasOverride = false
            var allStatic = true
            var sumVx = 0f
            var sumVy = 0f
            var sumVw = 0f
            var sumVh = 0f
            var sumRoll = 0f
            var sumYaw = 0f
            for (m in members) {
                union.union(m.unifiedBounds)
                if (m.isOverrideLingerieBody) hasOverride = true
                if (!m.isStaticFrozen) allStatic = false
                sumVx += m.velocityX
                sumVy += m.velocityY
                sumVw += m.velocityW
                sumVh += m.velocityH
                sumRoll += m.rollAngleDeg
                sumYaw += m.yawAngleDeg
            }
            val single = members.size == 1
            GroupedBlurRegion(
                groupId = if (sortedIds.size == 1) sortedIds[0] else "grp_${sortedIds.joinToString("_")}",
                memberIds = sortedIds,
                bounds = RectF(
                    union.left.coerceIn(0f, 1f),
                    union.top.coerceIn(0f, 1f),
                    union.right.coerceIn(0f, 1f),
                    union.bottom.coerceIn(0f, 1f)
                ),
                contour = if (single) members[0].contour else emptyList(),
                isMergedGroup = members.size > 1,
                isOverrideLingerieBody = hasOverride,
                requiredIntensity = if (hasOverride) 1.0f else 0.85f,
                isStaticFrozen = allStatic,
                velocityX = if (allStatic) 0f else sumVx / members.size,
                velocityY = if (allStatic) 0f else sumVy / members.size,
                rollAngleDeg = if (single) members[0].rollAngleDeg else sumRoll / members.size,
                yawAngleDeg = if (single) members[0].yawAngleDeg else sumYaw / members.size,
                velocityW = if (allStatic) 0f else sumVw / members.size,
                velocityH = if (allStatic) 0f else sumVh / members.size
            )
        }
    }

    fun shouldMerge(a: RectF, b: RectF): Boolean {
        if (RectF.intersects(a, b)) return true
        val gapX = max(0f, max(a.left, b.left) - min(a.right, b.right))
        val gapY = max(0f, max(a.top, b.top) - min(a.bottom, b.bottom))
        val avgW = (a.width() + b.width()) * 0.5f
        val avgH = (a.height() + b.height()) * 0.5f
        val threshX = max(MIN_GAP_NORM_X, avgW * DEFAULT_GAP_FACTOR_X)
        val threshY = max(MIN_GAP_NORM_Y, avgH * DEFAULT_GAP_FACTOR_Y)
        return gapX <= threshX && gapY <= threshY
    }

    private fun clusterIndices(rects: List<RectF>): List<List<Int>> {
        val n = rects.size
        val parent = IntArray(n) { it }

        fun find(x: Int): Int {
            var cur = x
            while (parent[cur] != cur) {
                parent[cur] = parent[parent[cur]]
                cur = parent[cur]
            }
            return cur
        }

        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        for (i in 0 until n) {
            for (j in i + 1 until n) {
                if (shouldMerge(rects[i], rects[j])) {
                    union(i, j)
                }
            }
        }

        val grouped = LinkedHashMap<Int, MutableList<Int>>()
        for (i in 0 until n) {
            grouped.getOrPut(find(i)) { mutableListOf() }.add(i)
        }
        return grouped.values.toList()
    }
}
