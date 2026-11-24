package com.litetask.app.ui.home

import com.litetask.app.data.model.TaskDetailComposite

// 定义列表项类型，用于在 LazyColumn 中混排
sealed class TimelineItem {
    data class TaskItem(val composite: TaskDetailComposite) : TimelineItem()
    object ExpiredHeader : TimelineItem()  // 已过期任务分隔线
    object HistoryHeader : TimelineItem()  // 已完成任务分隔线
    object Loading : TimelineItem()
}

/**
 * 列表视图时间线组装纯逻辑（仅影响首页列表视图呈现顺序，不改动甘特图与截止视图排序）。
 */
object TimelineListSupport {

    fun buildTimelineItems(
        allTasks: List<TaskDetailComposite>,
        additionalHistory: List<TaskDetailComposite>,
        isLoading: Boolean,
        mergeExpiredWithActive: Boolean
    ): List<TimelineItem> = buildList {
        val completedTasks = allTasks.filter { it.task.isDone }

        if (mergeExpiredWithActive) {
            val unifiedIncomplete = allTasks
                .filter { !it.task.isDone }
                .sortedWith(
                    compareByDescending<TaskDetailComposite> { it.task.isPinned }
                        .thenBy { it.task.startTime }
                        .thenBy { it.task.deadline }
                        .thenBy { it.task.id }
                )
            addAll(unifiedIncomplete.map { TimelineItem.TaskItem(it) })
        } else {
            val activeTasks = allTasks.filter { !it.task.isDone && !it.task.isExpired }
            val expiredTasks = allTasks.filter { !it.task.isDone && it.task.isExpired }

            // 1. 未完成任务（置顶优先，不显示置顶头部）
            addAll(activeTasks.map { TimelineItem.TaskItem(it) })

            // 2. 已过期任务
            if (expiredTasks.isNotEmpty()) {
                add(TimelineItem.ExpiredHeader)
                addAll(expiredTasks.map { TimelineItem.TaskItem(it) })
            }
        }

        // 3. 已完成任务
        if (completedTasks.isNotEmpty() || additionalHistory.isNotEmpty()) {
            add(TimelineItem.HistoryHeader)
            addAll(completedTasks.map { TimelineItem.TaskItem(it) })

            // 过滤掉已经在主流（前20条）中出现的已完成任务，避免分页加载时重复 ID 导致异常
            val completedIds = completedTasks.map { it.task.id }.toSet()
            val distinctAdditional = additionalHistory.filter {
                it.task.id !in completedIds && it.task.isDone
            }
            addAll(distinctAdditional.map { TimelineItem.TaskItem(it) })
        }

        // 4. 加载指示器
        if (isLoading) add(TimelineItem.Loading)
    }
}