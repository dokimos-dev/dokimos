package dev.dokimos.koog

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.asTool
import ai.koog.agents.features.eventHandler.feature.EventHandler
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.agents.testing.tools.mockLLMToolCall
import ai.koog.prompt.llm.LLModel
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** Runs a real agent with a mocked model, because [collectAgentTrace] finds Koog's methods by name. */
class KoogTraceWiringTest {

    @Tool
    @LLMDescription("Returns the weather for a city")
    fun getWeather(city: String): String = "Sunny in $city"

    @Test
    fun `collectAgentTrace records the tool call of an agent`() {
        val collector = KoogTraceCollector()
        val agent = AIAgent(
            promptExecutor = getMockExecutor {
                mockLLMAnswer("It is sunny.").asDefaultResponse
                mockLLMToolCall(::getWeather, "Paris") onRequestEquals "How is the weather?"
            },
            llmModel = mockk<LLModel>(relaxed = true),
            toolRegistry = ToolRegistry { tool(::getWeather.asTool()) },
        ) {
            install(EventHandler) { collectAgentTrace(collector) }
        }

        val response = agent.runBlocking("How is the weather?")

        val call = collector.toAgentTrace(response).toolCalls().single()
        assertThat(call.name()).isEqualTo("getWeather")
        assertThat(call.arguments()).isEqualTo(mapOf("city" to "Paris"))
        assertThat(call.result()).contains("Sunny in Paris")
    }
}
