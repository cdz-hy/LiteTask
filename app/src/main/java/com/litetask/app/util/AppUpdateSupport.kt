package com.litetask.app.util

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.litetask.app.data.model.AppUpdateRelease
import com.litetask.app.data.model.Sha256Source
import com.litetask.app.data.model.UpdateSkipReason
import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * 应用内 GitHub Release 更新检查与 SHA-256 校验纯逻辑工具类（无 Android 运行时依赖，便于单元测试）。
 */
object AppUpdateSupport {

    const val GITHUB_OWNER = "cdz-hy"
    const val GITHUB_REPO = "LiteTask"
    const val GITHUB_WEB_BASE_URL = "https://github.com"
    const val LATEST_RELEASE_WEB_URL =
        "$GITHUB_WEB_BASE_URL/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    const val RELEASES_ATOM_URL =
        "$GITHUB_WEB_BASE_URL/$GITHUB_OWNER/$GITHUB_REPO/releases.atom"
    const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    const val RELEASES_PAGE_URL =
        "$GITHUB_WEB_BASE_URL/$GITHUB_OWNER/$GITHUB_REPO/releases"

    /** 启动自动检查冷却时间：6 小时 */
    const val AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L

    /** `.sha256` 文本资产的最大允许读取字节数（64 KB） */
    const val MAX_SHA256_ASSET_BYTES = 64 * 1024L

