package com.litetask.app.data.ai

import com.litetask.app.data.model.Task
import com.litetask.app.data.model.Category

/**
 * AI 提供商接口
 * 使用适配器模式，支持不同的 AI 服务提供商
 */
/**
 * AI 任务识别行为配置（由上层依据用户设置与本地上下文注入）。
 */
data class AiTaskParseOptions(
    val autoSubTasks: Boolean = false,
    val autoReminders: Boolean = true,
    val anchorLocationsSummary: String = "",
    val preferredTravelModeCode: String = "driving",
    val hasTravelTools: Boolean = false
)

interface AIProvider {
    /**
     * 从文本中解析任务
     * @param apiKey API 密钥
     * @param text 用户输入的文本
     * @param categories 可用的分类列表
     * @param options 任务识别行为选项（子任务自动拆解、自动配置提醒、锚点位置等）
     * @return 解析出的任务列表
     */
    suspend fun parseTasksFromText(
        apiKey: String,
        model: String,
        text: String,
        categories: List<Category>,
        imageBases64: List<String>? = null,
        options: AiTaskParseOptions = AiTaskParseOptions()
    ): Result<List<Task>>

    /**
     * 测试 API 连通性并获取模型列表
     * @param apiKey API 密钥
     * @return 成功时返回模型列表
     */
    suspend fun testConnection(apiKey: String, model: String): Result<List<Pair<String, String>>>
    
    /**
     * 获取提供商名称
     */
    fun getProviderName(): String

    /**
     * 带工具调用的对话 (用于 Agent 模式)
     */
    suspend fun chatWithTools(
        apiKey: String,
        model: String,
        messages: org.json.JSONArray,
        tools: org.json.JSONArray? = null
    ): Result<org.json.JSONObject>

    /**
     * 生成子任务
     */
    suspend fun generateSubTasks(
        apiKey: String,
        model: String,
        context: SubTaskGenerationContext,
        imageBases64: List<String>? = null
    ): Result<List<String>>
}
