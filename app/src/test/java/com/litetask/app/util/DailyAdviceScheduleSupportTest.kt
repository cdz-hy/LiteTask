package com.litetask.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class DailyAdviceScheduleSupportTest {

    private val shanghaiZone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun epochMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long {
        return LocalDateTime.of(year, month, day, hour, minute, second)
            .atZone(shanghaiZone)
            .toInstant()
            .toEpochMilli()
    }

    @Test
    fun computeNextTriggerSchedulesTodayTomorrowAndForceTomorrowAccurately() {
        val morningNow = epochMillis(2026, 12, 14, 7, 30)
        val today8am = DailyAdviceScheduleSupport.computeNextTriggerMillis(
            nowMillis = morningNow,
            hour = 8,
            minute = 0,
            zoneId = shanghaiZone
        )
        assertEquals(epochMillis(2026, 12, 14, 8, 0), today8am)

        val after8am = epochMillis(2026, 12, 14, 8, 0, 5)
        val tomorrow8am = DailyAdviceScheduleSupport.computeNextTriggerMillis(
            nowMillis = after8am,
            hour = 8,
            minute = 0,
            zoneId = shanghaiZone
        )
        assertEquals(epochMillis(2026, 12, 15, 8, 0), tomorrow8am)

        // 刚触发闹钟时强制滚动到明天，避免因毫秒误差在同一分钟重复触发
        val forcedTomorrow = DailyAdviceScheduleSupport.computeNextTriggerMillis(
            nowMillis = epochMillis(2026, 12, 14, 7, 59, 59),
            hour = 8,
            minute = 0,
            zoneId = shanghaiZone,
            forceTomorrow = true
        )
        assertEquals(epochMillis(2026, 12, 15, 8, 0), forcedTomorrow)
    }

    @Test
    fun shouldCatchUpMissedTodayRespectsWindowAndRunDate() {
        // 设定 08:00，当前 09:30 且今天未跑 -> 命中 4 小时补跑窗口
        assertTrue(
            DailyAdviceScheduleSupport.shouldCatchUpMissedToday(
                nowMillis = epochMillis(2026, 12, 14, 9, 30),
                hour = 8,
                minute = 0,
                lastScheduledRunDate = "2026-12-13",
                zoneId = shanghaiZone
            )
        )

        // 今天已跑过 -> 不补跑
        assertFalse(
            DailyAdviceScheduleSupport.shouldCatchUpMissedToday(
                nowMillis = epochMillis(2026, 12, 14, 9, 30),
                hour = 8,
                minute = 0,
                lastScheduledRunDate = "2026-12-14",
                zoneId = shanghaiZone
            )
        )

        // 尚未到达设定时间 -> 不补跑
        assertFalse(
            DailyAdviceScheduleSupport.shouldCatchUpMissedToday(
                nowMillis = epochMillis(2026, 12, 14, 7, 50),
                hour = 8,
                minute = 0,
                lastScheduledRunDate = "",
                zoneId = shanghaiZone
            )
        )

        // 超过 4 小时补跑窗口（如晚上 22:00 才开机）-> 不再补发早报
        assertFalse(
            DailyAdviceScheduleSupport.shouldCatchUpMissedToday(
                nowMillis = epochMillis(2026, 12, 14, 22, 0),
                hour = 8,
                minute = 0,
                lastScheduledRunDate = "",
                zoneId = shanghaiZone
            )
        )
    }

    @Test
    fun shouldSkipScheduledGenerationDeduplicatesSameDayAndRecentManualRuns() {
        val now = epochMillis(2026, 12, 14, 20, 0)

        // 今天定时任务已执行过 -> 跳过
        assertTrue(
            DailyAdviceScheduleSupport.shouldSkipScheduledGeneration(
                nowMillis = now,
                lastScheduledRunDate = "2026-12-14",
                latestCompletedCreatedAt = null,
                force = false,
                zoneId = shanghaiZone
            )
        )

        // 15 分钟前用户刚手动生成过 -> 跳过
        assertTrue(
            DailyAdviceScheduleSupport.shouldSkipScheduledGeneration(
                nowMillis = now,
                lastScheduledRunDate = "2026-12-13",
                latestCompletedCreatedAt = now - 15 * 60_000L,
                force = false,
                zoneId = shanghaiZone
            )
        )

        // 早上 09:00 前台生成过，晚上 20:00 定时任务尚未执行 -> 允许如期刷新
        assertFalse(
            DailyAdviceScheduleSupport.shouldSkipScheduledGeneration(
                nowMillis = now,
                lastScheduledRunDate = "2026-12-13",
                latestCompletedCreatedAt = epochMillis(2026, 12, 14, 9, 0),
                force = false,
                zoneId = shanghaiZone
            )
        )

        // 强制后台试跑 -> 永不跳过
        assertFalse(
            DailyAdviceScheduleSupport.shouldSkipScheduledGeneration(
                nowMillis = now,
                lastScheduledRunDate = "2026-12-14",
                latestCompletedCreatedAt = now - 60_000L,
                force = true,
                zoneId = shanghaiZone
            )
        )

        // 用户在旧建议生成之后主动修改了定时时间 -> 新时间点即使距旧建议不足 30 分钟也应如期执行
        assertFalse(
            DailyAdviceScheduleSupport.shouldSkipScheduledGeneration(
                nowMillis = now,
                lastScheduledRunDate = "",
                latestCompletedCreatedAt = now - 10 * 60_000L,
                force = false,
                zoneId = shanghaiZone,
                rescheduledAtMillis = now - 3 * 60_000L
            )
        )
    }

    @Test
    fun buildNotificationContentExtractsShortAndLongTermSummariesBilingually() {
        val shortJson = """
            [
              {"task_title": "完成周报整理", "content": "建议在上午 09:30 精力高峰期优先收尾"},
              {"task_title": "体检预约", "content": "今天 15:00 前完成线上改期"}
            ]
        """.trimIndent()
        val longJson = """
            [
              {"topic": "晚间任务防堆积", "content": "本周连续三天晚间任务延期，建议前置拆分"},
              {"topic": "睡眠节律", "content": "保持 23:30 前结束高负荷工作"}
            ]
        """.trimIndent()

        val zh = DailyAdviceScheduleSupport.buildNotificationContent(shortJson, longJson, isZh = true)
        assertEquals(4, zh.itemCount)
        assertTrue(zh.title.contains("4条建议"))
        assertTrue(zh.shortText.contains("完成周报整理"))
        assertTrue(zh.bigText.contains("1. 完成周报整理"))
        assertTrue(zh.bigText.contains("3. 晚间任务防堆积"))
        assertTrue(zh.bigText.contains("还有 1 条建议"))

        val en = DailyAdviceScheduleSupport.buildNotificationContent(shortJson, longJson, isZh = false)
        assertEquals(4, en.itemCount)
        assertTrue(en.title.contains("4 tips"))
        assertTrue(en.bigText.contains("+1 more tips"))

        val empty = DailyAdviceScheduleSupport.buildNotificationContent("{}", "[]", isZh = true)
        assertEquals(0, empty.itemCount)
        assertEquals("今日日程规划已生成", empty.title)
        assertTrue(empty.bigText.isNotBlank())
    }

    @Test
    fun formatScheduleTimeClampsOutOfRangeValues() {
        assertEquals("08:05", DailyAdviceScheduleSupport.formatScheduleTime(8, 5))
        assertEquals("00:00", DailyAdviceScheduleSupport.formatScheduleTime(-3, -10))
        assertEquals("23:59", DailyAdviceScheduleSupport.formatScheduleTime(30, 99))
    }
}
