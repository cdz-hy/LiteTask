package com.litetask.app.ui.components

import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Launch
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.litetask.app.data.model.AccessPassData
import com.litetask.app.data.model.LinkAndPassSupport
import com.litetask.app.data.model.LinkAndPassSupport.effectiveTitle
import com.litetask.app.data.model.LinkBookmarkData
import com.litetask.app.util.AppLocaleManager

/**
 * 网页/深链接书签卡片（带品牌识别徽章、直达与一键复制）
 */
@Composable
fun LinkBookmarkCard(
    data: LinkBookmarkData,
    onEdit: (() -> Unit)? = null,
    onRemove: () -> Unit
) {
    val context = LocalContext.current
    val brand = remember(data.url, data.linkCategory) {
        LinkAndPassSupport.resolveBrandMeta(data.url, data.linkCategory)
    }
    val hostText = remember(data.url) {
        LinkAndPassSupport.extractHostDisplay(data.url).ifBlank { data.url }
    }
    val brandColor = remember(brand.accentHex) { Color(brand.accentHex) }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { openLinkBookmark(context, data) }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(brandColor.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = brand.badgeText,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = brandColor
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = data.effectiveTitle(),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "$hostText · ${brand.category.label}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                data.note?.takeIf { it.isNotBlank() }?.let { noteText ->
                    Text(
                        text = noteText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            val isZh = AppLocaleManager.isChinese(context)
            IconButton(
                onClick = {
                    copyToClipboard(
                        context,
                        if (isZh) "链接" else "Link",
                        data.url,
                        if (isZh) "已复制链接" else "Link copied"
                    )
                },
                modifier = Modifier.size(32.dp)
            ) {
                Icon(Icons.Default.ContentCopy, contentDescription = if (isZh) "复制链接" else "Copy link", modifier = Modifier.size(16.dp))
            }
            if (onEdit != null) {
                IconButton(onClick = onEdit, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Edit, contentDescription = if (isZh) "编辑链接" else "Edit link", modifier = Modifier.size(16.dp))
                }
            }
            IconButton(onClick = onRemove, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Default.Close, contentDescription = if (isZh) "删除" else "Remove", modifier = Modifier.size(16.dp))
            }
        }
    }
}

/**
 * 凭证/号牌高对比度卡片（会议号/密码、取件码、车次票务、核销码）
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AccessPassCard(
    data: AccessPassData,
    onEdit: (() -> Unit)? = null,
    onRemove: () -> Unit
) {
    val context = LocalContext.current
    val passType = remember(data.passType) {
        LinkAndPassSupport.AccessPassType.fromCode(data.passType)
    }
    val accent = when (passType) {
        LinkAndPassSupport.AccessPassType.MEETING -> Color(0xFF006EFF)
        LinkAndPassSupport.AccessPassType.PICKUP -> Color(0xFFD97706)
        LinkAndPassSupport.AccessPassType.TICKET -> Color(0xFF059669)
        LinkAndPassSupport.AccessPassType.VERIFY -> Color(0xFF7C3AED)
        LinkAndPassSupport.AccessPassType.SEAT -> Color(0xFF0284C7)
        LinkAndPassSupport.AccessPassType.OTHER -> Color(0xFF475569)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = accent.copy(alpha = 0.08f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.25f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = accent.copy(alpha = 0.16f)
                ) {
                    Text(
                        text = buildString {
                            append(passType.label)
                            data.providerName?.takeIf { it.isNotBlank() }?.let {
                                append(" · ").append(it)
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = accent,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = data.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                val isZh = AppLocaleManager.isChinese(context)
                if (onEdit != null) {
                    IconButton(onClick = onEdit, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.Edit, contentDescription = if (isZh) "编辑" else "Edit", modifier = Modifier.size(16.dp))
                    }
                }
                IconButton(onClick = onRemove, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Close, contentDescription = if (isZh) "删除" else "Remove", modifier = Modifier.size(16.dp))
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // 大号等宽核心凭证码 + 一键复制
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = data.primaryCode,
                    style = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontFeatureSettings = "tnum",
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                val isZhActions = AppLocaleManager.isChinese(context)
                FilledTonalButton(
                    onClick = {
                        copyToClipboard(
                            context = context,
                            label = data.title,
                            text = data.primaryCode,
                            toastMessage = if (isZhActions) "已复制：${data.primaryCode}" else "Copied: ${data.primaryCode}"
                        )
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (isZhActions) "复制" else "Copy", fontSize = 12.sp)
                }
            }

            val hasSecret = !data.secondarySecret.isNullOrBlank()
            val hasActionUrl = !data.actionUrl.isNullOrBlank()
            if (hasSecret || hasActionUrl) {
                val isZhPills = AppLocaleManager.isChinese(context)
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    data.secondarySecret?.takeIf { it.isNotBlank() }?.let { secret ->
                        val secretValue = secret
                            .removePrefix("密码")
                            .removePrefix("口令")
                            .removePrefix("Passcode")
                            .removePrefix("Code")
                            .removePrefix(":")
                            .removePrefix("：")
                            .trim()
                            .ifBlank { secret }
                        AssistChip(
                            onClick = {
                                copyToClipboard(
                                    context,
                                    if (isZhPills) "密码/口令" else "Passcode",
                                    secretValue,
                                    if (isZhPills) "已复制：$secretValue" else "Copied: $secretValue"
                                )
                            },
                            leadingIcon = { Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(14.dp)) },
                            label = { Text(secret, maxLines = 1) }
                        )
                    }
                    data.actionUrl?.takeIf { it.isNotBlank() }?.let { url ->
                        AssistChip(
                            onClick = { openLinkBookmark(context, LinkBookmarkData(url = url, title = data.title)) },
                            leadingIcon = { Icon(Icons.Default.Launch, null, modifier = Modifier.size(14.dp)) },
                            label = { Text(if (isZhPills) "一键进入" else "Open") }
                        )
                    }
                }
            }
        }
    }
}

/**
 * 添加 / 编辑「网页/深链接」对话框（支持自动剥离粘贴分享文案）
 */
