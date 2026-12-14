package com.litetask.app.util

import com.litetask.app.data.model.Sha256Source
import com.litetask.app.data.model.UpdateSkipReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class AppUpdateSupportTest {

    private val releaseDigestHex = "a".repeat(64)
    private val bodyDigestHex = "0123456789abcdef".repeat(4)

    @Test
    fun versionNormalizationAndComparisonHandlesDebugSuffixAndMajorMinorPatch() {
        assertEquals("1.8.2", AppUpdateSupport.normalizeVersionString("v1.8.2"))
        assertEquals("1.8.2", AppUpdateSupport.normalizeVersionString("1.8.2-DEBUG"))
        assertEquals("2.0.1", AppUpdateSupport.normalizeVersionString(" V2.0.1+20261213 "))

        assertFalse(AppUpdateSupport.isNewerVersion("v1.8.2", "1.8.2-DEBUG"))
        assertFalse(AppUpdateSupport.isNewerVersion("1.8.2", "1.8.2"))
        assertFalse(AppUpdateSupport.isNewerVersion("1.8.1", "1.8.2"))
        assertTrue(AppUpdateSupport.isNewerVersion("v1.8.3", "1.8.2-DEBUG"))
        assertTrue(AppUpdateSupport.isNewerVersion("1.10.0", "1.9.9"))
        assertTrue(AppUpdateSupport.isNewerVersion("2.0", "1.9.9"))
        assertFalse(AppUpdateSupport.isNewerVersion("invalid-tag", "1.8.2"))
    }

    @Test
    fun startupThrottleAndIgnoredVersionLogicWorkAsExpected() {
        val now = 10_000_000_000L
        assertEquals(
            UpdateSkipReason.DISABLED,
            AppUpdateSupport.shouldRunAutoCheck(enabled = false, lastCheckedAtMs = 0L, nowMs = now)
        )
        assertNull(
            AppUpdateSupport.shouldRunAutoCheck(enabled = true, lastCheckedAtMs = 0L, nowMs = now)
        )
        assertEquals(
            UpdateSkipReason.THROTTLED,
            AppUpdateSupport.shouldRunAutoCheck(
                enabled = true,
                lastCheckedAtMs = now - 60_000L,
                nowMs = now
            )
        )
        assertNull(
            AppUpdateSupport.shouldRunAutoCheck(
                enabled = true,
                lastCheckedAtMs = now - AppUpdateSupport.AUTO_CHECK_INTERVAL_MS - 1L,
                nowMs = now
            )
        )

        assertTrue(AppUpdateSupport.isVersionIgnored("v1.9.0", "1.9.0"))
        assertTrue(AppUpdateSupport.isVersionIgnored("1.9.0", "v1.9.0"))
        assertFalse(AppUpdateSupport.isVersionIgnored("1.9.1", "1.9.0"))
        assertFalse(AppUpdateSupport.isVersionIgnored("1.9.0", ""))
    }

    @Test
    fun parseGitHubReleasePrefersReleaseApkAndReadsApiDigest() {
        val json = """
            {
              "tag_name": "v1.9.0",
              "name": "LiteTask v1.9.0",
              "draft": false,
              "prerelease": false,
              "html_url": "https://github.com/cdz-hy/LiteTask/releases/tag/v1.9.0",
              "published_at": "2026-12-13T10:00:00Z",
              "body": "### Highlights\n- Auto update checker",
              "assets": [
                {
                  "name": "LiteTask_v1.9.0-DEBUG_debug.apk",
                  "size": 12000000,
                  "browser_download_url": "https://github.com/cdz-hy/LiteTask/releases/download/v1.9.0/LiteTask_v1.9.0-DEBUG_debug.apk",
                  "digest": "sha256:${"b".repeat(64)}"
                },
                {
                  "name": "LiteTask_v1.9.0_release.apk",
                  "size": 9500000,
                  "browser_download_url": "https://github.com/cdz-hy/LiteTask/releases/download/v1.9.0/LiteTask_v1.9.0_release.apk",
                  "digest": "sha256:${releaseDigestHex.uppercase()}"
                },
                {
                  "name": "LiteTask_v1.9.0_release.apk.sha256",
                  "size": 128,
                  "browser_download_url": "https://github.com/cdz-hy/LiteTask/releases/download/v1.9.0/LiteTask_v1.9.0_release.apk.sha256"
                }
              ]
            }
        """.trimIndent()

        val parsed = AppUpdateSupport.parseGitHubReleaseJson(json)
        assertNotNull(parsed)
        val release = parsed!!.release
        assertEquals("1.9.0", release.versionName)
        assertEquals("LiteTask_v1.9.0_release.apk", release.apkName)
        assertEquals(releaseDigestHex, release.expectedSha256)
        assertEquals(Sha256Source.GITHUB_ASSET_DIGEST, release.sha256Source)
        assertTrue(release.hasValidSha256)
        assertTrue(release.hasDownloadableApk)
        assertEquals(
            "https://github.com/cdz-hy/LiteTask/releases/download/v1.9.0/LiteTask_v1.9.0_release.apk.sha256",
            parsed.sha256SidecarUrl
        )
    }

    @Test
    fun parseGitHubReleaseRejectsDraftPrereleaseAndFallsBackToBodyShaOrNone() {
        val draftJson = """{"tag_name":"v1.9.1","draft":true,"prerelease":false,"assets":[]}"""
        val preJson = """{"tag_name":"v1.9.1-rc1","draft":false,"prerelease":true,"assets":[]}"""
        assertNull(AppUpdateSupport.parseGitHubReleaseJson(draftJson))
        assertNull(AppUpdateSupport.parseGitHubReleaseJson(preJson))

        val bodyShaJson = """
            {
              "tag_name": "v1.9.1",
              "draft": false,
              "prerelease": false,
              "body": "Commit: 1234567890abcdef1234567890abcdef12345678\nSHA-256: `$bodyDigestHex`",
              "assets": [
                {
                  "name": "LiteTask_v1.9.1_release.apk",
                  "size": 9000000,
                  "browser_download_url": "https://example.com/LiteTask_v1.9.1_release.apk"
                }
              ]
            }
        """.trimIndent()
        val withBodySha = AppUpdateSupport.parseGitHubReleaseJson(bodyShaJson)!!
        assertEquals(bodyDigestHex, withBodySha.release.expectedSha256)
        assertEquals(Sha256Source.RELEASE_BODY, withBodySha.release.sha256Source)
        assertTrue(withBodySha.release.hasValidSha256)

        val noShaJson = """
            {
              "tag_name": "v1.9.2",
              "draft": false,
              "prerelease": false,
              "body": "Bug fixes only.",
              "assets": [
                {
                  "name": "LiteTask_v1.9.2_release.apk",
                  "size": 9000000,
                  "browser_download_url": "https://example.com/LiteTask_v1.9.2_release.apk"
                }
              ]
            }
        """.trimIndent()
        val withoutSha = AppUpdateSupport.parseGitHubReleaseJson(noShaJson)!!
        assertNull(withoutSha.release.expectedSha256)
        assertEquals(Sha256Source.NONE, withoutSha.release.sha256Source)
        assertFalse(withoutSha.release.hasValidSha256)
    }

    @Test
    fun parseSha256ChecksumTextMatchesTargetApkAndRejectsAmbiguity() {
        val multiLine = """
            # SHA256SUMS
            ${"b".repeat(64)}  LiteTask_v1.9.0_debug.apk
            $bodyDigestHex *LiteTask_v1.9.0_release.apk
        """.trimIndent()

        assertEquals(
            bodyDigestHex,
            AppUpdateSupport.parseSha256ChecksumText(multiLine, "LiteTask_v1.9.0_release.apk")
        )
        assertNull(
            AppUpdateSupport.parseSha256ChecksumText(multiLine, "OtherApp.apk")
        )
        assertEquals(
            releaseDigestHex,
            AppUpdateSupport.parseSha256ChecksumText(releaseDigestHex, "LiteTask_v1.9.0_release.apk")
        )
    }

    @Test
    fun computeSha256MatchesStandardTestVectorsAndSanitizesFileNames() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            AppUpdateSupport.computeSha256Hex("abc".toByteArray(Charsets.UTF_8))
        )
        assertEquals(
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
            AppUpdateSupport.computeSha256Hex(ByteArrayInputStream("hello".toByteArray(Charsets.UTF_8)))
        )

        val safe = AppUpdateSupport.sanitizeFileName("../../evil/LiteTask_v1.9.apk")
        assertFalse(safe.contains("/"))
        assertFalse(safe.contains("\\"))
        assertTrue(safe.endsWith(".apk"))
        assertEquals("fallback.apk", AppUpdateSupport.sanitizeFileName("not-an-apk.exe", "fallback.apk"))
    }

    @Test
    fun extractLatestTagFromWebResponseSupportsJsonAndRedirectUrl() {
        val json = """{"id":480202220,"tag_name":"v1.8.2","update_url":"/cdz-hy/LiteTask/releases/tag/v1.8.2"}"""
        assertEquals(
            "v1.8.2",
            AppUpdateSupport.extractLatestTagFromWebResponse(json, "https://github.com/cdz-hy/LiteTask/releases/tag/v1.8.2")
        )
        assertEquals(
            "v1.9.0+hotfix",
            AppUpdateSupport.extractLatestTagFromWebResponse(
                responseBody = "<html>redirected</html>",
                finalUrl = "https://github.com/cdz-hy/LiteTask/releases/tag/v1.9.0+hotfix"
            )
        )
        assertNull(
            AppUpdateSupport.extractLatestTagFromWebResponse(
                responseBody = "<html>no releases</html>",
                finalUrl = "https://github.com/cdz-hy/LiteTask/releases"
            )
        )
    }

    @Test
    fun parseExpandedAssetsHtmlExtractsReleaseApkDigestSizeAndSidecar() {
        val html = """
            <ul>
              <li class="Box-row">
                <a href="/cdz-hy/LiteTask/releases/download/v1.8.3/LiteTask_v1.8.3_debug.apk">
                  <span class="text-bold">LiteTask_v1.8.3_debug.apk</span>
                </a>
                <span class="Truncate-text">sha256:${"b".repeat(64)}</span>
                <span>4.10 MB</span>
              </li>
              <li class="Box-row">
                <a href="/cdz-hy/LiteTask/releases/download/v1.8.3/LiteTask_v1.8.3_release_20261213.apk">
                  <span class="text-bold">LiteTask_v1.8.3_release_20261213.apk</span>
                </a>
                <span class="Truncate-text">sha256:${releaseDigestHex.uppercase()}</span>
                <span>3.27 MB</span>
              </li>
              <li class="Box-row">
                <a href="/cdz-hy/LiteTask/releases/download/v1.8.3/LiteTask_v1.8.3_release_20261213.apk.sha256">
                  <span class="text-bold">LiteTask_v1.8.3_release_20261213.apk.sha256</span>
                </a>
                <span>128 Bytes</span>
              </li>
              <li class="Box-row">
                <a href="/cdz-hy/LiteTask/archive/refs/tags/v1.8.3.zip">Source code (zip)</a>
              </li>
            </ul>
        """.trimIndent()

        val parsed = AppUpdateSupport.parseExpandedAssetsHtml(html)
        assertNotNull(parsed.selectedApk)
        val apk = parsed.selectedApk!!
        assertEquals("LiteTask_v1.8.3_release_20261213.apk", apk.name)
        assertEquals(
            "https://github.com/cdz-hy/LiteTask/releases/download/v1.8.3/LiteTask_v1.8.3_release_20261213.apk",
            apk.downloadUrl
        )
        assertEquals(releaseDigestHex, apk.sha256Digest)
        assertTrue(apk.sizeBytes in 3_400_000L..3_460_000L)
        assertEquals(
            "https://github.com/cdz-hy/LiteTask/releases/download/v1.8.3/LiteTask_v1.8.3_release_20261213.apk.sha256",
            parsed.sha256SidecarUrl
        )
    }

    @Test
    fun parseReleasesAtomEntryExtractsTitleAndPlainTextNotes() {
        val atomXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <id>tag:github.com,2008:Repository/1104603678/v1.8.3</id>
                <updated>2026-12-13T14:20:00Z</updated>
                <link rel="alternate" type="text/html" href="https://github.com/cdz-hy/LiteTask/releases/tag/v1.8.3"/>
                <title>LiteTask(轻任务) v1.8.3</title>
                <content type="html">&lt;h3&gt;更新内容&lt;/h3&gt;&lt;ul&gt;&lt;li&gt;&lt;strong&gt;自动更新&lt;/strong&gt;：支持 SHA-256 &amp;amp; 校验&lt;/li&gt;&lt;/ul&gt;</content>
              </entry>
            </feed>
        """.trimIndent()

        val entry = AppUpdateSupport.parseReleasesAtomEntry(atomXml, "v1.8.3")
        assertNotNull(entry)
        assertEquals("LiteTask(轻任务) v1.8.3", entry!!.title)
        assertEquals("2026-12-13T14:20:00Z", entry.publishedAt)
        assertTrue(entry.releaseNotes.contains("更新内容"))
        assertTrue(entry.releaseNotes.contains("• 自动更新：支持 SHA-256 & 校验"))
        assertFalse(entry.releaseNotes.contains("<li>"))
    }
}
