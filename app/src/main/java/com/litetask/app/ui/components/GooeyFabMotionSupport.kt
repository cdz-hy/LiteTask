package com.litetask.app.ui.components

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * 右下角悬浮按钮组纯矢量液态连接桥几何计算。
 *
 * 采用解析几何计算两圆间的 G1 切线三次贝塞尔液滴桥，完全不依赖 RenderEffect / Blur / ColorMatrix，
 * 从而在所有 Android 版本与 GPU/ROM 上彻底消除模糊光晕膨胀、边缘锯齿发散与边界涂抹问题。
 */
data class MetaballPoint(
    val x: Float,
    val y: Float
)

data class MetaballBridgeGeometry(
    val topLeft: MetaballPoint,
    val topRight: MetaballPoint,
    val bottomRight: MetaballPoint,
    val bottomLeft: MetaballPoint,
    val controlTopLeft: MetaballPoint,
    val controlBottomLeft: MetaballPoint,
    val controlBottomRight: MetaballPoint,
    val controlTopRight: MetaballPoint,
    val neckStrength: Float
)

object GooeyFabMotionSupport {

    private const val MIN_RADIUS_PX = 1f
    private const val NESTED_EPSILON_PX = 0.5f
    private const val MIN_VISIBLE_SCALE = 0.02f
    private const val MIN_VISIBLE_ALPHA = 0.02f

    /**
     * 计算竖直排列的两圆之间的液态融合桥几何。
     *
     * - 当小圆完全嵌套在大圆内部（收起态）或两圆表面间距 >= maxSurfaceGap（展开静止态）时返回 null，
     *   保证静止状态下零多余绘制、按钮边缘绝对锐利。
     * - 仅在展开/收起过渡且两圆临近时返回对称、锚点严格落在两圆直径内的贝塞尔桥。
     */
    fun computeVerticalBridge(
        centerX: Float,
        topCenterY: Float,
        topRadius: Float,
        bottomCenterY: Float,
        bottomRadius: Float,
        maxSurfaceGap: Float
    ): MetaballBridgeGeometry? {
        if (!centerX.isFinite() ||
            !topCenterY.isFinite() ||
            !bottomCenterY.isFinite() ||
            !topRadius.isFinite() ||
            !bottomRadius.isFinite() ||
            !maxSurfaceGap.isFinite()
        ) {
            return null
        }
        if (topRadius <= MIN_RADIUS_PX || bottomRadius <= MIN_RADIUS_PX || maxSurfaceGap <= 0f) {
            return null
        }

        val distance = bottomCenterY - topCenterY
        val minDistance = abs(bottomRadius - topRadius)
        if (distance <= minDistance + NESTED_EPSILON_PX) {
            return null
        }

        val surfaceGap = distance - (topRadius + bottomRadius)
        if (surfaceGap >= maxSurfaceGap) {
            return null
        }

        val maxDistance = topRadius + bottomRadius + maxSurfaceGap
        val rawRemaining = ((maxDistance - distance) / (maxDistance - minDistance)).coerceIn(0f, 1f)
        if (rawRemaining <= 0.001f) {
            return null
        }
        val neckStrength = rawRemaining.toDouble().pow(0.75).toFloat().coerceIn(0.001f, 0.999f)

        // 重叠阶段使用两圆交点夹角平滑衔接，分离阶段按 neckStrength 自然收窄
        val overlapThetaTop = if (distance < topRadius + bottomRadius) {
            val cosVal = ((topRadius * topRadius + distance * distance - bottomRadius * bottomRadius) /
                (2f * topRadius * distance)).coerceIn(-1f, 1f)
            acos(cosVal.toDouble()).toFloat()
        } else {
            0f
        }
        val overlapThetaBottom = if (distance < topRadius + bottomRadius) {
            val cosVal = ((bottomRadius * bottomRadius + distance * distance - topRadius * topRadius) /
                (2f * bottomRadius * distance)).coerceIn(-1f, 1f)
            acos(cosVal.toDouble()).toFloat()
        } else {
            0f
        }

        val baseSpread = 0.16f + 0.78f * neckStrength
        val thetaTop = max(baseSpread, overlapThetaTop * 0.65f + 0.18f).coerceIn(0.16f, 1.18f)
        val thetaBottom = max(baseSpread, overlapThetaBottom * 0.65f + 0.18f).coerceIn(0.16f, 1.18f)

        val topSin = sin(thetaTop.toDouble()).toFloat()
        val topCos = cos(thetaTop.toDouble()).toFloat()
        val bottomSin = sin(thetaBottom.toDouble()).toFloat()
        val bottomCos = cos(thetaBottom.toDouble()).toFloat()

        val topRight = MetaballPoint(
            x = centerX + topRadius * topSin,
            y = topCenterY + topRadius * topCos
        )
        val topLeft = MetaballPoint(
            x = centerX - topRadius * topSin,
            y = topRight.y
        )
        val bottomRight = MetaballPoint(
            x = centerX + bottomRadius * bottomSin,
            y = bottomCenterY - bottomRadius * bottomCos
        )
        val bottomLeft = MetaballPoint(
            x = centerX - bottomRadius * bottomSin,
            y = bottomRight.y
        )

        val chord = hypot(
            (bottomRight.x - topRight.x).toDouble(),
            (bottomRight.y - topRight.y).toDouble()
        ).toFloat()
        val handleScale = (0.34f + 0.18f * (1f - neckStrength)).coerceIn(0.25f, 0.52f)
        val handleLen = min(chord * handleScale, min(topRadius, bottomRadius) * 0.85f)

        // 沿两圆外切方向向内收拢，并限制在对称轴内侧防止曲线自交
        val ctrlTopRightX = max(centerX, topRight.x - topCos * handleLen)
        val ctrlTopRightY = topRight.y + topSin * handleLen
        val ctrlBottomRightX = max(centerX, bottomRight.x - bottomCos * handleLen)
        val ctrlBottomRightY = bottomRight.y - bottomSin * handleLen

        val controlTopRight = MetaballPoint(ctrlTopRightX, ctrlTopRightY)
        val controlBottomRight = MetaballPoint(ctrlBottomRightX, ctrlBottomRightY)
        val controlTopLeft = MetaballPoint(2f * centerX - ctrlTopRightX, ctrlTopRightY)
        val controlBottomLeft = MetaballPoint(2f * centerX - ctrlBottomRightX, ctrlBottomRightY)

        return MetaballBridgeGeometry(
            topLeft = topLeft,
            topRight = topRight,
            bottomRight = bottomRight,
            bottomLeft = bottomLeft,
            controlTopLeft = controlTopLeft,
            controlBottomLeft = controlBottomLeft,
            controlBottomRight = controlBottomRight,
            controlTopRight = controlTopRight,
            neckStrength = neckStrength
        )
    }

    fun computeItemTargetOffsetDp(
        index: Int,
        baseOffsetDp: Float = 76f,
        itemSpacingDp: Float = 68f
    ): Float = baseOffsetDp + index * itemSpacingDp

    fun isInteractiveVisible(scale: Float, alpha: Float): Boolean =
        scale > MIN_VISIBLE_SCALE && alpha > MIN_VISIBLE_ALPHA
}