@Composable
fun AddLinkBookmarkDialog(
    initialData: LinkBookmarkData? = null,
    onDismiss: () -> Unit,
    onConfirm: (LinkBookmarkData) -> Unit
) {
    val context = LocalContext.current
    var rawUrl by remember(initialData) { mutableStateOf(initialData?.url.orEmpty()) }
    var title by remember(initialData) { mutableStateOf(initialData?.title.orEmpty()) }
    var note by remember(initialData) { mutableStateOf(initialData?.note.orEmpty()) }

    fun tryAutoExtract(sourceText: String) {
        val extracted = LinkAndPassSupport.extractLinkFromSharedText(sourceText)
        if (extracted != null) {
            rawUrl = extracted.url
            if (title.isBlank()) {
                title = extracted.title.orEmpty()
            }
        }
    }

    val isZh = AppLocaleManager.isChinese(context)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initialData == null) (if (isZh) "添加网页/深链接" else "Add Link / Deep Link") else (if (isZh) "编辑网页/深链接" else "Edit Link")) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                        val extracted = LinkAndPassSupport.extractLinkFromSharedText(clip)
                        if (extracted != null) {
                            rawUrl = extracted.url
                            title = extracted.title.orEmpty()
                            Toast.makeText(context, if (isZh) "已从剪贴板识别链接与标题" else "Extracted link & title from clipboard", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, if (isZh) "剪贴板中未检测到有效链接" else "No valid link detected in clipboard", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.AutoAwesome, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (isZh) "一键识别剪贴板分享链接" else "Paste & Detect Link from Clipboard")
                }

                OutlinedTextField(
                    value = rawUrl,
                    onValueChange = { next ->
                        // 若直接粘贴带前缀的分享文案，自动分离 URL 与标题
                        if (next.length - rawUrl.length > 8 && next.contains("http")) {
                            tryAutoExtract(next)
                        } else {
                            rawUrl = next
                        }
                    },
                    label = { Text(if (isZh) "链接 URL 或 App 深链" else "URL or Deep Link") },
                    placeholder = { Text(if (isZh) "https://... 或粘贴整段微信/飞书分享" else "https://... or paste shared text") },
                    leadingIcon = { Icon(Icons.Default.Link, null) },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(if (isZh) "标题（可选，留空自动取域名）" else "Title (optional; uses domain if blank)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text(if (isZh) "备注（可选）" else "Note (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val cleanedUrl = LinkAndPassSupport.normalizeLaunchUrl(rawUrl)
                    if (cleanedUrl.isBlank()) {
                        Toast.makeText(context, if (isZh) "请输入有效的 URL 或链接" else "Please enter a valid URL", Toast.LENGTH_SHORT).show()
                        return@TextButton
                    }
                    val brand = LinkAndPassSupport.resolveBrandMeta(cleanedUrl)
                    onConfirm(
                        LinkBookmarkData(
                            url = cleanedUrl,
                            title = title.trim().takeIf { it.isNotEmpty() } ?: brand.brandName,
                            linkCategory = brand.category.code,
                            note = note.trim().takeIf { it.isNotEmpty() }
                        )
                    )
                }
            ) {
                Text(if (isZh) "确定" else "Confirm")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(if (isZh) "取消" else "Cancel") }
        }
    )
}

