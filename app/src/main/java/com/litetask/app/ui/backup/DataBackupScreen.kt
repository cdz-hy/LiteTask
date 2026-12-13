package com.litetask.app.ui.backup

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.EventAvailable
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.litetask.app.ui.components.CalendarSyncGuideDialog
import com.litetask.app.ui.components.CalendarSyncSettingsPanel
import com.litetask.app.ui.components.SettingsBackupSheet
import com.litetask.app.ui.components.formatSyncTime
import com.litetask.app.ui.components.rememberCalendarPermissionRequester
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.litetask.app.util.AppLocaleManager
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DataBackupScreen(
    onNavigateBack: () -> Unit,
    viewModel: DataBackupViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val isZh = AppLocaleManager.isChinese(context)
    val uiState by viewModel.uiState.collectAsState()
    val calendarState by viewModel.calendarSyncStore.state.collectAsState()
    val scope = rememberCoroutineScope()

    // 防抖状态
    var isNavigating by remember { mutableStateOf(false) }
    var showGuideDialog by remember { mutableStateOf(false) }
    var showSyncSettingsSheet by remember { mutableStateOf(false) }
    var showSettingsBackupSheet by remember { mutableStateOf(false) }

    val runWithCalendarPermission = rememberCalendarPermissionRequester(viewModel.calendarSyncStore)
    
    // 导出文件选择器（.zip 完整包，包含数据库与本地受管附件）
    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    context.contentResolver.openOutputStream(uri)?.let { outputStream ->
                        viewModel.exportData(outputStream)
                    }
                } catch (e: Exception) {
                    Toast.makeText(context, if (isZh) "导出失败: ${e.message}" else "Export failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // 导入文件选择器
    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    context.contentResolver.openInputStream(uri)?.let { inputStream ->
                        viewModel.importData(inputStream)
                    }
                } catch (e: Exception) {
                    Toast.makeText(context, if (isZh) "导入失败: ${e.message}" else "Import failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // 导出 ICS 日历文件选择器
    val exportIcsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/calendar")
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    context.contentResolver.openOutputStream(uri)?.let { outputStream ->
                        viewModel.exportIcs(outputStream)
                    }
                } catch (e: Exception) {
                    Toast.makeText(context, if (isZh) "ICS 导出失败: ${e.message}" else "ICS export failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // 导入 ICS 日历文件选择器
    val importIcsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    context.contentResolver.openInputStream(uri)?.let { inputStream ->
                        viewModel.importIcs(inputStream)
                    }
                } catch (e: Exception) {
                    Toast.makeText(context, if (isZh) "ICS 导入失败: ${e.message}" else "ICS import failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // 处理 UI 状态变化
    LaunchedEffect(uiState) {
        when (val state = uiState) {
            is BackupUiState.Success -> {
                Toast.makeText(context, state.message, Toast.LENGTH_LONG).show()
                viewModel.resetState()
            }
            is BackupUiState.Error -> {
                Toast.makeText(context, state.message, Toast.LENGTH_LONG).show()
                viewModel.resetState()
            }
            else -> {}
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (isZh) "数据管理" else "Data & Backup", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (!isNavigating) {
                                isNavigating = true
                                onNavigateBack()
                            }
                        },
                        enabled = !isNavigating
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { showSyncSettingsSheet = true }) {
                        Icon(Icons.Default.Tune, contentDescription = if (isZh) "日历同步设置" else "Calendar Sync Settings")
                    }
                    IconButton(onClick = { showGuideDialog = true }) {
                        Icon(Icons.Default.HelpOutline, contentDescription = if (isZh) "日历互通说明" else "Calendar Sync Guide")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer
                )
            )
        }
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Text(
                    text = if (isZh) "备份与恢复" else "Backup & Restore",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
            }

            item {
                BackupActionCard(
                    title = if (isZh) "导出完整数据备份 (.zip)" else "Export Full Backup (.zip)",
                    description = if (isZh) {
                        "把全部任务、受管文件附件、分类、专注统计、常去地点、个人画像、AI 历史与日程建议打包为本地压缩包（.zip），换机也不丢失附件。"
                    } else {
                        "Package all tasks, managed attachments, categories, focus stats, saved places, user profile, AI history, and schedule advice into a local .zip archive."
                    },
                    icon = Icons.Default.CloudUpload,
                    onClick = {
                        val timestamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.ROOT).format(Date())
                        exportLauncher.launch("LiteTask_Backup_$timestamp.zip")
                    }
                )
            }

            item {
                BackupActionCard(
                    title = if (isZh) "从备份文件恢复" else "Restore from Backup",
                    description = if (isZh) {
                        "支持新版 .zip 完整备份包（自动还原附件文件）与旧版 .json 备份文件，已有任务和常去地点会自动合并去重。"
                    } else {
                        "Supports full .zip backups (with attachments) and legacy .json files. Existing tasks and saved places are merged and deduplicated automatically."
                    },
                    icon = Icons.Default.CloudDownload,
                    onClick = {
                        importLauncher.launch(arrayOf("application/zip", "application/json", "application/octet-stream", "*/*"))
                    }
                )
            }

            item {
                BackupActionCard(
                    title = if (isZh) "快捷导出 / 导入配置与密钥" else "Quick Export / Import Settings & Keys",
                    description = if (isZh) {
                        "单独备份或恢复 AI / 语音 / 高德地图 API Key 与全部偏好开关，支持 .json 文件、剪贴板一键粘贴及 AES-256-GCM 口令加密。"
                    } else {
                        "Back up or restore AI, Speech, and AMap API keys plus all app preferences via .json file or clipboard, with optional AES-256-GCM encryption."
                    },
                    icon = Icons.Default.Key,
                    onClick = {
                        showSettingsBackupSheet = true
                    }
                )
            }

            item {
                val targetCalendarSummary = remember(
                    calendarState.targetCalendarId,
                    calendarState.targetCalendarName,
                    calendarState.writableCalendars
                ) {
                    if (calendarState.targetCalendarId <= 0L) {
                        if (isZh) "自动选择主日历（无账户则创建 LiteTask）" else "Auto-select primary calendar (creates LiteTask if none)"
                    } else {
                        calendarState.writableCalendars
                            .firstOrNull { it.id == calendarState.targetCalendarId }
                            ?.let { "${it.displayName} (${it.accountName})" }
                            ?: calendarState.targetCalendarName.ifBlank {
                                if (isZh) "自动选择主日历" else "Auto-select primary calendar"
                            }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
                ElevatedCard(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.elevatedCardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CalendarMonth,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = if (isZh) "日历互通与当前策略" else "Calendar Sync & Policy",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Surface(
                                onClick = {
                                    if (!calendarState.hasCalendarPermission) {
                                        runWithCalendarPermission {}
                                    } else {
                                        showSyncSettingsSheet = true
                                    }
                                },
                                shape = RoundedCornerShape(8.dp),
                                color = if (calendarState.hasCalendarPermission) {
                                    Color(0xFF4CAF50).copy(alpha = 0.14f)
                                } else {
                                    MaterialTheme.colorScheme.errorContainer
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = if (calendarState.hasCalendarPermission) {
                                            Icons.Default.CheckCircle
                                        } else {
                                            Icons.Default.WarningAmber
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                        tint = if (calendarState.hasCalendarPermission) {
                                            Color(0xFF2E7D32)
                                        } else {
                                            MaterialTheme.colorScheme.error
                                        }
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = if (calendarState.hasCalendarPermission) {
                                            if (isZh) "日历已授权" else "Authorized"
                                        } else {
                                            if (isZh) "待授权限" else "Needs Permission"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (calendarState.hasCalendarPermission) {
                                            Color(0xFF2E7D32)
                                        } else {
                                            MaterialTheme.colorScheme.error
                                        }
                                    )
                                }
                            }
                        }

                        Text(
                            text = if (isZh) "目标系统日历：$targetCalendarSummary" else "Target calendar: $targetCalendarSummary",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (isZh) {
                                "同步策略：自动推送 ${if (calendarState.autoPushEnabled) "已开启" else "未开启"} · " +
                                    "导入未来 ${calendarState.pullDaysAhead} 天 · " +
                                    "同步提醒 ${if (calendarState.syncReminders) "开启" else "关闭"}"
                            } else {
                                "Policy: Auto-push ${if (calendarState.autoPushEnabled) "On" else "Off"} · " +
                                    "Pull next ${calendarState.pullDaysAhead}d · " +
                                    "Reminders ${if (calendarState.syncReminders) "On" else "Off"}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (isZh) {
                                "最近同步：推送 ${formatSyncTime(calendarState.lastPushAt, isZh)} · 导入 ${formatSyncTime(calendarState.lastPullAt, isZh)}"
                            } else {
                                "Last sync: Push ${formatSyncTime(calendarState.lastPushAt, isZh)} · Import ${formatSyncTime(calendarState.lastPullAt, isZh)}"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                        ) {
                            OutlinedButton(onClick = { showGuideDialog = true }) {
                                Text(if (isZh) "完整说明" else "Full Guide")
                            }
                            FilledTonalButton(onClick = { showSyncSettingsSheet = true }) {
                                Text(if (isZh) "同步设置" else "Sync Settings")
                            }
                        }
                    }
                }
            }

            item {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (isZh) "通用日历文件导入与导出" else "Universal Calendar File (.ics)",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
            }

            item {
                BackupActionCard(
                    title = if (isZh) "导出为通用日历文件 (.ics)" else "Export as Calendar File (.ics)",
                    description = if (isZh) {
                        "生成苹果日历、Google 日历、Outlook 等都能打开的日程文件（${if (calendarState.icsExportIncludeDone) "包含已完成/已过期任务" else "只导进行中任务"}，${if (calendarState.syncReminders) "附带提醒时间" else "不附带提醒"}）。"
                    } else {
                        "Creates an .ics file compatible with Apple Calendar, Google Calendar, and Outlook (${if (calendarState.icsExportIncludeDone) "includes completed/expired" else "active tasks only"}, ${if (calendarState.syncReminders) "with reminders" else "no reminders"})."
                    },
                    icon = Icons.Default.CalendarMonth,
                    onClick = {
                        val timestamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.ROOT).format(Date())
                        exportIcsLauncher.launch("LiteTask_Schedule_$timestamp.ics")
                    }
                )
            }

            item {
                BackupActionCard(
                    title = if (isZh) "从日历文件导入日程" else "Import Schedule from .ics",
                    description = if (isZh) {
                        "从其他日历软件导出的文件导入日程并自动恢复提醒；软件里已有同时间同名任务会自动跳过。"
                    } else {
                        "Import events and reminders from .ics files exported by other calendar apps; matching title & time entries are skipped."
                    },
                    icon = Icons.Default.FileDownload,
                    onClick = {
                        importIcsLauncher.launch(arrayOf("text/calendar", "application/ics", "*/*"))
                    }
                )
            }

            item {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (isZh) "手机系统日历双向同步" else "System Calendar Two-Way Sync",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
            }

            item {
                val pushTargetLabel = remember(calendarState.targetCalendarId, calendarState.targetCalendarName, calendarState.writableCalendars) {
                    if (calendarState.targetCalendarId <= 0L) {
                        if (isZh) "默认手机日历" else "Default System Calendar"
                    } else {
                        calendarState.writableCalendars
                            .firstOrNull { it.id == calendarState.targetCalendarId }
                            ?.displayName
                            ?: calendarState.targetCalendarName.ifBlank { if (isZh) "默认手机日历" else "Default System Calendar" }
                    }
                }
                BackupActionCard(
                    title = if (isZh) "同步任务到手机日历" else "Sync Tasks to System Calendar",
                    description = if (isZh) {
                        "把${if (calendarState.pushIncludeDone) "全部任务（已完成会自动标出）" else "进行中任务"}写入「$pushTargetLabel」" +
                            "（修改后再次同步会直接更新原条目${if (calendarState.syncReminders) "，附带系统提醒" else ""}）。"
                    } else {
                        "Write ${if (calendarState.pushIncludeDone) "all tasks (completed marked)" else "active tasks"} to \"$pushTargetLabel\"" +
                            " (subsequent syncs update existing events${if (calendarState.syncReminders) " with system reminders" else ""})."
                    },
                    icon = Icons.Default.Sync,
                    onClick = {
                        runWithCalendarPermission {
                            scope.launch { viewModel.pushToSystemCalendar() }
                        }
                    }
                )
            }

            item {
                BackupActionCard(
                    title = if (isZh) "从系统日历导入日程" else "Import Events from System Calendar",
                    description = if (isZh) {
                        "读取系统日历未来 ${calendarState.pullDaysAhead} 天内的外部日程并导入 LiteTask（自动过滤本应用同步事件并防重）。"
                    } else {
                        "Read external events in the next ${calendarState.pullDaysAhead} days into LiteTask (app-synced events and duplicates are filtered out)."
                    },
                    icon = Icons.Default.EventAvailable,
                    onClick = {
                        runWithCalendarPermission {
                            scope.launch { viewModel.importFromSystemCalendar() }
                        }
                    }
                )
            }
            
            if (uiState is BackupUiState.Loading || uiState is BackupUiState.Importing) {
                item {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(top = 32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                }
            }
        }
    }

    if (showSyncSettingsSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showSyncSettingsSheet = false },
            sheetState = sheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (isZh) "日历互通与同步设置" else "Calendar Sync Settings",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                CalendarSyncSettingsPanel(
                    store = viewModel.calendarSyncStore,
                    onRequestCalendarPermission = { runWithCalendarPermission {} },
                    onOpenGuide = {
                        showSyncSettingsSheet = false
                        showGuideDialog = true
                    }
                )
            }
        }
    }

    if (showGuideDialog) {
        CalendarSyncGuideDialog(onDismiss = { showGuideDialog = false })
    }

    if (showSettingsBackupSheet) {
        SettingsBackupSheet(
            currentSummary = remember(showSettingsBackupSheet) {
                viewModel.getCurrentSettingsSummary()
            },
            onExportJson = { includeCreds, includePrefs, passphrase ->
                viewModel.exportSettingsJson(includeCreds, includePrefs, passphrase)
            },
            onImportPayload = { payload, restoreCreds, restorePrefs, preserveKeys ->
                viewModel.importSettingsPayload(payload, restoreCreds, restorePrefs, preserveKeys)
            },
            onDismiss = { showSettingsBackupSheet = false }
        )
    }
}

@Composable
fun BackupActionCard(
    title: String,
    description: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit
) {
    ElevatedCard(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Row(
            modifier = Modifier
                .padding(16.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(48.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
            
            Spacer(modifier = Modifier.width(16.dp))
            
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            
            Icon(
                imageVector = Icons.Default.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
