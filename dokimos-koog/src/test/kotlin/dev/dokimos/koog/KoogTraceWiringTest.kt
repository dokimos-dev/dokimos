package dev.dokimos.koog

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.AIAgentService
import ai.koog.agents.core.agent.createAgentTool
import ai.koog.agents.core.tools.ToolException
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.asTool
import ai.koog.agents.features.eventHandler.feature.EventHandler
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.agents.testing.tools.mockLLMToolCall
import ai.koog.prompt.llm.LLModel
import dev.dokimos.core.evaluators.agents.ToolErrorEvaluator
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import ai.koog.agents.core.tools.Tool as KoogTool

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

    @Tool
    @LLMDescription("Returns the forecast for a city")
    fun getForecast(city: String): String = error("No forecast for $city")

    @Test
    fun `collectAgentTrace records a tool call that fails`() {
        val collector = KoogTraceCollector()
        val agent = AIAgent(
            promptExecutor = getMockExecutor {
                mockLLMAnswer("I do not know.").asDefaultResponse
                mockLLMToolCall(::getForecast, "Paris") onRequestEquals "Will it rain?"
            },
            llmModel = mockk<LLModel>(relaxed = true),
            toolRegistry = ToolRegistry { tool(::getForecast.asTool()) },
        ) {
            install(EventHandler) { collectAgentTrace(collector) }
        }

        val trace = collector.toAgentTrace(agent.runBlocking("Will it rain?"))

        val call = trace.toolCalls().single()
        assertThat(call.name()).isEqualTo("getForecast")
        assertThat(call.arguments()).isEqualTo(mapOf("city" to "Paris"))
        assertThat(call.metadata()).containsEntry("error", true)
        // The message comes from Koog, and older versions leave out the one of the exception.
        assertThat(call.result()).startsWith("{\"error\":\"")
        val result = ToolErrorEvaluator.builder().build().evaluate(trace.toTestCase("Will it rain?", listOf()))
        assertThat(result.score()).isEqualTo(0.0)
    }

    @Tool
    @LLMDescription("Returns the humidity for a city")
    fun getHumidity(city: String): String = throw ToolException.ValidationFailure("Unknown city $city")

    @Test
    fun `collectAgentTrace records arguments that a tool rejects`() {
        val collector = KoogTraceCollector()
        val agent = AIAgent(
            promptExecutor = getMockExecutor {
                mockLLMAnswer("I do not know.").asDefaultResponse
                mockLLMToolCall(::getHumidity, "Atlantis") onRequestEquals "How humid is it?"
            },
            llmModel = mockk<LLModel>(relaxed = true),
            toolRegistry = ToolRegistry { tool(::getHumidity.asTool()) },
        ) {
            install(EventHandler) { collectAgentTrace(collector) }
        }

        val call = collector.toAgentTrace(agent.runBlocking("How humid is it?")).toolCalls().single()

        assertThat(call.name()).isEqualTo("getHumidity")
        assertThat(call.metadata()).containsEntry("error", true)
    }

    @Tool
    @LLMDescription("Returns the note of a booking")
    fun findNote(booking: String): String? = null.takeIf { booking.isNotEmpty() }

    @Test
    fun `collectAgentTrace records a tool that returns null as a success`() {
        val collector = KoogTraceCollector()
        val agent = AIAgent(
            promptExecutor = getMockExecutor {
                mockLLMAnswer("There is no note.").asDefaultResponse
                mockLLMToolCall(::findNote, "42") onRequestEquals "Is there a note?"
            },
            llmModel = mockk<LLModel>(relaxed = true),
            toolRegistry = ToolRegistry { tool(::findNote.asTool()) },
        ) {
            install(EventHandler) { collectAgentTrace(collector) }
        }

        val trace = collector.toAgentTrace(agent.runBlocking("Is there a note?"))

        assertThat(trace.toolCalls().single().result()).isEqualTo("null")
        val result = ToolErrorEvaluator.builder().build().evaluate(trace.toTestCase("Is there a note?", listOf()))
        assertThat(result.score()).isEqualTo(1.0)
    }

    @Test
    fun `collectAgentTrace marks an agent used as a tool that fails`() {
        // One step is not enough to finish, so the inner agent throws.
        val helper = AIAgentService(
            promptExecutor = getMockExecutor {
                mockLLMAnswer("Hi.").asDefaultResponse
            },
            llmModel = mockk<LLModel>(relaxed = true),
            maxIterations = 1,
        )
            .createAgentTool<String, String>("helper", "Answers questions")

        @Suppress("UNCHECKED_CAST")
        val tool = helper as KoogTool<Any?, Any?>
        val collector = KoogTraceCollector()
        val agent = AIAgent(
            promptExecutor = getMockExecutor {
                mockLLMAnswer("I do not know.").asDefaultResponse
                mockLLMToolCall(tool, agentToolInput("hi")) onRequestEquals "Ask the helper"
            },
            llmModel = mockk<LLModel>(relaxed = true),
            toolRegistry = ToolRegistry { tool(tool) },
        ) {
            install(EventHandler) { collectAgentTrace(collector) }
        }

        val call = collector.toAgentTrace(agent.runBlocking("Ask the helper")).toolCalls().single()

        assertThat(call.result()).contains("\"successful\":false")
        assertThat(call.metadata()).containsEntry("error", true)
    }

    /** Since version 0.7, Koog wraps the input of an agent used as a tool. */
    private fun agentToolInput(input: String): Any = try {
        Class.forName("ai.koog.agents.core.agent.AIAgentTool\$AgentToolInput")
            .getConstructor(Any::class.java)
            .newInstance(input)
    } catch (e: ClassNotFoundException) {
        input
    }

    @Test
    fun `a failed call without a tool name is skipped`() {
        val collector = KoogTraceCollector()

        collector.recordFailure(" ", null, "Tool not found")
        collector.recordFailure(null, null, "Tool not found")

        assertThat(collector.toAgentTrace().toolCalls()).isEmpty()
    }
}
