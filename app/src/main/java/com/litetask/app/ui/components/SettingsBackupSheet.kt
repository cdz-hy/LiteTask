package com.litetask.app.ui.components

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.litetask.app.data.model.EncryptedSettingsEnvelope
import com.litetask.app.data.model.SettingsBackupInspectResult
import com.litetask.app.data.model.SettingsBackupPayload
import com.litetask.app.data.model.SettingsBackupSummary
import com.litetask.app.data.model.SettingsImportStats
import com.litetask.app.util.AppLocaleManager
import com.litetask.app.util.SettingsBackupCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 配置与 API Key 快捷导出 / 导入恢复底部弹窗。
 * 支持 .json 配置文件与剪贴板一键流转，并支持可选 AES-256-GCM 口令加密与导入前预览确认。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsBackupSheet(
    currentSummary: SettingsBackupSummary,
    onExportJson: (includeCredentials: Boolean, includePreferences: Boolean, passphrase: String?) -> String,
    onImportPayload: (
        payload: SettingsBackupPayload,
        restoreCredentials: Boolean,
        restorePreferences: Boolean,
        preserveExistingNonEmptyKeys: Boolean
    ) -> SettingsImportStats,
    onDismiss: () -> Unit,
    initialTab: Int = 0
) {
    val context = LocalContext.current
    val isZh = AppLocaleManager.isChinese(context)
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var selectedTab by remember { mutableStateOf(initialTab.coerceIn(0, 1)) }

    // ===== 导出状态 =====
    var exportCredentials by remember { mutableStateOf(true) }
    var exportPreferences by remember { mutableStateOf(true) }
    var exportPassphrase by remember { mutableStateOf("") }
    var showExportPassphrase by remember { mutableStateOf(false) }
    var pendingExportJson by remember { mutableStateOf<String?>(null) }

    // ===== 导入状态 =====
    var pasteInput by remember { mutableStateOf("") }
    var showPasteEditor by remember { mutableStateOf(false) }
    var importError by remember { mutableStateOf<String?>(null) }
    var encryptedEnvelope by remember { mutableStateOf<EncryptedSettingsEnvelope?>(null) }
    var decryptPassphrase by remember { mutableStateOf("") }
    var showDecryptPassphrase by remember { mutableStateOf(false) }
    var parsedPayload by remember { mutableStateOf<SettingsBackupPayload?>(null) }
    var parsedSummary by remember { mutableStateOf<SettingsBackupSummary?>(null) }
    var restoreCredentials by remember { mutableStateOf(true) }
    var restorePreferences by remember { mutableStateOf(true) }
    var preserveExistingKeys by remember { mutableStateOf(true) }

    fun handleIncomingRawText(rawText: String) {
        importError = null
        encryptedEnvelope = null
        parsedPayload = null
        parsedSummary = null
        decryptPassphrase = ""

        when (val result = SettingsBackupCodec.inspect(rawText)) {
            is SettingsBackupInspectResult.Plain -> {
                parsedPayload = result.payload
                parsedSummary = result.summary
                restoreCredentials = result.summary.hasCredentials
                restorePreferences = result.summary.hasPreferences
                showPasteEditor = false
            }
            is SettingsBackupInspectResult.Encrypted -> {
                encryptedEnvelope = result.envelope
                showPasteEditor = false
            }
            is SettingsBackupInspectResult.Invalid -> {
                importError = result.reason
            }
        }
    }

    val exportFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val content = pendingExportJson
        pendingExportJson = null
        if (uri != null && content != null) {
            scope.launch {
                val result = runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(content.toByteArray(Charsets.UTF_8))
                        } ?: error(if (isZh) "无法打开写入流" else "Unable to open output stream")
                    }
                }
                result.onSuccess {
                    Toast.makeText(context, if (isZh) "配置文件已成功导出" else "Settings exported successfully", Toast.LENGTH_SHORT).show()
                    onDismiss()
                }.onFailure { err ->
                    Toast.makeText(context, if (isZh) "导出失败：${err.message}" else "Export failed: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val importFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val readResult = runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                            it.readText()
                        } ?: error(if (isZh) "无法读取文件内容" else "Unable to read file content")
                    }
                }
                readResult.onSuccess { text ->
                    handleIncomingRawText(text)
                }.onFailure { err ->
                    importError = if (isZh) "文件读取失败：${err.message}" else "Failed to read file: ${err.message}"
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Key,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Column {
                    Text(
                        text = if (isZh) "配置与密钥快捷迁移" else "Quick Settings & Keys Migration",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (isZh) "一键导出或恢复 API Key、服务凭证与全部偏好设置" else "One-tap export or restore for API keys, credentials, and all app preferences",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            SegmentedTabBar(
                tabs = if (isZh) listOf("快捷导出", "导入恢复") else listOf("Export", "Import"),
                selectedIndex = selectedTab,
                onSelectTab = {
                    selectedTab = it
                    importError = null
                }
            )

            if (selectedTab == 0) {
                // ==================== 快捷导出 ====================
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = if (isZh) "选择导出范围" else "Export Scope",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )

                        SettingsCheckOptionRow(
                            checked = exportCredentials,
                            onCheckedChange = { exportCredentials = it },
                            title = if (isZh) "API 密钥与服务凭证" else "API Keys & Service Credentials",
                            subtitle = buildCurrentCredentialSubtitle(currentSummary)
                        )

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        SettingsCheckOptionRow(
                            checked = exportPreferences,
                            onCheckedChange = { exportPreferences = it },
                            title = if (isZh) "常规偏好与功能开关" else "Preferences & Feature Toggles",
                            subtitle = if (isZh) {
                                "默认视图/按钮、列表排序、提醒方式、AI 开关与日历同步偏好（共 ${currentSummary.preferenceItemCount} 项）"
                            } else {
                                "Default view/FAB, sorting, reminder mode, AI toggles & calendar sync preferences (${currentSummary.preferenceItemCount} items)"
                            }
                        )
                    }
                }

                OutlinedTextField(
                    value = exportPassphrase,
                    onValueChange = { exportPassphrase = it },
                    label = { Text(if (isZh) "导出加密口令（可选，留空明文导出）" else "Encryption Passphrase (optional; blank for plain JSON)") },
                    placeholder = { Text(if (isZh) "填写口令将启用 AES-256-GCM 加密保护" else "Enter passphrase for AES-256-GCM encryption") },
                    leadingIcon = {
                        Icon(
                            imageVector = if (exportPassphrase.isBlank()) Icons.Default.LockOpen else Icons.Default.Lock,
                            contentDescription = null
                        )
                    },
                    trailingIcon = {
                        IconButton(onClick = { showExportPassphrase = !showExportPassphrase }) {
                            Icon(
                                imageVector = if (showExportPassphrase) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (showExportPassphrase) {
                                    if (isZh) "隐藏口令" else "Hide passphrase"
                                } else {
                                    if (isZh) "显示口令" else "Show passphrase"
                                }
                            )
                        }
                    },
                    visualTransformation = if (showExportPassphrase) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                val isEncrypted = exportPassphrase.isNotBlank()
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (isEncrypted) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                    } else if (exportCredentials) {
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = if (isEncrypted) Icons.Default.Shield else Icons.Default.WarningAmber,
                            contentDescription = null,
                            tint = if (isEncrypted) {
                                MaterialTheme.colorScheme.primary
                            } else if (exportCredentials) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = when {
                                isEncrypted -> if (isZh) {
                                    "将使用 AES-256-GCM + PBKDF2 对整份配置加密，导入恢复时需输入同一口令。"
                                } else {
                                    "Encrypts the entire backup using AES-256-GCM + PBKDF2. You will need this passphrase to restore."
                                }
                                exportCredentials -> if (isZh) {
                                    "明文导出包含 API Key 等敏感凭证，请妥善保管并避免公开分享；建议设置口令加密。"
                                } else {
                                    "Plaintext export contains sensitive API keys. Store safely and avoid public sharing; encryption is recommended."
                                }
                                else -> if (isZh) {
                                    "当前仅导出非敏感的偏好设置项，不含任何 API 密钥。"
                                } else {
                                    "Exports non-sensitive preferences only, without any API keys."
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                val canExport = exportCredentials || exportPreferences
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            val json = onExportJson(
                                exportCredentials,
                                exportPreferences,
                                exportPassphrase.takeIf { it.isNotBlank() }
                            )
                            copySettingsToClipboard(
                                context = context,
                                text = json,
                                isSensitive = exportCredentials && exportPassphrase.isBlank()
                            )
                            Toast.makeText(
                                context,
                                if (exportPassphrase.isNotBlank()) {
                                    if (isZh) "加密配置已复制到剪贴板" else "Encrypted settings copied to clipboard"
                                } else {
                                    if (isZh) "配置已复制到剪贴板，请妥善保管" else "Settings copied to clipboard; keep them safe"
                                },
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        enabled = canExport,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isZh) "复制配置" else "Copy")
                    }

                    Button(
                        onClick = {
                            val json = onExportJson(
                                exportCredentials,
                                exportPreferences,
                                exportPassphrase.takeIf { it.isNotBlank() }
                            )
                            pendingExportJson = json
                            val timestamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.ROOT).format(Date())
                            val prefix = if (exportPassphrase.isNotBlank()) "LiteTask_Settings_Encrypted" else "LiteTask_Settings"
                            exportFileLauncher.launch("${prefix}_$timestamp.json")
                        },
                        enabled = canExport,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.FileUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isZh) "导出文件" else "Export File")
                    }
                }
            } else {
                // ==================== 快捷导入恢复 ====================
                if (parsedPayload == null && encryptedEnvelope == null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = {
                                importError = null
                                importFileLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.FileDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (isZh) "选择文件" else "Choose File")
                        }

                        FilledTonalButton(
                            onClick = {
                                val clipText = readClipboardText(context)
                                if (clipText.isNullOrBlank()) {
                                    importError = if (isZh) "剪贴板为空，请先复制导出的配置文本" else "Clipboard is empty; copy an exported backup first"
                                } else {
                                    pasteInput = clipText
                                    handleIncomingRawText(clipText)
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (isZh) "读剪贴板" else "Paste Clipboard")
                        }
                    }

                    TextButton(
                        onClick = { showPasteEditor = !showPasteEditor },
                        modifier = Modifier.align(Alignment.End)
                    ) {
                        Text(
                            if (showPasteEditor) {
                                if (isZh) "收起手动粘贴框" else "Hide Manual Paste Box"
                            } else {
                                if (isZh) "或手动粘贴配置 JSON 文本" else "Or Paste Settings JSON Manually"
                            }
                        )
                    }

                    AnimatedVisibility(visible = showPasteEditor) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = pasteInput,
                                onValueChange = {
                                    pasteInput = it
                                    importError = null
                                },
                                label = { Text(if (isZh) "粘贴 LiteTask 配置 JSON" else "Paste LiteTask Settings JSON") },
                                placeholder = { Text("{\"format\":\"litetask_settings\", ...}") },
                                minLines = 4,
                                maxLines = 6,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                onClick = { handleIncomingRawText(pasteInput) },
                                enabled = pasteInput.isNotBlank(),
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(if (isZh) "解析并预览配置" else "Parse & Preview")
                            }
                        }
                    }
                }

                // 加密包解锁界面
                encryptedEnvelope?.let { envelope ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Column {
                                Text(
                                    text = if (isZh) "已识别到加密配置包（AES-256-GCM）" else "Encrypted Backup Detected (AES-256-GCM)",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = if (isZh) "导出时间：${formatExportTime(envelope.exportedAt, isZh)}" else "Exported: ${formatExportTime(envelope.exportedAt, isZh)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = decryptPassphrase,
                        onValueChange = {
                            decryptPassphrase = it
                            importError = null
                        },
                        label = { Text(if (isZh) "输入解密口令" else "Enter Decryption Passphrase") },
                        leadingIcon = { Icon(Icons.Default.Key, contentDescription = null) },
                        trailingIcon = {
                            IconButton(onClick = { showDecryptPassphrase = !showDecryptPassphrase }) {
                                Icon(
                                    imageVector = if (showDecryptPassphrase) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = null
                                )
                            }
                        },
                        visualTransformation = if (showDecryptPassphrase) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                encryptedEnvelope = null
                                decryptPassphrase = ""
                                importError = null
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(if (isZh) "重新选择" else "Choose Another")
                        }
                        Button(
                            onClick = {
                                SettingsBackupCodec.decrypt(envelope, decryptPassphrase)
                                    .onSuccess { decrypted ->
                                        val summary = SettingsBackupCodec.summarize(decrypted)
                                        encryptedEnvelope = null
                                        parsedPayload = decrypted
                                        parsedSummary = summary
                                        restoreCredentials = summary.hasCredentials
                                        restorePreferences = summary.hasPreferences
                                        importError = null
                                    }
                                    .onFailure { err ->
                                        importError = err.message ?: if (isZh) "解密失败" else "Decryption failed"
                                    }
                            },
                            enabled = decryptPassphrase.isNotBlank(),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(if (isZh) "解锁并预览" else "Unlock & Preview")
                        }
                    }
                }

                // 解析成功后的导入预览确认界面
                val payload = parsedPayload
                val summary = parsedSummary
                if (payload != null && summary != null) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Column {
                                    Text(
                                        text = if (isZh) "配置解析成功，确认恢复内容" else "Backup Parsed — Confirm Restore Scope",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = if (isZh) "导出时间：${formatExportTime(summary.exportedAt, isZh)}" else "Exported: ${formatExportTime(summary.exportedAt, isZh)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            val badges = buildCredentialBadges(summary)
                            if (badges.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    badges.forEach { badge ->
                                        Surface(
                                            shape = RoundedCornerShape(8.dp),
                                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                        ) {
                                            Text(
                                                text = badge,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                            if (summary.hasCredentials) {
                                SettingsCheckOptionRow(
                                    checked = restoreCredentials,
                                    onCheckedChange = { restoreCredentials = it },
                                    title = if (isZh) "恢复 API 密钥与服务凭证" else "Restore API Keys & Service Credentials",
                                    subtitle = buildCurrentCredentialSubtitle(summary)
                                )
                            }

                            if (summary.hasPreferences) {
                                SettingsCheckOptionRow(
                                    checked = restorePreferences,
                                    onCheckedChange = { restorePreferences = it },
                                    title = if (isZh) "恢复常规偏好与功能开关" else "Restore Preferences & Feature Toggles",
                                    subtitle = if (isZh) {
                                        "包含 ${summary.preferenceItemCount} 项应用偏好与能力开关"
                                    } else {
                                        "Includes ${summary.preferenceItemCount} preference and feature settings"
                                    }
                                )
                            }

                            if (summary.hasCredentials && restoreCredentials) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                SettingsCheckOptionRow(
                                    checked = preserveExistingKeys,
                                    onCheckedChange = { preserveExistingKeys = it },
                                    title = if (isZh) "保留本地已有密钥（不覆盖空项）" else "Keep Existing Local Keys (Do Not Clear with Blanks)",
                                    subtitle = if (isZh) {
                                        "开启后，备份中未填写的服务商密钥不会清空当前设备已保存的密钥"
                                    } else {
                                        "Blank provider keys in the backup will not overwrite existing keys on this device"
                                    }
                                )
                            }
                        }
                    }

                    val canApply = (summary.hasCredentials && restoreCredentials) ||
                        (summary.hasPreferences && restorePreferences)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                parsedPayload = null
                                parsedSummary = null
                                importError = null
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(if (isZh) "重新选择" else "Choose Another")
                        }
                        Button(
                            onClick = {
                                val stats = onImportPayload(
                                    payload,
                                    restoreCredentials,
                                    restorePreferences,
                                    preserveExistingKeys
                                )
                                val msg = buildString {
                                    if (isZh) {
                                        append("配置已恢复：")
                                        val parts = mutableListOf<String>()
                                        if (stats.restoredCredentialCount > 0) {
                                            parts.add("${stats.restoredCredentialCount} 项凭证配置")
                                        }
                                        if (stats.restoredPreferenceCount > 0) {
                                            parts.add("${stats.restoredPreferenceCount} 项偏好设置")
                                        }
                                        if (parts.isEmpty()) {
                                            append("无可写入变更")
                                        } else {
                                            append(parts.joinToString("、"))
                                        }
                                        if (stats.preservedLocalKeyCount > 0) {
                                            append("（保留 ${stats.preservedLocalKeyCount} 项本地密钥）")
                                        }
                                    } else {
                                        append("Settings restored: ")
                                        val parts = mutableListOf<String>()
                                        if (stats.restoredCredentialCount > 0) {
                                            parts.add("${stats.restoredCredentialCount} credentials")
                                        }
                                        if (stats.restoredPreferenceCount > 0) {
                                            parts.add("${stats.restoredPreferenceCount} preferences")
                                        }
                                        if (parts.isEmpty()) {
                                            append("no changes written")
                                        } else {
                                            append(parts.joinToString(", "))
                                        }
                                        if (stats.preservedLocalKeyCount > 0) {
                                            append(" (kept ${stats.preservedLocalKeyCount} local keys)")
                                        }
                                    }
                                }
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                onDismiss()
                            },
                            enabled = canApply,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(if (isZh) "确认恢复" else "Restore Now")
                        }
                    }
                }

                importError?.let { errMsg ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = errMsg,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsCheckOptionRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    title: String,
    subtitle: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
        Spacer(modifier = Modifier.width(6.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun buildCredentialBadges(summary: SettingsBackupSummary): List<String> {
    val isZh = AppLocaleManager.isChinese()
    val result = mutableListOf<String>()
    summary.configuredAiProviders.forEach { id ->
        result.add("AI: ${SettingsBackupCodec.formatAiProviderName(id)}")
    }
    summary.configuredSpeechProviders.forEach { id ->
        result.add(if (isZh) "语音: ${SettingsBackupCodec.formatSpeechProviderName(id)}" else "Speech: ${SettingsBackupCodec.formatSpeechProviderName(id)}")
    }
    if (summary.hasAmapKey) {
        result.add(if (isZh) "高德地图 Key" else "AMap Key")
    }
    return result
}

private fun buildCurrentCredentialSubtitle(summary: SettingsBackupSummary): String {
    val isZh = AppLocaleManager.isChinese()
    val badges = buildCredentialBadges(summary)
    return if (badges.isEmpty()) {
        if (isZh) "包含 AI / 语音 / 高德配置项（当前暂无已填写的密钥）" else "AI, Speech & AMap config slots (no keys entered yet)"
    } else {
        if (isZh) "包含：${badges.joinToString(" · ")}" else "Includes: ${badges.joinToString(" · ")}"
    }
}

private fun formatExportTime(timestamp: Long, isZh: Boolean = AppLocaleManager.isChinese()): String {
    if (timestamp <= 0L) return if (isZh) "未知" else "Unknown"
    return SimpleDateFormat("yyyy-MM-dd HH:mm", AppLocaleManager.displayLocale()).format(Date(timestamp))
}

private fun copySettingsToClipboard(context: Context, text: String, isSensitive: Boolean) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = ClipData.newPlainText("LiteTask Settings", text)
    if (isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    clipboard.setPrimaryClip(clip)
}

private fun readClipboardText(context: Context): String? {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val clip = clipboard.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()
}
