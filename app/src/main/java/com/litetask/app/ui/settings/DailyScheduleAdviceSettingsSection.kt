package com.litetask.app.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.litetask.app.util.DailyAdviceScheduleSupport
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 每日定时后台日程规划与通知提醒配置区域（位于 AI 配置卡片内，与 AiFeatureToggleRow 间距保持一致）。
 */
@Composable
internal fun DailyScheduleAdviceSettingsSection(
    isZh: Boolean,
    enabled: Boolean,
    notifyEnabled: Boolean,
    scheduleHour: Int,
    scheduleMinute: Int,
    nextTriggerMillis: Long?,
    lastRunAt: Long,
    lastRunStatus: String,
    lastRunError: String,
    isAiConfigured: Boolean,
    hasNotificationPermission: Boolean,
    canScheduleExactAlarms: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleNotify: (Boolean) -> Unit,
    onOpenTimePicker: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onOpenExactAlarmSettings: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        // 总开关：与上方 AiFeatureToggleRow 采用完全一致的 12.dp 垂直间距与 3.dp 标题副文间距
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp)
            ) {
                Text(
                    text = if (isZh) "每日定时后台日程规划" else "Daily Background Schedule Planning",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = if (isZh) {
                        "按设定时间在后台自动分析待办与日历，提前生成今日日程规划"
                    } else {
                        "Automatically analyze tasks & calendar in the background at your scheduled time"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = MaterialTheme.typography.bodySmall.lineHeight * 1.15f
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = onToggleEnabled
            )
        }

        AnimatedVisibility(
            visible = enabled,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            // 将从属于“每日定时后台日程规划”的子配置收纳在统一的柔和分组容器内，层级清晰、左右齐整
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // 每日分析时间选择行
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onOpenTimePicker)
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Schedule,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = if (isZh) "每日后台分析时间" else "Daily Analysis Time",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                nextTriggerMillis?.let { nextMillis ->
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = formatNextTriggerLabel(nextMillis, isZh),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f)
                        ) {
                            Text(
                                text = DailyAdviceScheduleSupport.formatScheduleTime(scheduleHour, scheduleMinute),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                    // 完成后发送通知提醒子开关
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp)
                        ) {
                            Text(
                                text = if (isZh) "分析完成后发送通知提醒" else "Notify When Plan Is Ready",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = if (isZh) {
                                    "在通知栏展示规划摘要并点击直达；关闭后仅静默缓存"
                                } else {
                                    "Post a summary alert that opens the plan; when off, cache silently"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                lineHeight = MaterialTheme.typography.bodySmall.lineHeight * 1.15f
                            )
                        }
                        Switch(
                            checked = notifyEnabled,
                            onCheckedChange = onToggleNotify
                        )
                    }

                    // 配置或权限提示条
                    if (!isAiConfigured) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = if (isZh) {
                                    "尚未配置上方 AI 接口凭证，后台定时分析将暂不执行"
                                } else {
                                    "AI credentials above are not configured yet; scheduled runs will be skipped."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    } else if (notifyEnabled && !hasNotificationPermission) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = if (isZh) {
                                        "未授予通知权限，完成后无法弹出通知"
                                    } else {
                                        "Notification permission is off; alerts won't appear."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = onRequestNotificationPermission) {
                                    Text(if (isZh) "去授权" else "Allow")
                                }
                            }
                        }
                    } else if (!canScheduleExactAlarms) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = if (isZh) {
                                        "未开精确闹钟权限，将在设定时间附近执行"
                                    } else {
                                        "Exact alarms disabled; runs near the scheduled time."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = onOpenExactAlarmSettings) {
                                    Text(if (isZh) "去设置" else "Settings")
                                }
                            }
                        }
                    }

                    // 上次后台执行状态记录
                    if (lastRunAt > 0L) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = if (lastRunStatus == DailyAdviceScheduleSupport.STATUS_FAILED) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.8f)
                                },
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = formatLastRunLabel(lastRunAt, lastRunStatus, lastRunError, isZh),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 每日定时分析时间选择弹窗：
 * - 单行等宽快捷时间胶囊（不折行）
 * - 居中的 Material 3 24 小时表盘 / 键盘输入切换
 * - 底部左侧图标切换模式，右侧取消与保存按钮，遵循标准 MD3 时间弹窗排版
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DailyAdviceTimePickerDialog(
    isZh: Boolean,
    initialHour: Int,
    initialMinute: Int,
    onDismiss: () -> Unit,
    onConfirm: (hour: Int, minute: Int) -> Unit
) {
    var seedHour by remember { mutableIntStateOf(initialHour.coerceIn(0, 23)) }
    var seedMinute by remember { mutableIntStateOf(initialMinute.coerceIn(0, 59)) }
    var seedVersion by remember { mutableIntStateOf(0) }
    var useKeyboardInput by remember { mutableStateOf(false) }

    val presets = remember {
        listOf(7 to 30, 8 to 0, 9 to 0, 21 to 30)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
        ) {
            key(seedVersion) {
                val pickerState = rememberTimePickerState(
                    initialHour = seedHour,
                    initialMinute = seedMinute,
                    is24Hour = true
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = if (isZh) "设置每日后台分析时间" else "Daily Analysis Time",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 14.dp)
                    )

                    // 4 个等宽快捷时间胶囊（自定义紧凑 Surface，彻底避免 FilterChip 宽内边距导致折行）
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        presets.forEach { (h, m) ->
                            val isSelected = pickerState.hour == h && pickerState.minute == m
                            val label = DailyAdviceScheduleSupport.formatScheduleTime(h, m)
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surface
                                },
                                border = if (isSelected) {
                                    null
                                } else {
                                    BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        seedHour = h
                                        seedMinute = m
                                        seedVersion++
                                    }
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    if (useKeyboardInput) {
                        TimeInput(state = pickerState)
                    } else {
                        TimePicker(state = pickerState)
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // 标准 MD3 底部栏：左下角切换键盘/表盘，右下角取消与保存
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        IconButton(
                            onClick = {
                                seedHour = pickerState.hour
                                seedMinute = pickerState.minute
                                useKeyboardInput = !useKeyboardInput
                            }
                        ) {
                            Icon(
                                imageVector = if (useKeyboardInput) Icons.Default.Schedule else Icons.Default.Keyboard,
                                contentDescription = if (useKeyboardInput) {
                                    if (isZh) "切换为表盘选择" else "Switch to clock dial"
                                } else {
                                    if (isZh) "切换为键盘输入" else "Switch to keyboard input"
                                },
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            TextButton(onClick = onDismiss) {
                                Text(if (isZh) "取消" else "Cancel")
                            }
                            Button(
                                onClick = { onConfirm(pickerState.hour, pickerState.minute) },
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(if (isZh) "保存时间" else "Save")
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatNextTriggerLabel(nextMillis: Long, isZh: Boolean): String {
    val zone = ZoneId.systemDefault()
    val nowMillis = System.currentTimeMillis()
    val targetZdt = Instant.ofEpochMilli(nextMillis).atZone(zone)
    val timeText = DateTimeFormatter.ofPattern("HH:mm", Locale.US).format(targetZdt)
    val isToday = DailyAdviceScheduleSupport.isSameLocalDate(nextMillis, nowMillis, zone)
    return if (isZh) {
        if (isToday) "下次计划：今天 $timeText" else "下次计划：明天 $timeText"
    } else {
        if (isToday) "Next run: Today $timeText" else "Next run: Tomorrow $timeText"
    }
}

private fun formatLastRunLabel(
    lastRunAt: Long,
    status: String,
    error: String,
    isZh: Boolean
): String {
    val zdt = Instant.ofEpochMilli(lastRunAt).atZone(ZoneId.systemDefault())
    val timeStr = DateTimeFormatter.ofPattern("MM/dd HH:mm", Locale.US).format(zdt)
    val statusStr = when (status) {
        DailyAdviceScheduleSupport.STATUS_SUCCESS -> if (isZh) "成功" else "Success"
        DailyAdviceScheduleSupport.STATUS_SKIPPED_RECENT -> if (isZh) "近期已生成（已跳过）" else "Skipped (recent)"
        DailyAdviceScheduleSupport.STATUS_SKIPPED_NO_KEY -> if (isZh) "未配置密钥（已跳过）" else "Skipped (no API key)"
        DailyAdviceScheduleSupport.STATUS_FAILED -> {
            val detail = error.trim().take(36)
            if (isZh) {
                if (detail.isNotEmpty()) "失败：$detail" else "失败"
            } else {
                if (detail.isNotEmpty()) "Failed: $detail" else "Failed"
            }
        }
        else -> if (isZh) "已完成" else "Done"
    }
    return if (isZh) "上次后台执行：$timeStr（$statusStr）" else "Last background run: $timeStr ($statusStr)"
}
