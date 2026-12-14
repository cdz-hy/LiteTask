package com.litetask.app.util

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

data class DailyAdviceNotificationContent(
    val title: String,
    val shortText: String,
    val bigText: String,
    val itemCount: Int
)

/**
 * 每日定时后台日程规划的纯逻辑计算与通知摘要提取工具（无 Android 运行时依赖，便于单元测试）。
 */
object DailyAdviceScheduleSupport {

    /** 开机或重启后若错过当天设定时间在此窗口内，自动补跑一次（4 小时） */
    const val MISSED_WINDOW_MAX_MS = 4L * 60L * 60L * 1000L

    /** 若最近 30 分钟内刚成功生成过建议，非强制的定时触发直接跳过避免重复扣费 */
    const val RECENT_ADVICE_SKIP_MS = 30L * 60L * 1000L

    const val STATUS_SUCCESS = "SUCCESS"
    const val STATUS_FAILED = "FAILED"
    const val STATUS_SKIPPED_NO_KEY = "SKIPPED_NO_KEY"
    const val STATUS_SKIPPED_RECENT = "SKIPPED_RECENT"

    /**
     * 计算下一次闹钟触发时间（毫秒时间戳）。
     *
     * @param forceTomorrow 若为 true，强制预约至次日指定时分（用于闹钟刚触发后立即滚动预约下一天）
     */
    fun computeNextTriggerMillis(
        nowMillis: Long,
        hour: Int,
        minute: Int,
        zoneId: ZoneId = ZoneId.systemDefault(),
        forceTomorrow: Boolean = false
    ): Long {
        val safeHour = hour.coerceIn(0, 23)
        val safeMinute = minute.coerceIn(0, 59)
        val nowZdt = Instant.ofEpochMilli(nowMillis).atZone(zoneId)
        val targetTime = LocalTime.of(safeHour, safeMinute)

        var candidate = ZonedDateTime.of(nowZdt.toLocalDate(), targetTime, zoneId)
        if (forceTomorrow || !candidate.toInstant().toEpochMilli().let { it > nowMillis + 1_000L }) {
            candidate = ZonedDateTime.of(nowZdt.toLocalDate().plusDays(1), targetTime, zoneId)
        }
        return candidate.toInstant().toEpochMilli()
    }

    /**
     * 判断今天设定时间是否刚刚被关机/进程回收错过且值得自动补跑。
     */
    fun shouldCatchUpMissedToday(
        nowMillis: Long,
        hour: Int,
        minute: Int,
        lastScheduledRunDate: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
        maxCatchUpWindowMs: Long = MISSED_WINDOW_MAX_MS
    ): Boolean {
        val nowZdt = Instant.ofEpochMilli(nowMillis).atZone(zoneId)
        val today = nowZdt.toLocalDate()
        if (lastScheduledRunDate.trim() == today.toString()) {
            return false
        }
        val todaySlotMillis = ZonedDateTime.of(
            today,
            LocalTime.of(hour.coerceIn(0, 23), minute.coerceIn(0, 59)),
            zoneId
        ).toInstant().toEpochMilli()

        val elapsed = nowMillis - todaySlotMillis
        return elapsed in 0L..maxCatchUpWindowMs
    }

    /**
     * 后台定时任务执行前判断是否应跳过（防止当日重复执行或短时间内与前台手动生成撞车）。
     */
    fun shouldSkipScheduledGeneration(
        nowMillis: Long,
        lastScheduledRunDate: String,
        latestCompletedCreatedAt: Long?,
        force: Boolean,
        zoneId: ZoneId = ZoneId.systemDefault(),
        recentSkipWindowMs: Long = RECENT_ADVICE_SKIP_MS,
        rescheduledAtMillis: Long = 0L
    ): Boolean {
        if (force) return false
        val todayIso = Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate().toString()
        if (lastScheduledRunDate.trim() == todayIso) return true
        val generatedAfterLastReschedule = latestCompletedCreatedAt != null &&
            latestCompletedCreatedAt >= rescheduledAtMillis
        if (generatedAfterLastReschedule &&
            nowMillis >= latestCompletedCreatedAt!! &&
            (nowMillis - latestCompletedCreatedAt) < recentSkipWindowMs
        ) {
            return true
        }
        return false
    }