/**
 * 添加 / 编辑「凭证/号牌卡」对话框（支持从剪贴板短信/会议邀请一键自动识别填充）
 */
@OptIn(ExperimentalLayoutApi::class)
private data class AccessPassFieldSpec(
    val codeLabel: String,
    val codePlaceholder: String,
    val quickSecretLabel: String,
    val quickSecretPlaceholder: String,
    val titleLabel: String,
    val titlePlaceholder: String
)

private fun accessPassFieldSpec(type: LinkAndPassSupport.AccessPassType, isZh: Boolean): AccessPassFieldSpec =
    when (type) {
        LinkAndPassSupport.AccessPassType.MEETING -> AccessPassFieldSpec(
            codeLabel = if (isZh) "会议号 *" else "Meeting ID *",
            codePlaceholder = if (isZh) "如 882 341 990" else "e.g., 882 341 990",
            quickSecretLabel = if (isZh) "入会密码" else "Passcode",
            quickSecretPlaceholder = if (isZh) "可选" else "Optional",
            titleLabel = if (isZh) "会议主题（选填，留空自动命名）" else "Topic (optional)",
            titlePlaceholder = if (isZh) "如：每周产品评审" else "e.g., Weekly Product Sync"
        )
        LinkAndPassSupport.AccessPassType.PICKUP -> AccessPassFieldSpec(
            codeLabel = if (isZh) "取件码 *" else "Pickup Code *",
            codePlaceholder = if (isZh) "如 3-2-1048" else "e.g., 3-2-1048",
            quickSecretLabel = if (isZh) "柜门/备注" else "Locker / Note",
            quickSecretPlaceholder = if (isZh) "可选" else "Optional",
            titleLabel = if (isZh) "驿站 / 快递名称（选填）" else "Courier / Station (optional)",
            titlePlaceholder = if (isZh) "如：菜鸟驿站 · 京东快递" else "e.g., Parcel Locker"
        )
        LinkAndPassSupport.AccessPassType.TICKET -> AccessPassFieldSpec(
            codeLabel = if (isZh) "车次 / 座位号 *" else "Train / Seat *",
            codePlaceholder = if (isZh) "如 G1234 05车12A" else "e.g., G1234 Car 5 Seat 12A",
            quickSecretLabel = if (isZh) "检票口" else "Gate",
            quickSecretPlaceholder = if (isZh) "如 A12" else "e.g., A12",
            titleLabel = if (isZh) "行程摘要（选填）" else "Trip Summary (optional)",
            titlePlaceholder = if (isZh) "如：北京南 → 上海虹桥" else "e.g., Flight / Rail Trip"
        )
        LinkAndPassSupport.AccessPassType.VERIFY -> AccessPassFieldSpec(
            codeLabel = if (isZh) "核销 / 预约码 *" else "Booking Code *",
            codePlaceholder = if (isZh) "如 XY9988" else "e.g., XY9988",
            quickSecretLabel = if (isZh) "凭证密码" else "PIN / Secret",
            quickSecretPlaceholder = if (isZh) "可选" else "Optional",
            titleLabel = if (isZh) "预约门店 / 事项（选填）" else "Venue / Event (optional)",
            titlePlaceholder = if (isZh) "如：口腔医院 / 展馆门票" else "e.g., Clinic / Museum"
        )
        LinkAndPassSupport.AccessPassType.SEAT -> AccessPassFieldSpec(
            codeLabel = if (isZh) "考场 / 座位号 *" else "Room / Seat *",
            codePlaceholder = if (isZh) "如 第12考场 08座" else "e.g., Room 12, Seat 08",
            quickSecretLabel = if (isZh) "准考证号" else "Ticket No.",
            quickSecretPlaceholder = if (isZh) "可选" else "Optional",
            titleLabel = if (isZh) "考试科目 / 地点（选填）" else "Exam / Location (optional)",
            titlePlaceholder = if (isZh) "如：雅思口语 · 教学楼302" else "e.g., IELTS · Hall 302"
        )
        LinkAndPassSupport.AccessPassType.OTHER -> AccessPassFieldSpec(
            codeLabel = if (isZh) "凭证码 *" else "Code *",
            codePlaceholder = if (isZh) "输入验证码或号牌" else "Enter code or reference number",
            quickSecretLabel = if (isZh) "附加密码" else "PIN / Extra",
            quickSecretPlaceholder = if (isZh) "可选" else "Optional",
            titleLabel = if (isZh) "凭证名称（选填）" else "Label (optional)",
            titlePlaceholder = if (isZh) "如：门禁通行码" else "e.g., Gate Access Code"
        )
    }

