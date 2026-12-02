package com.litetask.app.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiTokenBudgetTest {

    @Test
    fun `provider token budgets expand for reasoning and respect DeepSeek chat cap`() {
        val xiaomi = object : BaseOpenAICompatibleProvider() {
            private val delegate = XiaoMiProvider()
            override fun resolveChatCompletionsUrl() = ""
            override fun resolveModelsUrl() = ""
            override val providerErrorLabel = "test"
            override fun getProviderName() = "test"
            fun budget(model: String, scenario: AiTokenScenario): Int {
                val method = XiaoMiProvider::class.java.getDeclaredMethod(
                    "resolveMaxTokens",
                    String::class.java,
                    AiTokenScenario::class.java
                )
                method.isAccessible = true
                return method.invoke(delegate, model, scenario) as Int
            }
        }
        assertEquals(16384, xiaomi.budget("mimo-v2-pro", AiTokenScenario.AGENT_CHAT))
        assertEquals(16384, xiaomi.budget("mimo-v2-flash", AiTokenScenario.TASK_PARSE))
        assertEquals(8192, xiaomi.budget("mimo-v2-flash", AiTokenScenario.SUBTASK_GEN))
        assertEquals(64, xiaomi.budget("mimo-v2-flash", AiTokenScenario.PROBE))

        val deepseek = DeepSeekProvider()
        val dsMethod = DeepSeekProvider::class.java.getDeclaredMethod(
            "resolveMaxTokens",
            String::class.java,
            AiTokenScenario::class.java
        )
        dsMethod.isAccessible = true
        assertEquals(8192, dsMethod.invoke(deepseek, "deepseek-chat", AiTokenScenario.AGENT_CHAT) as Int)
        assertEquals(4096, dsMethod.invoke(deepseek, "deepseek-chat", AiTokenScenario.SUBTASK_GEN) as Int)
        assertEquals(16384, dsMethod.invoke(deepseek, "deepseek-reasoner", AiTokenScenario.AGENT_CHAT) as Int)
        assertEquals(8192, dsMethod.invoke(deepseek, "deepseek-reasoner", AiTokenScenario.SUBTASK_GEN) as Int)
    }

    @Test
    fun `resolveDowngradedMaxTokens parses explicit provider ceiling and falls back cleanly`() {
        assertEquals(
            8192,
            BaseOpenAICompatibleProvider.resolveDowngradedMaxTokens(
                currentTokens = 16384,
                errorBody = """{"error":{"message":"Invalid max_tokens value, the valid range of max_tokens is [1, 8192]"}}"""
            )
        )
        assertEquals(
            4096,
            BaseOpenAICompatibleProvider.resolveDowngradedMaxTokens(
                currentTokens = 8192,
                errorBody = """{"error":{"message":"max_completion_tokens maximum is 4096"}}"""
            )
        )
        assertEquals(
            8192,
            BaseOpenAICompatibleProvider.resolveDowngradedMaxTokens(
                currentTokens = 16384,
                errorBody = """{"error":{"message":"max_tokens exceeded model limit"}}"""
            )
        )
        assertNull(
            BaseOpenAICompatibleProvider.resolveDowngradedMaxTokens(
                currentTokens = 8192,
                errorBody = """{"error":{"message":"Invalid API key"}}"""
            )
        )
    }

    @Test
    fun `isTruncatedByFinishReason detects length finish reason accurately`() {
        assertTrue(BaseOpenAICompatibleProvider.isTruncatedByFinishReason("length"))
        assertTrue(BaseOpenAICompatibleProvider.isTruncatedByFinishReason(" LENGTH "))
        assertFalse(BaseOpenAICompatibleProvider.isTruncatedByFinishReason("stop"))
        assertFalse(BaseOpenAICompatibleProvider.isTruncatedByFinishReason("tool_calls"))
        assertFalse(BaseOpenAICompatibleProvider.isTruncatedByFinishReason(null))
    }
}
