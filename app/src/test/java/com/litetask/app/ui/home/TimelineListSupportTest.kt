package com.litetask.app.ui.home

import com.litetask.app.data.model.Task
import com.litetask.app.data.model.TaskDetailComposite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineListSupportTest {

    private fun composite(
        id: Long,
        title: String,
        startTime: Long,
        deadline: Long,
        isDone: Boolean = false,
        isExpired: Boolean = false,
        isPinned: Boolean = false
    ) = TaskDetailComposite(
        task = Task(
            id = id,
            title = title,
            startTime = startTime,
            deadline = deadline,
            isDone = isDone,
            isExpired = isExpired,
            isPinned = isPinned
        ),
        subTasks = emptyList(),
        reminders = emptyList(),
        category = null,
        components = emptyList()
    )

    @Test
    fun `default separated mode keeps active tasks before ExpiredHeader and expired tasks`() {
        val active = composite(id = 1L, title = "进行中", startTime = 3_000L, deadline = 4_000L)
        val expired = composite(id = 2L, title = "已过期", startTime = 1_000L, deadline = 2_000L, isExpired = true)
        val done = composite(id = 3L, title = "已完成", startTime = 500L, deadline = 1_000L, isDone = true)

        val items = TimelineListSupport.buildTimelineItems(
            allTasks = listOf(active, expired, done),
            additionalHistory = emptyList(),
            isLoading = false,
            mergeExpiredWithActive = false
        )

        assertTrue(items.any { it is TimelineItem.ExpiredHeader })
        val taskOrder = items.filterIsInstance<TimelineItem.TaskItem>().map { it.composite.task.id }
        assertEquals(listOf(1L, 2L, 3L), taskOrder)
    }

    @Test
    fun `merged mode unifies expired and active incomplete tasks by pin and chronological order`() {
        val expiredPinned = composite(id = 10L, title = "置顶已过期", startTime = 500L, deadline = 800L, isExpired = true, isPinned = true)
        val activePinned = composite(id = 11L, title = "置顶未过期", startTime = 2_000L, deadline = 3_000L, isPinned = true)
        val expiredEarly = composite(id = 12L, title = "较早过期", startTime = 1_000L, deadline = 1_200L, isExpired = true)
        val activeLater = composite(id = 13L, title = "后续待办", startTime = 4_000L, deadline = 5_000L)
        val done = composite(id = 14L, title = "已完成", startTime = 100L, deadline = 200L, isDone = true)

        // 传入故意打乱的 DAO 顺序，确认统一重排逻辑生效
        val items = TimelineListSupport.buildTimelineItems(
            allTasks = listOf(activePinned, activeLater, expiredPinned, expiredEarly, done),
            additionalHistory = emptyList(),
            isLoading = false,
            mergeExpiredWithActive = true
        )

        assertFalse(items.any { it is TimelineItem.ExpiredHeader })
        assertTrue(items.any { it is TimelineItem.HistoryHeader })
        val taskOrder = items.filterIsInstance<TimelineItem.TaskItem>().map { it.composite.task.id }
        // 置顶任务均排在顶部，其次所有未完成任务统一按 startTime -> deadline 排列，最后是已完成
        assertEquals(listOf(10L, 11L, 12L, 13L, 14L), taskOrder)
    }
}