@Composable
fun AddAccessPassDialog(
    initialData: AccessPassData? = null,
    onDismiss: () -> Unit,
    onConfirm: (AccessPassData) -> Unit
) {
    val context = LocalContext.current
    val isZh = AppLocaleManager.isChinese(context)
    var passType by remember(initialData) {
        mutableStateOf(LinkAndPassSupport.AccessPassType.fromCode(initialData?.passType))
    }
    var title by remember(initialData) { mutableStateOf(initialData?.title.orEmpty()) }
    var primaryCode by remember(initialData) { mutableStateOf(initialData?.primaryCode.orEmpty()) }
    var secondarySecret by remember(initialData) { mutableStateOf(initialData?.secondarySecret.orEmpty()) }
    var providerName by remember(initialData) { mutableStateOf(initialData?.providerName.orEmpty()) }
    var actionUrl by remember(initialData) { mutableStateOf(initialData?.actionUrl.orEmpty()) }
    var showMoreDetails by remember(initialData) {
        mutableStateOf(
            !initialData?.providerName.isNullOrBlank() || !initialData?.actionUrl.isNullOrBlank()
        )
    }

    var clipboardPreview by remember(initialData) { mutableStateOf<AccessPassData?>(null) }
    LaunchedEffect(initialData) {
        if (initialData == null) {
            clipboardPreview = runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                LinkAndPassSupport.extractPassesFallbackFromText(clip).firstOrNull()
            }.getOrNull()
        }
    }

    fun applyDetectedPass(detected: AccessPassData) {
        passType = LinkAndPassSupport.AccessPassType.fromCode(detected.passType)
        title = detected.title
        primaryCode = detected.primaryCode
        secondarySecret = detected.secondarySecret.orEmpty()
        providerName = detected.providerName.orEmpty()
        actionUrl = detected.actionUrl.orEmpty()
        if (providerName.isNotBlank() || actionUrl.isNotBlank()) {
            showMoreDetails = true
        }
        clipboardPreview = null
        Toast.makeText(context, if (isZh) "已自动填入：${detected.title}" else "Auto-filled: ${detected.title}", Toast.LENGTH_SHORT).show()
    }

    val fieldSpec = remember(passType, isZh) { accessPassFieldSpec(passType, isZh) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initialData == null) (if (isZh) "添加凭证/号牌" else "Add Pass / Code") else (if (isZh) "编辑凭证/号牌" else "Edit Pass / Code")) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val preview = clipboardPreview
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (preview != null) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            if (preview != null) {
                                applyDetectedPass(preview)
                            } else {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                                val detected = LinkAndPassSupport.extractPassesFallbackFromText(clip).firstOrNull()
                                if (detected != null) {
                                    applyDetectedPass(detected)
                                } else {
                                    Toast.makeText(context, if (isZh) "剪贴板未检测到取件码、会议号或车次" else "No pickup code, meeting ID, or ticket found in clipboard", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (preview != null) {
                                if (isZh) {
                                    "识别到${LinkAndPassSupport.AccessPassType.fromCode(preview.passType).localizedLabel(true)} ${preview.primaryCode} · 点击一键填入"
                                } else {
                                    "Detected ${LinkAndPassSupport.AccessPassType.fromCode(preview.passType).localizedLabel(false)} ${preview.primaryCode} · Tap to fill"
                                }
                            } else {
                                if (isZh) "粘贴剪贴板自动识别（会议号 / 取件码 / 车次）" else "Tap to detect from clipboard (meeting ID / pickup / ticket)"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = if (preview != null) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // 单行横向滑动类型选择条（节省纵向空间）
                androidx.compose.foundation.lazy.LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(
                        items = LinkAndPassSupport.AccessPassType.entries,
                        key = { it.code }
                    ) { option ->
                        FilterChip(
                            selected = passType == option,
                            onClick = { passType = option },
                            label = {
                                Text(
                                    text = option.localizedLabel(isZh),
                                    fontSize = 12.sp,
                                    maxLines = 1
                                )
                            }
                        )
                    }
                }

                // 核心行：凭证码 + 对应附加码/密码 并排展示，打开即聚焦输入核心号码
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = primaryCode,
                        onValueChange = { primaryCode = it },
                        label = { Text(fieldSpec.codeLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        placeholder = { Text(fieldSpec.codePlaceholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        modifier = Modifier.weight(1.45f)
                    )
                    OutlinedTextField(
                        value = secondarySecret,
                        onValueChange = { secondarySecret = it },
                        label = { Text(fieldSpec.quickSecretLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        placeholder = { Text(fieldSpec.quickSecretPlaceholder, maxLines = 1) },
                        singleLine = true,
                        modifier = Modifier.weight(0.95f)
                    )
                }

                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(fieldSpec.titleLabel, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    placeholder = { Text(fieldSpec.titlePlaceholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                TextButton(
                    onClick = { showMoreDetails = !showMoreDetails },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    modifier = Modifier
                        .align(Alignment.Start)
                        .height(32.dp)
                ) {
                    Text(
                        text = if (showMoreDetails) {
                            if (isZh) "收起更多信息（来源平台 / 直达链接）" else "Hide Details (Platform / Action Link)"
                        } else {
                            if (isZh) "展开更多（来源平台 / 直达链接）" else "More Details (Platform / Action Link)"
                        },
                        style = MaterialTheme.typography.labelMedium
                    )
                }

                androidx.compose.animation.AnimatedVisibility(visible = showMoreDetails) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = providerName,
                            onValueChange = { providerName = it },
                            label = { Text(if (isZh) "平台 / 驿站名（可选）" else "Provider / Venue (optional)") },
                            placeholder = { Text(if (isZh) "如：腾讯会议 / 顺丰 / 12306" else "e.g., Zoom / FedEx / Airline") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = actionUrl,
                            onValueChange = { actionUrl = it },
                            label = { Text(if (isZh) "直达链接（可选，如入会 URL）" else "Direct Action URL (optional)") },
                            placeholder = { Text("https://...") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val cleanCode = primaryCode.trim()
                    if (cleanCode.isEmpty()) {
                        val fieldName = fieldSpec.codeLabel.removeSuffix(" *")
                        Toast.makeText(context, if (isZh) "请填写$fieldName" else "Please enter $fieldName", Toast.LENGTH_SHORT).show()
                        return@TextButton
                    }
                    val resolvedProvider = providerName.trim().takeIf { it.isNotEmpty() }
                    val resolvedTitle = title.trim().ifBlank {
                        resolvedProvider ?: passType.localizedLabel(isZh)
                    }
                    onConfirm(
                        AccessPassData(
                            passType = passType.code,
                            title = resolvedTitle,
                            primaryCode = cleanCode,
                            secondarySecret = secondarySecret.trim().takeIf { it.isNotEmpty() },
                            providerName = resolvedProvider,
                            actionUrl = actionUrl.trim().takeIf { it.isNotEmpty() }
                                ?.let { LinkAndPassSupport.normalizeLaunchUrl(it) }
                        )
                    )
                }
            ) {
                Text(if (isZh) "确定" else "Confirm")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(if (isZh) "取消" else "Cancel") }
        }
    )
}