    private val SHA256_HEX_REGEX = Regex("^[a-fA-F0-9]{64}$")
    private val SHA256_TOKEN_REGEX = Regex("""\b([a-fA-F0-9]{64})\b""")
    private val SHA256_PREFIXED_REGEX = Regex("""sha256:([a-fA-F0-9]{64})""", RegexOption.IGNORE_CASE)
    private val SHA256_CONTEXT_HINT_REGEX = Regex("""sha-?256|checksum|digest|校验""", RegexOption.IGNORE_CASE)
    private val TAG_PATH_REGEX = Regex("""/releases/tag/([^/?#]+)""")
    private val LI_BLOCK_REGEX = Regex("""<li\b[^>]*>([\s\S]*?)</li>""", RegexOption.IGNORE_CASE)
    private val DOWNLOAD_HREF_REGEX = Regex("""href="(/[^"]+/releases/download/[^"]+)"""", RegexOption.IGNORE_CASE)
    private val HUMAN_SIZE_REGEX = Regex(""">\s*(\d+(?:\.\d+)?)\s*(Bytes|B|KB|MB|GB)\s*<""", RegexOption.IGNORE_CASE)
    private val ATOM_ENTRY_REGEX = Regex("""<entry\b[^>]*>([\s\S]*?)</entry>""", RegexOption.IGNORE_CASE)
    private val ATOM_TITLE_REGEX = Regex("""<title\b[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
    private val ATOM_UPDATED_REGEX = Regex("""<updated\b[^>]*>([\s\S]*?)</updated>""", RegexOption.IGNORE_CASE)
    private val ATOM_CONTENT_REGEX = Regex("""<content\b[^>]*>([\s\S]*?)</content>""", RegexOption.IGNORE_CASE)
    private val ATOM_LINK_HREF_REGEX = Regex("""<link\b[^>]*href="([^"]+)"""", RegexOption.IGNORE_CASE)
    private val HTML_ENTITY_REGEX = Regex("""&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);""")

    data class ParsedReleaseCandidate(
        val release: AppUpdateRelease,
        val sha256SidecarUrl: String?
    )

    data class ParsedWebAsset(
        val name: String,
        val downloadUrl: String,
        val sizeBytes: Long,
        val sha256Digest: String?
    )

    data class ParsedExpandedAssets(
        val selectedApk: ParsedWebAsset?,
        val sha256SidecarUrl: String?
    )

    data class ParsedAtomEntry(
        val title: String,
        val publishedAt: String,
        val releaseNotes: String
    )

    fun buildReleaseTagPageUrl(tagName: String): String {
        return "$GITHUB_WEB_BASE_URL/$GITHUB_OWNER/$GITHUB_REPO/releases/tag/${encodeUrlPathSegment(tagName)}"
    }

    fun buildExpandedAssetsUrl(tagName: String): String {
        return "$GITHUB_WEB_BASE_URL/$GITHUB_OWNER/$GITHUB_REPO/releases/expanded_assets/${encodeUrlPathSegment(tagName)}"
    }

    private fun encodeUrlPathSegment(segment: String): String {
        return URLEncoder.encode(segment.trim(), "UTF-8").replace("+", "%20")
    }

    private fun decodeUrlPathSegment(segment: String): String {
        return runCatching { URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8") }
            .getOrDefault(segment)
    }

    /**
     * 从 `github.com/{owner}/{repo}/releases/latest` 的响应体（`Accept: application/json`）或重定向后的最终 URL 提取最新正式版 tag。
     */
    fun extractLatestTagFromWebResponse(responseBody: String?, finalUrl: String?): String? {
        if (!responseBody.isNullOrBlank()) {
            val trimmed = responseBody.trim()
            if (trimmed.startsWith("{")) {
                val parsedTag = runCatching {
                    val obj = JsonParser.parseString(trimmed).asJsonObject
                    obj.stringOrEmpty("tag_name")
                }.getOrNull()
                if (!parsedTag.isNullOrBlank()) {
                    return parsedTag
                }
            }
        }
        if (!finalUrl.isNullOrBlank()) {
            val match = TAG_PATH_REGEX.find(finalUrl)
            if (match != null) {
                val rawTag = match.groupValues[1]
                return decodeUrlPathSegment(rawTag).trim()
                    .takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    /**
     * 解析 `github.com/{owner}/{repo}/releases/expanded_assets/{tag}` 的 HTML 片段，提取 APK 链接、大小、官方 SHA-256 摘要及 `.sha256` 附件。
     */
    fun parseExpandedAssetsHtml(html: String?): ParsedExpandedAssets {
        if (html.isNullOrBlank()) return ParsedExpandedAssets(null, null)

        val apkAssets = mutableListOf<ParsedWebAsset>()
        val shaAssets = mutableListOf<ParsedWebAsset>()

        for (liMatch in LI_BLOCK_REGEX.findAll(html)) {
            val block = liMatch.groupValues[1]
            val href = DOWNLOAD_HREF_REGEX.find(block)?.groupValues?.get(1) ?: continue
            val rawFileName = href.substringAfterLast('/')
            val fileName = decodeUrlPathSegment(rawFileName).trim()
            if (fileName.isEmpty()) continue

            val downloadUrl = if (href.startsWith("http://", ignoreCase = true) ||
                href.startsWith("https://", ignoreCase = true)
            ) {
                href
            } else {
                "$GITHUB_WEB_BASE_URL$href"
            }

            val digest = SHA256_PREFIXED_REGEX.find(block)?.groupValues?.get(1)?.lowercase()
            val sizeBytes = parseHumanFileSize(block)
            val item = ParsedWebAsset(
                name = fileName,
                downloadUrl = downloadUrl,
                sizeBytes = sizeBytes,
                sha256Digest = digest
            )

            val lower = fileName.lowercase()
            when {
                lower.endsWith(".apk") -> apkAssets.add(item)
                isSha256AssetName(lower) -> shaAssets.add(item)
            }
        }

        val selectedApk = selectPreferredWebApkAsset(apkAssets)
        val sidecar = selectPreferredWebShaAsset(shaAssets, selectedApk?.name.orEmpty())
        return ParsedExpandedAssets(
            selectedApk = selectedApk,
            sha256SidecarUrl = sidecar?.downloadUrl
        )
    }

    /**
     * 从 `github.com/{owner}/{repo}/releases.atom` 中按 tag 提取发布标题、时间与纯文本化更新日志。
     */
    fun parseReleasesAtomEntry(atomXml: String?, targetTagName: String): ParsedAtomEntry? {
        if (atomXml.isNullOrBlank() || targetTagName.isBlank()) return null
        val targetTag = targetTagName.trim()
        val targetEncoded = encodeUrlPathSegment(targetTag)

        for (entryMatch in ATOM_ENTRY_REGEX.findAll(atomXml)) {
            val block = entryMatch.groupValues[1]
            val href = ATOM_LINK_HREF_REGEX.find(block)?.groupValues?.get(1).orEmpty()
            val matchesTag = href.endsWith("/releases/tag/$targetTag") ||
                href.endsWith("/releases/tag/$targetEncoded") ||
                block.contains("/$targetTag</id>")
            if (!matchesTag) continue

            val rawTitle = ATOM_TITLE_REGEX.find(block)?.groupValues?.get(1).orEmpty()
            val title = decodeHtmlEntities(rawTitle).trim()
            val publishedAt = ATOM_UPDATED_REGEX.find(block)?.groupValues?.get(1).orEmpty().trim()
            val rawContent = ATOM_CONTENT_REGEX.find(block)?.groupValues?.get(1).orEmpty()
            val notes = htmlToReadablePlainText(decodeHtmlEntities(rawContent))

            return ParsedAtomEntry(
                title = title.ifBlank { targetTag },
                publishedAt = publishedAt,
                releaseNotes = notes
            )
        }
        return null
    }

    internal fun htmlToReadablePlainText(html: String): String {
        if (html.isBlank()) return ""
        val structured = html
            .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""<li\b[^>]*>""", RegexOption.IGNORE_CASE), "• ")
            .replace(Regex("""</li>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""</(p|h[1-6]|div|ul|ol|pre|blockquote|tr)>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""<[^>]+>"""), "")
        val decoded = decodeHtmlEntities(structured)
        return decoded
            .lineSequence()
            .map { it.replace('\u00A0', ' ').trimEnd() }
            .joinToString("\n")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
    }

    internal fun decodeHtmlEntities(text: String): String {
        if (text.isEmpty() || !text.contains('&')) return text
        return HTML_ENTITY_REGEX.replace(text) { match ->
            val entity = match.groupValues[1]
            when {
                entity.equals("lt", ignoreCase = true) -> "<"
                entity.equals("gt", ignoreCase = true) -> ">"
                entity.equals("amp", ignoreCase = true) -> "&"
                entity.equals("quot", ignoreCase = true) -> "\""
                entity.equals("apos", ignoreCase = true) -> "'"
                entity.equals("nbsp", ignoreCase = true) -> " "
                entity.startsWith("#x", ignoreCase = true) -> {
                    entity.substring(2).toIntOrNull(16)?.let { code ->
                        runCatching { String(Character.toChars(code)) }.getOrNull()
                    } ?: match.value
                }

                entity.startsWith("#") -> {
                    entity.substring(1).toIntOrNull(10)?.let { code ->
                        runCatching { String(Character.toChars(code)) }.getOrNull()
                    } ?: match.value
                }

                else -> match.value
            }
        }
    }

    private fun parseHumanFileSize(htmlBlock: String): Long {
        val match = HUMAN_SIZE_REGEX.find(htmlBlock) ?: return 0L
        val number = match.groupValues[1].toDoubleOrNull() ?: return 0L
        val multiplier = when (match.groupValues[2].uppercase()) {
            "GB" -> 1024.0 * 1024.0 * 1024.0
            "MB" -> 1024.0 * 1024.0
            "KB" -> 1024.0
            else -> 1.0
        }
        return (number * multiplier).roundToLong().coerceAtLeast(0L)
    }

    private fun isSha256AssetName(lowerName: String): Boolean {
        return lowerName.endsWith(".sha256") ||
            lowerName.endsWith(".sha256.txt") ||
            lowerName == "sha256sums.txt" ||
            lowerName == "checksums.txt"
    }

    private fun selectPreferredWebApkAsset(apkAssets: List<ParsedWebAsset>): ParsedWebAsset? {
        if (apkAssets.isEmpty()) return null
        val nonDebug = apkAssets.filterNot { it.name.contains("debug", ignoreCase = true) }
        val pool = nonDebug.ifEmpty { apkAssets }
        return pool.firstOrNull { it.name.contains("release", ignoreCase = true) }
            ?: pool.firstOrNull()
    }

    private fun selectPreferredWebShaAsset(shaAssets: List<ParsedWebAsset>, apkName: String): ParsedWebAsset? {
        if (shaAssets.isEmpty()) return null
        if (apkName.isNotBlank()) {
            val lowerApk = apkName.lowercase()
            val stem = lowerApk.removeSuffix(".apk")
            shaAssets.firstOrNull {
                val n = it.name.lowercase()
                n == "$lowerApk.sha256" || n == "$lowerApk.sha256.txt" || n.contains(stem)
            }?.let { return it }
        }
        return shaAssets.firstOrNull { it.name.endsWith(".sha256", ignoreCase = true) }
            ?: shaAssets.firstOrNull()
    }

    /**
     * 规范化版本号：移除前导 `v`/`V` 以及 `-DEBUG`、`+build` 等后缀。
     * 示例：`v1.8.2` -> `1.8.2`，`1.8.2-DEBUG` -> `1.8.2`。
     */
    fun normalizeVersionString(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val withoutPrefix = if (trimmed.startsWith("v", ignoreCase = true)) {
            trimmed.substring(1).trim()
        } else {
            trimmed
        }
        return withoutPrefix
            .substringBefore('-')
            .substringBefore('+')
            .trim()
    }

    /**
     * 将语义版本号拆分为整数列表；无法识别合法数字段时返回 null。
     */
    fun parseVersionTuple(raw: String): List<Int>? {
        val normalized = normalizeVersionString(raw)
        if (normalized.isEmpty()) return null
        val parts = normalized.split('.')
        val numbers = mutableListOf<Int>()
        for (part in parts) {
            val digits = part.trim().takeWhile { it.isDigit() }
            val value = digits.toIntOrNull() ?: return null
            numbers.add(value)
        }
        return numbers.takeIf { it.isNotEmpty() }
    }

    /**
     * 比较 [candidateVersion] 与 [currentVersion]，仅当候选版本严格大于当前版本时返回 true。
     * 注意：`1.8.2-DEBUG` 与 `1.8.2` 规范化后相等，不会误报更新；`1.8.3` 会识别为可更新。
     */
    fun isNewerVersion(candidateVersion: String, currentVersion: String): Boolean {
        val candidate = parseVersionTuple(candidateVersion) ?: return false
        val current = parseVersionTuple(currentVersion) ?: return false
        val len = max(candidate.size, current.size)
        for (i in 0 until len) {
            val c = candidate.getOrElse(i) { 0 }
            val cur = current.getOrElse(i) { 0 }
            if (c != cur) return c > cur
        }
        return false
    }

    fun isVersionIgnored(candidateVersion: String, ignoredVersion: String): Boolean {
        val normCandidate = normalizeVersionString(candidateVersion)
        val normIgnored = normalizeVersionString(ignoredVersion)
        return normCandidate.isNotEmpty() && normCandidate == normIgnored
    }

    fun shouldRunAutoCheck(
        enabled: Boolean,
        lastCheckedAtMs: Long,
        nowMs: Long,
        intervalMs: Long = AUTO_CHECK_INTERVAL_MS
    ): UpdateSkipReason? {
        if (!enabled) return UpdateSkipReason.DISABLED
        if (lastCheckedAtMs > 0L && nowMs >= lastCheckedAtMs && (nowMs - lastCheckedAtMs) < intervalMs) {
            return UpdateSkipReason.THROTTLED
        }
        return null
    }

    fun isValidSha256Hex(raw: String?): Boolean {
        return !raw.isNullOrBlank() && SHA256_HEX_REGEX.matches(raw.trim())
    }

    /**
     * 规范化如 `"sha256:ABCD..."` 或纯 64 位十六进制摘要为小写 hex。
     */
    fun normalizeSha256Digest(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val hexPart = if (trimmed.startsWith("sha256:", ignoreCase = true)) {
            trimmed.substringAfter(':').trim()
        } else {
            trimmed
        }
        return hexPart.lowercase().takeIf { SHA256_HEX_REGEX.matches(it) }
    }

    /**
     * 从 `.sha256` / `sha256sums.txt` 文件内容中解析目标 APK 对应的 SHA-256 摘要。
     */
    fun parseSha256ChecksumText(text: String?, apkName: String? = null): String? {
        if (text.isNullOrBlank()) return null
        val lines = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        if (lines.isEmpty()) return null

        val targetApk = apkName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (targetApk != null) {
            for (line in lines) {
                if (line.lowercase().contains(targetApk)) {
                    val match = SHA256_TOKEN_REGEX.find(line)
                    if (match != null) {
                        return match.groupValues[1].lowercase()
                    }
                }
            }
        }

        // 若未精准匹配文件名，仅当文件中唯一包含一个 SHA-256 摘要时采用它，避免多文件校验列表张冠李戴
        val allDigests = lines.mapNotNull { SHA256_TOKEN_REGEX.find(it)?.groupValues?.get(1)?.lowercase() }.distinct()
        return if (allDigests.size == 1) allDigests.first() else null
    }

    /**
     * 从 Release 说明正文提取 SHA-256 摘要（支持表格、代码块及 `SHA-256: ...` 常见写法）。
     */
    fun extractSha256FromReleaseBody(body: String?, apkName: String? = null): String? {
        if (body.isNullOrBlank()) return null
        val lines = body.lines()
        val targetApk = apkName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val targetStem = targetApk?.removeSuffix(".apk")?.takeIf { it.isNotEmpty() }

        // 1. 优先查找同时包含 APK 文件名和 64 位 SHA-256 的行
        if (targetApk != null) {
            for (line in lines) {
                val lower = line.lowercase()
                if (lower.contains(targetApk) || (targetStem != null && lower.contains(targetStem))) {
                    SHA256_TOKEN_REGEX.find(line)?.let { return it.groupValues[1].lowercase() }
                }
            }
        }

        // 2. 查找同一行或紧邻上一行包含 SHA-256 / Checksum / 校验 提示的 64 位摘要
        for (i in lines.indices) {
            val line = lines[i]
            val match = SHA256_TOKEN_REGEX.find(line) ?: continue
            val prevLine = if (i > 0) lines[i - 1] else ""
            val hasContextHint = SHA256_CONTEXT_HINT_REGEX.containsMatchIn(line) ||
                SHA256_CONTEXT_HINT_REGEX.containsMatchIn(prevLine)
            val stripped = line.trim().trim('`', '*', '-', '|', ' ')
            if (hasContextHint || SHA256_HEX_REGEX.matches(stripped)) {
                return match.groupValues[1].lowercase()
            }
        }
        return null
    }

    /**
     * 解析 GitHub `/releases/latest` REST API JSON 响应（作为 Web 通道的兜底数据源），挑选非 debug APK 与校验源。
     */
    fun parseGitHubReleaseJson(json: String): ParsedReleaseCandidate? {
        val root = runCatching { JsonParser.parseString(json) }.getOrNull()
        if (root == null || !root.isJsonObject) return null
        val obj = root.asJsonObject

        if (obj.booleanOrFalse("draft") || obj.booleanOrFalse("prerelease")) {
            return null
        }

        val tagName = obj.stringOrEmpty("tag_name")
        val normalizedVersion = normalizeVersionString(tagName)
        if (normalizedVersion.isEmpty()) return null

        val releaseTitle = obj.stringOrEmpty("name").ifBlank { tagName }
        val body = obj.stringOrEmpty("body")
        val htmlUrl = obj.stringOrEmpty("html_url").ifBlank { RELEASES_PAGE_URL }
        val publishedAt = obj.stringOrEmpty("published_at")

        val assetsArray = obj.getAsJsonArray("assets")
        val apkAssets = mutableListOf<JsonObject>()
        val shaAssets = mutableListOf<JsonObject>()

        if (assetsArray != null) {
            for (element in assetsArray) {
                if (!element.isJsonObject) continue
                val asset = element.asJsonObject
                val name = asset.stringOrEmpty("name")
                val url = asset.stringOrEmpty("browser_download_url")
                if (name.isEmpty() || url.isEmpty()) continue
                val lower = name.lowercase()
                when {
                    lower.endsWith(".apk") -> apkAssets.add(asset)
                    isSha256AssetName(lower) -> shaAssets.add(asset)
                }
            }
        }

        val selectedApk = selectPreferredApkAsset(apkAssets)
        val apkName = selectedApk?.stringOrEmpty("name").orEmpty()
        val apkDownloadUrl = selectedApk?.stringOrEmpty("browser_download_url").orEmpty()
        val apkSizeBytes = selectedApk?.longOrZero("size") ?: 0L

        val apiDigest = normalizeSha256Digest(selectedApk?.stringOrEmpty("digest"))
        val sidecarAsset = selectPreferredSha256Asset(shaAssets, apkName)
        val sidecarUrl = sidecarAsset?.stringOrEmpty("browser_download_url")?.takeIf { it.isNotEmpty() }

        val (initialSha, initialSource) = when {
            apiDigest != null -> apiDigest to Sha256Source.GITHUB_ASSET_DIGEST
            else -> {
                val bodySha = extractSha256FromReleaseBody(body, apkName.ifEmpty { null })
                if (bodySha != null) bodySha to Sha256Source.RELEASE_BODY
                else null to Sha256Source.NONE
            }
        }

        return ParsedReleaseCandidate(
            release = AppUpdateRelease(
                tagName = tagName,
                versionName = normalizedVersion,
                title = releaseTitle,
                releaseNotes = body.trim(),
                htmlUrl = htmlUrl,
                publishedAt = publishedAt,
                apkName = apkName,
                apkDownloadUrl = apkDownloadUrl,
                apkSizeBytes = apkSizeBytes,
                expectedSha256 = initialSha,
                sha256Source = initialSource
            ),
            sha256SidecarUrl = sidecarUrl
        )
    }

    private fun selectPreferredApkAsset(apkAssets: List<JsonObject>): JsonObject? {
        if (apkAssets.isEmpty()) return null
        val nonDebug = apkAssets.filterNot { it.stringOrEmpty("name").contains("debug", ignoreCase = true) }
        val pool = nonDebug.ifEmpty { apkAssets }
        return pool.firstOrNull { it.stringOrEmpty("name").contains("release", ignoreCase = true) }
            ?: pool.firstOrNull()
    }

    private fun selectPreferredSha256Asset(shaAssets: List<JsonObject>, apkName: String): JsonObject? {
        if (shaAssets.isEmpty()) return null
        if (apkName.isNotBlank()) {
            val lowerApk = apkName.lowercase()
            val stem = lowerApk.removeSuffix(".apk")
            shaAssets.firstOrNull {
                val n = it.stringOrEmpty("name").lowercase()
                n == "$lowerApk.sha256" || n == "$lowerApk.sha256.txt" || n.contains(stem)
            }?.let { return it }
        }
        return shaAssets.firstOrNull { it.stringOrEmpty("name").endsWith(".sha256", ignoreCase = true) }
            ?: shaAssets.firstOrNull()
    }

    fun computeSha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.toHexString()
    }

    fun computeSha256Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var read = input.read(buffer)
        while (read != -1) {
            if (read > 0) digest.update(buffer, 0, read)
            read = input.read(buffer)
        }
        return digest.digest().toHexString()
    }

    fun computeFileSha256Hex(file: File): String {
        return file.inputStream().buffered().use { computeSha256Hex(it) }
    }

    fun sanitizeFileName(raw: String, fallback: String = "LiteTask_update.apk"): String {
        val cleaned = raw.trim().replace(Regex("""[^a-zA-Z0-9._-]"""), "_")
        return if (cleaned.isNotEmpty() && cleaned.endsWith(".apk", ignoreCase = true)) {
            cleaned
        } else {
            fallback
        }
    }

    private fun ByteArray.toHexString(): String =
        joinToString(separator = "") { "%02x".format(it) }

    private fun JsonObject.stringOrEmpty(member: String): String {
        val el = get(member) ?: return ""
        return if (el.isJsonPrimitive && !el.isJsonNull) el.asString.trim() else ""
    }

    private fun JsonObject.booleanOrFalse(member: String): Boolean {
        val el = get(member) ?: return false
        return if (el.isJsonPrimitive && !el.isJsonNull) runCatching { el.asBoolean }.getOrDefault(false) else false
    }

    private fun JsonObject.longOrZero(member: String): Long {
        val el = get(member) ?: return 0L
        return if (el.isJsonPrimitive && !el.isJsonNull) runCatching { el.asLong }.getOrDefault(0L) else 0L
    }
}