    fun formatLocalDateIso(millis: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
        return Instant.ofEpochMilli(millis).atZone(zoneId).toLocalDate().toString()
    }

    fun formatScheduleTime(hour: Int, minute: Int): String {
        return String.format(Locale.US, "%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))
    }

    fun isSameLocalDate(
        targetMillis: Long,
        referenceMillis: Long,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Boolean {
        val d1: LocalDate = Instant.ofEpochMilli(targetMillis).atZone(zoneId).toLocalDate()
        val d2: LocalDate = Instant.ofEpochMilli(referenceMillis).atZone(zoneId).toLocalDate()
        return d1 == d2
    }

    /**
     * 从生成的短期 / 长期 JSON 中提炼通知标题、折叠单行摘要与展开多行预览。
     */
    fun buildNotificationContent(
        shortTermJson: String,
        longTermJson: String,
        isZh: Boolean
    ): DailyAdviceNotificationContent {
        val shortItems = extractAdviceSnippets(shortTermJson, titleKey = "task_title")
        val longItems = extractAdviceSnippets(longTermJson, titleKey = "topic")
        val allItems = shortItems + longItems
        val totalCount = allItems.size

        if (allItems.isEmpty()) {
            val title = if (isZh) "今日日程规划已生成" else "Daily Schedule Plan Ready"
            val fallback = if (isZh) {
                "点击查看 AI 为你整理的今日待办节奏与行动建议"
            } else {
                "Tap to review your AI schedule plan and action tips for today"
            }
            return DailyAdviceNotificationContent(
                title = title,
                shortText = fallback,
                bigText = fallback,
                itemCount = 0
            )
        }

        val title = if (isZh) {
            "今日日程规划已生成（${totalCount}条建议）"
        } else {
            val unit = if (totalCount == 1) "tip" else "tips"
            "Daily Schedule Plan Ready ($totalCount $unit)"
        }

        val first = allItems.first()
        val shortText = formatLine(first.first, first.second, maxLength = 60)

        val previewLines = allItems.take(3).mapIndexed { index, (itemTitle, itemBody) ->
            "${index + 1}. ${formatLine(itemTitle, itemBody, maxLength = 72)}"
        }.toMutableList()

        if (totalCount > 3) {
            previewLines.add(
                if (isZh) "还有 ${totalCount - 3} 条建议，点击查看完整规划 →"
                else "+${totalCount - 3} more tips — tap to view full plan"
            )
        }

        return DailyAdviceNotificationContent(
            title = title,
            shortText = shortText,
            bigText = previewLines.joinToString("\n"),
            itemCount = totalCount
        )
    }

    private fun extractAdviceSnippets(rawJson: String, titleKey: String): List<Pair<String, String>> {
        if (rawJson.isBlank()) return emptyList()
        val root: JsonElement = runCatching { JsonParser.parseString(rawJson) }.getOrNull() ?: return emptyList()
        val array: JsonArray = when {
            root.isJsonArray -> root.asJsonArray
            root.isJsonObject -> {
                val obj = root.asJsonObject
                when {
                    obj.has("items") && obj.get("items").isJsonArray -> obj.getAsJsonArray("items")
                    obj.has("advices") && obj.get("advices").isJsonArray -> obj.getAsJsonArray("advices")
                    else -> return emptyList()
                }
            }
            else -> return emptyList()
        }

        val result = mutableListOf<Pair<String, String>>()
        for (el in array) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            val title = obj.safeString(titleKey).ifBlank { obj.safeString("title") }
            val content = obj.safeString("content")
            if (title.isBlank() && content.isBlank()) continue
            result.add(title to content)
        }
        return result
    }

    private fun formatLine(title: String, body: String, maxLength: Int): String {
        val raw = when {
            title.isNotBlank() && body.isNotBlank() -> "$title：$body"
            title.isNotBlank() -> title
            else -> body
        }.replace(Regex("""\s+"""), " ").trim()
        return if (raw.length > maxLength) raw.take(maxLength - 1) + "…" else raw
    }

    private fun com.google.gson.JsonObject.safeString(key: String): String {
        val el = get(key) ?: return ""
        return if (el.isJsonPrimitive && !el.isJsonNull) el.asString.trim() else ""
    }
}
