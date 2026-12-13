package com.litetask.app.data.ai

import com.litetask.app.data.model.Category
import com.litetask.app.data.model.Task
import com.litetask.app.data.model.displayName
import com.litetask.app.util.AppLocaleManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class AiTokenScenario {
    TASK_PARSE,
    AGENT_CHAT,
    SUBTASK_GEN,
    PROBE
}

/**
 * OpenAI 兼容协议提供方基类，统一封装解析、连通性测试、工具调用与子任务生成流程。
 */
abstract class BaseOpenAICompatibleProvider : AIProvider {

    protected val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(45, TimeUnit.SECONDS)
        .readTimeout(150, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    protected abstract fun resolveChatCompletionsUrl(): String
    protected abstract fun resolveModelsUrl(): String
    protected abstract val providerErrorLabel: String

    protected open val maxTokensParamName: String = "max_tokens"
    protected open val fallbackChatTestOnModelsUnsupported: Boolean = false

    protected open fun resolveMaxTokens(model: String, scenario: AiTokenScenario): Int {
        val highBudget = isHighOutputOrReasoningModel(model)
        return when (scenario) {
            AiTokenScenario.PROBE -> 64
            AiTokenScenario.SUBTASK_GEN -> if (highBudget) 8192 else 4096
            AiTokenScenario.TASK_PARSE -> if (highBudget) 16384 else 8192
            AiTokenScenario.AGENT_CHAT -> if (highBudget) 16384 else 12288
        }
    }

    protected open fun decorateRequestBody(body: JSONObject) {}

    override suspend fun parseTasksFromText(
        apiKey: String,
        model: String,
        text: String,
        categories: List<Category>,
        imageBases64: List<String>?,
        options: AiTaskParseOptions
    ): Result<List<Task>> = withContext(Dispatchers.IO) {
        try {
            val isZh = AppLocaleManager.isChinese()
            val currentDate = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date())
            val categoryPrompt = if (categories.isNotEmpty()) {
                categories.joinToString(" | ") { it.displayName(isZh) }
            } else {
                if (isZh) "工作 | 生活 | 学习 | 紧急" else "Work | Life | Study | Urgent"
            }
            val defaultCategoryName = categories.firstOrNull { it.isDefault }?.displayName(isZh)
                ?: categories.firstOrNull()?.displayName(isZh)
                ?: if (isZh) "工作" else "Work"

            val systemPrompt = if (isZh) {
                """
# Role: LiteTask 智能日程规划师
# Context: Now = $currentDate
# Goal: 将语音输入解析为结构化 JSON Array。

# Rules
1. **拆分与纠错**: 识别多任务，修正语音/逻辑错误。无效输入返 `[]`。
2. **时间推断 (核心)**:
   - 默认/单点时间: 视为 endTime (截止)，startTime 设为 Now。
   - 明确起止: 仅在明确"从X到Y"时设定具体区间。
   - 无时间: endTime = Now + 24h。
3. **分类**: 请严格从以下类别中选择 (默认: $defaultCategoryName):
   $categoryPrompt
4. **描述生成**: `description` 必须基于用户原始输入生成真实有意义的简要描述:
   - 提取并扩展用户提到的具体细节（地点、人物、数量、方式等）
   - 若用户输入简短，合理推断任务的目的或上下文
   - 禁止生成空洞模板化内容，每个描述必须与该任务直接相关
   - 长度控制在 10-50 字
5. **目的地与扩展组件抽取 (按需)**:
${AiTaskComponentParser.buildComponentRulesPrompt(options)}

# Output
仅返回纯 JSON 数组，无 Markdown。
[{"title":"精炼标题<20字","startTime":"yyyy-MM-dd HH:mm","endTime":"yyyy-MM-dd HH:mm","type":"分类名称","description":"基于输入的真实任务描述","destination":"明确的地点名称或对象(可选)",${AiTaskComponentParser.buildJsonFieldsExample(options)}}]
                """.trimIndent()
            } else {
                """
# Role: LiteTask Smart Schedule Planner
# Context: Now = $currentDate
# Goal: Parse the user's input into a structured JSON array of tasks.

# Rules
1. **Split & Fix**: Identify multiple tasks and correct transcription/phrasing typos. Return `[]` for invalid/empty input.
2. **Time Inference (Core)**:
   - Single time / default: treat as `endTime` (deadline) and set `startTime` to Now.
   - Explicit range: set exact range only when "from X to Y" is stated.
   - No time mentioned: set `endTime` = Now + 24h.
3. **Category**: Pick strictly from (default: $defaultCategoryName):
   $categoryPrompt
4. **Description**: Write a meaningful, concise `description` grounded in the input:
   - Include specific details (place, people, quantity, method, etc.).
   - If brief, infer reasonable context without empty boilerplate.
   - Keep it around 10-50 words in the input language.
5. **Destination & Components (As Needed)**:
${AiTaskComponentParser.buildComponentRulesPrompt(options)}

# Output
Return only a pure JSON array with no Markdown fences.
[{"title":"Concise title","startTime":"yyyy-MM-dd HH:mm","endTime":"yyyy-MM-dd HH:mm","type":"Category name","description":"Grounded task description","destination":"Explicit place or object (optional)",${AiTaskComponentParser.buildJsonFieldsExample(options)}}]
                """.trimIndent()
            }

            val requestBody = JSONObject().apply {
                put("model", model)
                put("messages", JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                    put(buildUserMessage(text, imageBases64))
                })
                put("temperature", 0.7)
                put(maxTokensParamName, resolveMaxTokens(model, AiTokenScenario.TASK_PARSE))
                decorateRequestBody(this)
            }

            val jsonResponse = executeChatPost(apiKey, requestBody)
                .getOrElse { return@withContext Result.failure(it) }
            val content = extractAssistantContent(jsonResponse)
            val parsed = AiTaskComponentParser.parseTaskArrayFromAiOutput(
                rawContent = content,
                originalText = text,
                categories = categories,
                options = options
            )
            if (parsed.isFailure && isTruncatedByLength(jsonResponse)) {
                return@withContext Result.failure(
                    Exception(
                        if (isZh) "AI 输出达到最大长度限制被截断，请精简输入内容或分批录入"
                        else "AI output was truncated at the max token limit. Please shorten your input or split it."
                    )
                )
            }
            parsed
        } catch (e: org.json.JSONException) {
            val isZh = AppLocaleManager.isChinese()
            Result.failure(Exception(if (isZh) "JSON 解析失败: ${e.message}" else "JSON parsing failed: ${e.message}", e))
        } catch (e: java.net.UnknownHostException) {
            val isZh = AppLocaleManager.isChinese()
            Result.failure(Exception(if (isZh) "网络连接失败，请检查网络设置" else "Network connection failed. Please check your network.", e))
        } catch (e: java.net.SocketTimeoutException) {
            val isZh = AppLocaleManager.isChinese()
            Result.failure(Exception(if (isZh) "请求超时，请稍后重试" else "Request timed out. Please try again later.", e))
        } catch (e: java.net.ConnectException) {
            val isZh = AppLocaleManager.isChinese()
            Result.failure(Exception(if (isZh) "无法连接到服务器，请稍后重试" else "Unable to connect to server. Please try again later.", e))
        } catch (e: java.net.SocketException) {
            val isZh = AppLocaleManager.isChinese()
            Result.failure(Exception(if (isZh) "网络连接异常，请检查网络设置" else "Network error. Please check your network settings.", e))
        } catch (e: Exception) {
            val isZh = AppLocaleManager.isChinese()
            Result.failure(Exception(if (isZh) "$providerErrorLabel 解析失败: ${e.message}" else "$providerErrorLabel parse failed: ${e.message}", e))
        }
    }

    override suspend fun testConnection(apiKey: String, model: String): Result<List<Pair<String, String>>> =
        withContext(Dispatchers.IO) {
            try {
                val requestBuilder = Request.Builder().url(resolveModelsUrl()).get()
                if (apiKey.isNotBlank()) {
                    requestBuilder.addHeader("Authorization", "Bearer $apiKey")
                }

                client.newCall(requestBuilder.build()).execute().use { response ->
                    if (response.isSuccessful) {
                        val responseBody = response.body?.string() ?: return@withContext Result.success(emptyList())
                        val jsonResponse = JSONObject(responseBody)
                        val dataArray = jsonResponse.optJSONArray("data") ?: JSONArray()
                        val models = mutableListOf<Pair<String, String>>()
                        for (i in 0 until dataArray.length()) {
                            val obj = dataArray.optJSONObject(i) ?: continue
                            val id = obj.optString("id")
                            if (id.isNotBlank()) {
                                models.add(id to id)
                            }
                        }
                        return@withContext Result.success(models)
                    }

                    if (fallbackChatTestOnModelsUnsupported && response.code in setOf(404, 405, 501)) {
                        return@withContext testViaMinimalChat(apiKey, model)
                    }

                    Result.failure(mapHttpError(response.code))
                }
            } catch (e: java.net.UnknownHostException) {
                Result.failure(
                    Exception(if (AppLocaleManager.isChinese()) "无法连接服务器，请检查网络或接口地址" else "Unable to reach server. Check network or endpoint.")
                )
            } catch (e: java.net.SocketTimeoutException) {
                Result.failure(Exception(if (AppLocaleManager.isChinese()) "连接超时" else "Connection timed out"))
            } catch (e: java.net.ConnectException) {
                Result.failure(Exception(if (AppLocaleManager.isChinese()) "服务器连接失败" else "Failed to connect to server"))
            } catch (e: IllegalArgumentException) {
                Result.failure(Exception(if (AppLocaleManager.isChinese()) "Base URL 格式无效，请检查地址" else "Invalid Base URL format"))
            } catch (e: Exception) {
                Result.failure(Exception(if (AppLocaleManager.isChinese()) "网络错误: ${e.message}" else "Network error: ${e.message}"))
            }
        }

    private fun testViaMinimalChat(apiKey: String, model: String): Result<List<Pair<String, String>>> {
        if (model.isBlank()) {
            return Result.failure(
                Exception(
                    if (AppLocaleManager.isChinese()) "该接口不支持 /models 查询，请先填写模型 ID 后再测试连接"
                    else "This endpoint does not support /models listing. Please enter a Model ID before testing."
                )
            )
        }
        val probeBody = JSONObject().apply {
            put("model", model)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", "hi")
                })
            })
            put(maxTokensParamName, resolveMaxTokens(model, AiTokenScenario.PROBE))
        }
        val requestBuilder = Request.Builder()
            .url(resolveChatCompletionsUrl())
            .addHeader("Content-Type", "application/json")
            .post(probeBody.toString().toRequestBody(JSON_MEDIA_TYPE))
        if (apiKey.isNotBlank()) {
            requestBuilder.addHeader("Authorization", "Bearer $apiKey")
        }
        client.newCall(requestBuilder.build()).execute().use { response ->
            return if (response.isSuccessful) {
                Result.success(emptyList())
            } else {
                Result.failure(mapHttpError(response.code))
            }
        }
    }

    override suspend fun chatWithTools(
        apiKey: String,
        model: String,
        messages: JSONArray,
        tools: JSONArray?
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        try {
            val requestBody = JSONObject().apply {
                put("model", model)
                put("messages", messages)
                if (tools != null && tools.length() > 0) {
                    put("tools", tools)
                }
                put("temperature", 0.3)
                put(maxTokensParamName, resolveMaxTokens(model, AiTokenScenario.AGENT_CHAT))
                decorateRequestBody(this)
            }
            executeChatPost(apiKey, requestBody)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun generateSubTasks(
        apiKey: String,
        model: String,
        context: SubTaskGenerationContext,
        imageBases64: List<String>?
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        try {
            val isZh = AppLocaleManager.isChinese()
            val systemPrompt = SubTaskGenerationSupport.buildSystemPrompt(context)
            val promptText = if (context.refinementFeedback.isNotBlank()) {
                if (isZh) "请根据任务详情和我的微调要求重新输出优化后的子任务 JSON 数组。"
                else "Please regenerate the refined subtasks JSON array based on the task details and my feedback."
            } else {
                if (isZh) "请帮我结合任务详情与当前进度进行子任务拆解。"
                else "Please break this task down into concrete subtasks based on the details and current progress."
            }

            val requestBody = JSONObject().apply {
                put("model", model)
                put("messages", JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                    put(buildUserMessage(promptText, imageBases64))
                })
                put("temperature", 0.4)
                put(maxTokensParamName, resolveMaxTokens(model, AiTokenScenario.SUBTASK_GEN))
                decorateRequestBody(this)
            }

            val jsonResponse = executeChatPost(apiKey, requestBody)
                .getOrElse { return@withContext Result.failure(it) }
            val content = extractAssistantContent(jsonResponse).trim()

            val subTasksResult = SubTaskGenerationSupport.parseAndCleanSubTasks(
                rawContent = content,
                existingSubTasks = context.existingSubTasks,
                mode = context.mode
            )
            if (subTasksResult.isFailure && isTruncatedByLength(jsonResponse)) {
                return@withContext Result.failure(
                    Exception(
                        if (isZh) "子任务生成超出最大输出长度被截断，请重试或适当精简补充要求"
                        else "Subtask generation exceeded max output length and was truncated. Please try again with shorter context."
                    )
                )
            }
            subTasksResult
        } catch (e: org.json.JSONException) {
            val isZh = AppLocaleManager.isChinese()
            Result.failure(Exception(if (isZh) "子任务 JSON 解析失败: ${e.message}" else "Subtask JSON parsing failed: ${e.message}", e))
        } catch (e: java.net.UnknownHostException) {
            val isZh = AppLocaleManager.isChinese()
            Result.failure(Exception(if (isZh) "子任务生成失败：网络连接失败，请检查网络设置" else "Subtask generation failed: network connection error", e))
        } catch (e: java.net.SocketTimeoutException) {
            val isZh = AppLocaleManager.isChinese()
            Result.failure(Exception(if (isZh) "子任务生成失败：请求超时，请稍后重试" else "Subtask generation failed: request timed out", e))
        } catch (e: java.net.ConnectException) {
            val isZh = AppLocaleManager.isChinese()
            Result.failure(Exception(if (isZh) "子任务生成失败：无法连接到服务器，请稍后重试" else "Subtask generation failed: unable to connect to server", e))
        } catch (e: Exception) {
            val isZh = AppLocaleManager.isChinese()
            Result.failure(Exception(if (isZh) "子任务生成失败: ${e.message}" else "Subtask generation failed: ${e.message}", e))
        }
    }

    private fun executeChatPost(
        apiKey: String,
        requestBody: JSONObject,
        allowTokenDowngradeRetry: Boolean = true
    ): Result<JSONObject> {
        val requestBuilder = Request.Builder()
            .url(resolveChatCompletionsUrl())
            .addHeader("Content-Type", "application/json")
            .post(requestBody.toString().toRequestBody(JSON_MEDIA_TYPE))
        if (apiKey.isNotBlank()) {
            requestBuilder.addHeader("Authorization", "Bearer $apiKey")
        }

        client.newCall(requestBuilder.build()).execute().use { response ->
            val responseBody = response.body?.string()
            if (!response.isSuccessful) {
                if (allowTokenDowngradeRetry && response.code == 400 && !responseBody.isNullOrBlank()) {
                    val currentTokens = requestBody.optInt(maxTokensParamName, -1)
                    val downgraded = if (currentTokens > 0) {
                        resolveDowngradedMaxTokens(currentTokens, responseBody)
                    } else null
                    if (downgraded != null && downgraded < currentTokens) {
                        val retryBody = JSONObject(requestBody.toString()).apply {
                            put(maxTokensParamName, downgraded)
                        }
                        return executeChatPost(apiKey, retryBody, allowTokenDowngradeRetry = false)
                    }
                }
                val isZh = AppLocaleManager.isChinese()
                val prefix = if (isZh) "API 请求失败" else "API request failed"
                val errorMessage = if (!responseBody.isNullOrEmpty()) {
                    "$prefix: ${response.code} - $responseBody"
                } else {
                    "$prefix: ${response.code} ${response.message}"
                }
                return Result.failure(Exception(errorMessage))
            }
            if (responseBody.isNullOrBlank()) {
                return Result.failure(Exception(if (AppLocaleManager.isChinese()) "响应为空" else "Empty response"))
            }
            return Result.success(JSONObject(responseBody))
        }
    }

    private fun buildUserMessage(text: String, imageBases64: List<String>?): JSONObject {
        return JSONObject().apply {
            put("role", "user")
            if (!imageBases64.isNullOrEmpty()) {
                put("content", JSONArray().apply {
                    put(JSONObject().apply {
                        put("type", "text")
                        put("text", text)
                    })
                    imageBases64.forEach { base64 ->
                        put(JSONObject().apply {
                            put("type", "image_url")
                            put("image_url", JSONObject().apply {
                                put("url", "data:image/jpeg;base64,$base64")
                            })
                        })
                    }
                })
            } else {
                put("content", text)
            }
        }
    }

    private fun extractAssistantContent(jsonResponse: JSONObject): String {
        val message = jsonResponse
            .getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
        if (message.isNull("content")) return ""
        return message.optString("content", "")
    }

    private fun mapHttpError(code: Int): Exception {
        val isZh = AppLocaleManager.isChinese()
        return when (code) {
            401 -> Exception(if (isZh) "API Key 无效" else "Invalid API Key")
            403 -> Exception(if (isZh) "API Key 权限不足" else "Insufficient API Key permissions")
            429 -> Exception(if (isZh) "请求过于频繁" else "Too many requests")
            else -> Exception(if (isZh) "服务器错误: $code" else "Server error: $code")
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        private val RANGE_UPPER_REGEX = Regex("\\[\\s*\\d+\\s*,\\s*(\\d{3,6})\\s*]")
        private val MAX_CEILING_REGEX = Regex(
            "(?:maximum|max(?:imum)?\\s+(?:value|limit|allowed|is)|<=|less than or equal to|at most)\\s*[:=]?\\s*(\\d{3,6})",
            RegexOption.IGNORE_CASE
        )

        internal fun isHighOutputOrReasoningModel(model: String): Boolean {
            val lower = model.trim().lowercase(Locale.ROOT)
            return lower.contains("reasoner") ||
                lower.contains("r1") ||
                lower.contains("thinking") ||
                lower.contains("mimo") ||
                lower.contains("claude") ||
                lower.contains("gemini") ||
                lower.contains("pro") ||
                lower.startsWith("o1") ||
                lower.startsWith("o3") ||
                lower.startsWith("o4")
        }

        internal fun resolveDowngradedMaxTokens(currentTokens: Int, errorBody: String): Int? {
            if (currentTokens <= 1024) return null
            val lower = errorBody.lowercase(Locale.ROOT)
            val mentionsTokenParam = lower.contains("max_tokens") ||
                lower.contains("max_completion_tokens") ||
                lower.contains("maximum context") ||
                lower.contains("output tokens")
            if (!mentionsTokenParam) return null

            val explicitLimit = RANGE_UPPER_REGEX.find(errorBody)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: MAX_CEILING_REGEX.find(errorBody)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (explicitLimit != null && explicitLimit in 512 until currentTokens) {
                return explicitLimit
            }

            return when {
                currentTokens > 8192 -> 8192
                currentTokens > 4096 -> 4096
                currentTokens > 2048 -> 2048
                else -> null
            }
        }

        internal fun isTruncatedByFinishReason(finishReason: String?): Boolean {
            return finishReason?.trim()?.lowercase(Locale.ROOT) == "length"
        }

        internal fun isTruncatedByLength(jsonResponse: JSONObject): Boolean {
            val finishReason = jsonResponse.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optString("finish_reason", "")
            return isTruncatedByFinishReason(finishReason)
        }
    }
}
