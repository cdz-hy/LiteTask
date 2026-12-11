package com.litetask.app.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.ripple.rememberRipple
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.litetask.app.util.AppLocaleManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class FabMenuItem(
    val icon: ImageVector,
    val label: String,
    val containerColor: Color,
    val contentColor: Color,
    val borderColor: Color,
    val onClick: () -> Unit
)

private class FabItemAnimState {
    val offsetDp = Animatable(0f)
    val scale = Animatable(0f)
    val alpha = Animatable(0f)
}

/**
 * 右下角可展开悬浮操作按钮组。
 *
 * 采用「纯矢量贝塞尔液态桥 + Material 3 锐利圆形实体按钮」双层同源动画架构：
 * 1. 彻底移除旧版 RenderEffect 模糊 + ColorMatrix/AGSL 离屏阈值管线，避免 Android 12/部分机型 GPU
 *    出现边缘模糊发散、色偏光晕与边界涂抹问题；
 * 2. 液态连接桥仅在按钮展开/收起的临近过渡瞬间以纯矢量抗锯齿路径绘制，静止收起与展开状态下
 *    零离屏开销、边缘绝对清晰利落；
 * 3. 前景按钮与液态桥共享同一组弹簧动画状态，杜绝帧间错位重影。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GooeyExpandableFab(
    onVoiceClick: () -> Unit,
    onTextInputClick: () -> Unit,
    onManualInputClick: () -> Unit,
    defaultAction: String = "voice", // voice, text, manual
    modifier: Modifier = Modifier
) {
    var isExpanded by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val colorScheme = MaterialTheme.colorScheme

    val defaultClickAction = when (defaultAction) {
        "text" -> onTextInputClick
        "manual" -> onManualInputClick
        else -> onVoiceClick
    }

    val defaultIcon = when (defaultAction) {
        "text" -> Icons.Rounded.Edit
        "manual" -> Icons.Rounded.Add
        else -> Icons.Rounded.Mic
    }

    val isZh = AppLocaleManager.isChinese(LocalContext.current)
    val menuItems = remember(colorScheme, isZh, onVoiceClick, onTextInputClick, onManualInputClick) {
        listOf(
            // 最靠近拇指的底部展开项：语音添加
            FabMenuItem(
                icon = Icons.Rounded.Mic,
                label = if (isZh) "语音添加" else "Voice Add",
                containerColor = colorScheme.primary,
                contentColor = colorScheme.onPrimary,
                borderColor = colorScheme.onPrimary.copy(alpha = 0.14f),
                onClick = onVoiceClick
            ),
            // 中间展开项：文字分析
            FabMenuItem(
                icon = Icons.Rounded.Edit,
                label = if (isZh) "文字分析" else "AI Text",
                containerColor = colorScheme.primaryContainer,
                contentColor = colorScheme.onPrimaryContainer,
                borderColor = colorScheme.primary.copy(alpha = 0.2f),
                onClick = onTextInputClick
            ),
            // 顶部展开项：手动添加
            FabMenuItem(
                icon = Icons.Rounded.Add,
                label = if (isZh) "手动添加" else "Manual Add",
                containerColor = colorScheme.surfaceContainerHigh,
                contentColor = colorScheme.onSurface,
                borderColor = colorScheme.outlineVariant.copy(alpha = 0.7f),
                onClick = onManualInputClick
            )
        )
    }

    val mainContainerColor = colorScheme.primaryContainer
    val mainContentColor = colorScheme.onPrimaryContainer
    val mainBorderColor = colorScheme.primary.copy(alpha = 0.22f)

    // 单一动画数据源，确保液态桥与按钮本体帧级同步
    val animStates = remember(menuItems.size) { List(menuItems.size) { FabItemAnimState() } }

    LaunchedEffect(isExpanded) {
        if (isExpanded) {
            menuItems.indices.forEach { index ->
                val state = animStates[index]
                val targetOffset = GooeyFabMotionSupport.computeItemTargetOffsetDp(index)
                val delayMs = index * 36L
                launch {
                    delay(delayMs)
                    state.offsetDp.animateTo(
                        targetValue = targetOffset,
                        animationSpec = spring(dampingRatio = 0.70f, stiffness = 380f)
                    )
                }
                launch {
                    delay(delayMs)
                    state.scale.animateTo(
                        targetValue = 1f,
                        animationSpec = spring(dampingRatio = 0.72f, stiffness = 400f)
                    )
                }
                launch {
                    delay(delayMs)
                    state.alpha.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = 140)
                    )
                }
            }
        } else {
            val lastIndex = menuItems.lastIndex
            menuItems.indices.forEach { index ->
                val state = animStates[index]
                val delayMs = (lastIndex - index) * 26L
                launch {
                    delay(delayMs)
                    state.offsetDp.animateTo(
                        targetValue = 0f,
                        animationSpec = spring(dampingRatio = 0.86f, stiffness = 540f)
                    )
                }
                launch {
                    delay(delayMs)
                    state.scale.animateTo(
                        targetValue = 0f,
                        animationSpec = spring(dampingRatio = 0.86f, stiffness = 540f)
                    )
                }
                launch {
                    delay(delayMs)
                    state.alpha.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = 110)
                    )
                }
            }
        }
    }

    val mainRotation by animateFloatAsState(
        targetValue = if (isExpanded) -180f else 0f,
        animationSpec = spring(dampingRatio = 0.68f, stiffness = 420f),
        label = "fab_rotation"
    )

    // 轻盈的待机呼吸缩放（纯矢量缩放，无离屏模糊开销）
    val infiniteTransition = rememberInfiniteTransition(label = "fab_breathing")
    val breathingScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.032f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "fab_breath_scale"
    )
    val mainScale = if (isExpanded) 1f else breathingScale

    val mainSize = 64.dp
    val subSize = 56.dp
    val concentricCenterOffset = (mainSize - subSize) / 2 // 4.dp：令子按钮归零时与主按钮严格同心
    val bottomClearance = 8.dp
    val bridgePath = remember { Path() }

    Box(
        modifier = modifier
            .width(80.dp)
            .height(296.dp)
            .offset(x = 8.dp)
            .padding(bottom = bottomClearance),
        contentAlignment = Alignment.BottomCenter
    ) {
        // ==================== 底层：纯矢量液态过渡连接桥（仅过渡临近瞬间绘制） ====================
        val hasMovingSubItems = animStates.any {
            GooeyFabMotionSupport.isInteractiveVisible(it.scale.value, it.alpha.value)
        }
        if (hasMovingSubItems) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val centerX = size.width / 2f
                val mainRadius = (mainSize.toPx() / 2f) * mainScale
                val mainCenterY = size.height - mainSize.toPx() / 2f
                val subBaseRadius = subSize.toPx() / 2f
                val maxSurfaceGapPx = 10.dp.toPx()

                fun drawBridgeIfClose(
                    topCenterY: Float,
                    topRadius: Float,
                    topColor: Color,
                    topAlpha: Float,
                    bottomCenterY: Float,
                    bottomRadius: Float,
                    bottomColor: Color,
                    bottomAlpha: Float
                ) {
                    val bridgeAlpha = minOf(topAlpha, bottomAlpha).coerceIn(0f, 1f)
                    if (bridgeAlpha <= 0.02f) return

                    val geometry = GooeyFabMotionSupport.computeVerticalBridge(
                        centerX = centerX,
                        topCenterY = topCenterY,
                        topRadius = topRadius,
                        bottomCenterY = bottomCenterY,
                        bottomRadius = bottomRadius,
                        maxSurfaceGap = maxSurfaceGapPx
                    ) ?: return

                    bridgePath.reset()
                    bridgePath.moveTo(geometry.topLeft.x, geometry.topLeft.y)
                    bridgePath.lineTo(geometry.topRight.x, geometry.topRight.y)
                    bridgePath.cubicTo(
                        geometry.controlTopRight.x,
                        geometry.controlTopRight.y,
                        geometry.controlBottomRight.x,
                        geometry.controlBottomRight.y,
                        geometry.bottomRight.x,
                        geometry.bottomRight.y
                    )
                    bridgePath.lineTo(geometry.bottomLeft.x, geometry.bottomLeft.y)
                    bridgePath.cubicTo(
                        geometry.controlBottomLeft.x,
                        geometry.controlBottomLeft.y,
                        geometry.controlTopLeft.x,
                        geometry.controlTopLeft.y,
                        geometry.topLeft.x,
                        geometry.topLeft.y
                    )
                    bridgePath.close()

                    drawPath(
                        path = bridgePath,
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                topColor.copy(alpha = bridgeAlpha),
                                bottomColor.copy(alpha = bridgeAlpha)
                            ),
                            startY = topCenterY,
                            endY = bottomCenterY
                        )
                    )
                }

                // 依次连接相邻节点：Main <-> item[0] <-> item[1] <-> item[2]
                var prevCenterY = mainCenterY
                var prevRadius = mainRadius
                var prevColor = mainContainerColor
                var prevAlpha = 1f

                menuItems.forEachIndexed { index, item ->
                    val state = animStates[index]
                    val currScale = state.scale.value
                    val currAlpha = state.alpha.value
                    val currCenterY = mainCenterY - state.offsetDp.value.dp.toPx()
                    val currRadius = subBaseRadius * currScale

                    if (currRadius > 1f && currAlpha > 0.02f) {
                        drawBridgeIfClose(
                            topCenterY = currCenterY,
                            topRadius = currRadius,
                            topColor = item.containerColor,
                            topAlpha = currAlpha,
                            bottomCenterY = prevCenterY,
                            bottomRadius = prevRadius,
                            bottomColor = prevColor,
                            bottomAlpha = prevAlpha
                        )
                        prevCenterY = currCenterY
                        prevRadius = currRadius
                        prevColor = item.containerColor
                        prevAlpha = currAlpha
                    }
                }
            }
        }

        // ==================== 顶层：清晰锐利的 Material 3 交互按钮 ====================
        menuItems.forEachIndexed { index, item ->
            val state = animStates[index]
            val currentScale = state.scale.value
            val currentAlpha = state.alpha.value

            if (GooeyFabMotionSupport.isInteractiveVisible(currentScale, currentAlpha)) {
                Surface(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        isExpanded = false
                        item.onClick()
                    },
                    enabled = isExpanded && currentAlpha > 0.5f,
                    modifier = Modifier
                        .offset(y = -(concentricCenterOffset + state.offsetDp.value.dp))
                        .graphicsLayer {
                            scaleX = currentScale
                            scaleY = currentScale
                            alpha = currentAlpha
                        }
                        .size(subSize),
                    shape = CircleShape,
                    color = item.containerColor,
                    contentColor = item.contentColor,
                    shadowElevation = (4f * currentAlpha).dp,
                    border = BorderStroke(1.dp, item.borderColor)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = item.icon,
                            contentDescription = item.label,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
        }

        // 主按钮
        Surface(
            modifier = Modifier
                .graphicsLayer {
                    scaleX = mainScale
                    scaleY = mainScale
                }
                .size(mainSize),
            shape = CircleShape,
            color = mainContainerColor,
            contentColor = mainContentColor,
            shadowElevation = 6.dp,
            border = BorderStroke(1.dp, mainBorderColor)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .combinedClickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = rememberRipple(bounded = true, color = mainContentColor),
                        onClick = {
                            if (isExpanded) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                isExpanded = false
                            } else {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                defaultClickAction()
                            }
                        },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            isExpanded = !isExpanded
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                AnimatedContent(
                    targetState = isExpanded,
                    transitionSpec = {
                        (fadeIn(tween(180)) + scaleIn(initialScale = 0.8f, animationSpec = tween(180)))
                            .togetherWith(fadeOut(tween(180)) + scaleOut(targetScale = 0.8f, animationSpec = tween(180)))
                    },
                    label = "fab_icon"
                ) { expanded ->
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.Close else defaultIcon,
                        contentDescription = if (expanded) {
                            if (isZh) "收起" else "Collapse"
                        } else {
                            if (isZh) "添加任务" else "Add task"
                        },
                        modifier = Modifier
                            .size(30.dp)
                            .rotate(if (expanded) mainRotation else 0f)
                    )
                }
            }
        }
    }
}
