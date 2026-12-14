package dev.dokimos.adk.kt

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.apps.App
import com.google.adk.kt.events.Event
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import com.google.adk.kt.types.UsageMetadata
import com.google.adk.kt.workflow.JoinNode
import com.google.adk.kt.workflow.NodeInfo
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.asNode
import com.google.adk.kt.workflow.node
import com.google.adk.kt.workflow.workflow
import dev.dokimos.core.Example
import dev.dokimos.core.PriceTable
import dev.dokimos.core.agents.ToolCall
import dev.dokimos.core.conversation.ConversationTrajectory
import dev.dokimos.core.conversation.Message
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class AdkWorkflowTest {

    private fun fakeTextModel(replyText: String, promptTokens: Int = 50, outputTokens: Int = 20): Model =
        object : Model {
            override val name: String = "gemini-3.8-flash"

            override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flowOf(
                LlmResponse(
                    content = Content.fromText(Role.MODEL, replyText),
                    usageMetadata = UsageMetadata(
                        promptTokenCount = promptTokens,
                        candidatesTokenCount = outputTokens,
                    ),
                ),
            )
        }

    private fun fakeToolCallingModel(toolName: String, args: Map<String, Any?>, finalText: String): Model {
        val step = AtomicInteger(0)
        return object : Model {
            override val name: String = "gemini-3.8-flash"

            override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
                val current = step.incrementAndGet()
                if (current == 1) {
                    val call = FunctionCall(
                        id = "call-$toolName-$current",
                        name = toolName,
                        args = args,
                    )
                    return flowOf(
                        LlmResponse(
                            content = Content(role = Role.MODEL, parts = listOf(Part(functionCall = call))),
                            usageMetadata = UsageMetadata(promptTokenCount = 20, candidatesTokenCount = 10),
                        ),
                    )
                }
                return flowOf(
                    LlmResponse(
                        content = Content.fromText(Role.MODEL, finalText),
                        usageMetadata = UsageMetadata(promptTokenCount = 30, candidatesTokenCount = 15),
                    ),
                )
            }
        }
    }

    private fun createSimpleTool(
        name: String,
        paramName: String,
        outputBuilder: (String) -> Map<String, Any>,
    ): FunctionTool {
        val declaration = FunctionDeclaration(
            name = name,
            description = "Tool $name",
            parameters = Schema(
                type = Type.OBJECT,
                properties = mapOf(paramName to Schema(type = Type.STRING, description = paramName)),
                required = listOf(paramName),
            ),
        )
        return object : FunctionTool(name = name, description = "Tool $name") {
            override fun declaration(): FunctionDeclaration = declaration

            override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any =
                outputBuilder(args[paramName]?.toString() ?: "")
        }
    }

    @Test
    fun `sequential workflow with terminal FunctionNode captures final output across adapters`() = runTest {
        val drafter = LlmAgent(
            name = "drafter",
            model = fakeTextModel("draft text", promptTokens = 100, outputTokens = 40),
            instruction = Instruction("Draft an answer"),
        )
        val formatter = node<String, String>("formatter") { _, text ->
            "FINAL: ${text.uppercase()}"
        }

        val wf = workflow("draft_and_format") {
            Start.then(drafter).then(formatter)
        }

        val prices = PriceTable { modelId, tokensIn, tokensOut ->
            if (modelId == "gemini-3.8-flash" && tokensIn != null && tokensOut != null) {
                (tokensIn * 0.10 + tokensOut * 0.40) / 1_000_000.0
            } else {
                null
            }
        }

        assertThat(AdkSupport.simpleTask(wf).run(Example.of("hello", "")))
            .containsEntry("output", "FINAL: DRAFT TEXT")
        assertThat(AdkSupport.agentTask(wf).run(Example.of("hello", "")))
            .containsEntry("output", "FINAL: DRAFT TEXT")
        assertThat(AdkSupport.asyncAgentTask(wf).run(Example.of("hello", "")).join().outputs())
            .containsEntry("output", "FINAL: DRAFT TEXT")

        val measured = AdkSupport.measuredAgentTask(wf, priceTable = prices).run(Example.of("hello", ""))
        assertThat(measured.outputs()).containsEntry("output", "FINAL: DRAFT TEXT")
        assertThat(measured.metrics().tokensIn()).isEqualTo(100)
        assertThat(measured.metrics().tokensOut()).isEqualTo(40)
        assertThat(measured.metrics().costUsd()).isCloseTo((100 * 0.10 + 40 * 0.40) / 1_000_000.0, within(1e-9))

        assertThat(wf.toAgentTrace("hello").finalResponse()).isEqualTo("FINAL: DRAFT TEXT")
        assertThat(wf.runTrace("hello").finalResponse()).isEqualTo("FINAL: DRAFT TEXT")
        assertThat(wf.asJudge().generate("hello")).isEqualTo("FINAL: DRAFT TEXT")

        val app = wf.asConversationalApp()
        val reply: Message = app.respond(ConversationTrajectory.builder().userMessage("hello").build())
        assertThat(reply.content()).isEqualTo("FINAL: DRAFT TEXT")
    }

    @Test
    fun `workflow with terminal Map output serializes JSON output`() {
        val summarizer = node<String, Map<String, String>>("summarizer") { _, input ->
            mapOf("status" to "ok", "input" to input)
        }
        val wf = workflow("map_workflow") {
            Start.then(summarizer)
        }

        val trace = wf.toAgentTrace("ping")
        assertThat(trace.finalResponse()).contains("\"status\":\"ok\"").contains("\"input\":\"ping\"")
    }

    @Test
    fun `parallel fan-out workflow matches interleaved tool calls`() {
        val weatherTool = createSimpleTool("lookup_weather", "city") { city ->
            mapOf("city" to city, "tempC" to 21)
        }
        val flightsTool = createSimpleTool("lookup_flights", "destination") { dest ->
            mapOf("destination" to dest, "flight" to "AF123")
        }

        val weatherAgent = LlmAgent(
            name = "weather_branch",
            model = fakeToolCallingModel("lookup_weather", mapOf("city" to "Paris"), "21C"),
            instruction = Instruction("Weather"),
            tools = listOf(weatherTool),
        )
        val flightsAgent = LlmAgent(
            name = "flights_branch",
            model = fakeToolCallingModel("lookup_flights", mapOf("destination" to "Paris"), "AF123"),
            instruction = Instruction("Flights"),
            tools = listOf(flightsTool),
        )

        val join = JoinNode("join_results")
        val combine = node<Map<String, String>, String>("combine") { _, map ->
            "Weather=${map["weather_branch"]};Flights=${map["flights_branch"]}"
        }

        val parallel = workflow("travel_parallel") {
            Start.then(weatherAgent, flightsAgent).joinTo(join).then(combine)
        }

        val trace = parallel.toAgentTrace("Plan Paris")
        assertThat(trace.toolCalls()).hasSize(2)
        assertThat(trace.toolCalls())
            .extracting<String>(ToolCall::name)
            .containsExactlyInAnyOrder("lookup_weather", "lookup_flights")
        assertThat(trace.toolCalls()).allSatisfy { call -> assertThat(call.result()).isNotNull() }
        assertThat(trace.finalResponse()).contains("Weather=21C").contains("Flights=AF123")
    }

    @Test
    fun `toToolCalls matches deterministic interleaved branch events`() {
        val callA = Event(
            author = "branch_a",
            nodeInfo = NodeInfo(path = "wf@1/branch_a@1"),
            content = Content(
                role = Role.MODEL,
                parts = listOf(Part(functionCall = FunctionCall(id = "id-a", name = "tool_a", args = mapOf("x" to 1)))),
            ),
        )
        val callB = Event(
            author = "branch_b",
            nodeInfo = NodeInfo(path = "wf@1/branch_b@1"),
            content = Content(
                role = Role.MODEL,
                parts = listOf(Part(functionCall = FunctionCall(id = "id-b", name = "tool_b", args = mapOf("y" to 2)))),
            ),
        )
        val respA = Event(
            author = "branch_a",
            nodeInfo = NodeInfo(path = "wf@1/branch_a@1"),
            content = Content(
                role = Role.USER,
                parts = listOf(
                    Part(
                        functionResponse = FunctionResponse(
                            id = "id-a",
                            name = "tool_a",
                            response = mapOf(
                                "answer" to "A",
                            ),
                        ),
                    ),
                ),
            ),
        )
        val respB = Event(
            author = "branch_b",
            nodeInfo = NodeInfo(path = "wf@1/branch_b@1"),
            content = Content(
                role = Role.USER,
                parts = listOf(
                    Part(
                        functionResponse = FunctionResponse(
                            id = "id-b",
                            name = "tool_b",
                            response = mapOf(
                                "answer" to "B",
                            ),
                        ),
                    ),
                ),
            ),
        )

        val calls = AdkSupport.toToolCalls(listOf(callA, callB, respA, respB))
        assertThat(calls).hasSize(2)
        assertThat(calls[0].name()).isEqualTo("tool_a")
        assertThat(calls[0].result()).contains("\"answer\":\"A\"")
        assertThat(calls[1].name()).isEqualTo("tool_b")
        assertThat(calls[1].result()).contains("\"answer\":\"B\"")
    }

    @Test
    fun `nested workflows expose tool definitions and modelId for measured tasks`() {
        val weatherTool = createSimpleTool("lookup_weather", "city") { mapOf("city" to it) }
        val flightsTool = createSimpleTool("lookup_flights", "destination") { mapOf("dest" to it) }

        val innerAgent = LlmAgent(
            name = "inner_agent",
            model = fakeTextModel("inner", promptTokens = 50, outputTokens = 20),
            instruction = Instruction("Inner"),
            tools = listOf(weatherTool),
        )
        val innerWorkflow = workflow("inner_wf") {
            Start.then(innerAgent)
        }

        val outerAgent = LlmAgent(
            name = "outer_agent",
            model = fakeTextModel("outer", promptTokens = 60, outputTokens = 30),
            instruction = Instruction("Outer"),
            tools = listOf(flightsTool),
        )
        val outerWorkflow = workflow("outer_wf") {
            Start.then(innerWorkflow).then(outerAgent)
        }

        val definitions = outerWorkflow.toToolDefinitions()
        assertThat(definitions).extracting<String> { it.name() }.containsExactly("lookup_weather", "lookup_flights")

        val prices = PriceTable { modelId, tokensIn, tokensOut ->
            if (modelId == "gemini-3.8-flash" && tokensIn != null && tokensOut != null) {
                (tokensIn + tokensOut) * 0.001
            } else {
                null
            }
        }
        val result = AdkSupport.measuredAgentTask(outerWorkflow, priceTable = prices).run(Example.of("go", ""))
        assertThat(result.metrics().tokensIn()).isEqualTo(110)
        assertThat(result.metrics().tokensOut()).isEqualTo(50)
        assertThat(result.metrics().costUsd()).isCloseTo(0.16, within(1e-9))
    }

    @Test
    fun `attach on App Builder captures workflow trace, tool definitions, ToolNode output, and metrics`() = runTest {
        val weatherTool = createSimpleTool("lookup_weather", "city") { mapOf("city" to it, "tempC" to 21) }
        val badgeTool = createSimpleTool("format_badge", "label") { mapOf("badge" to "[$it]") }

        val weatherAgent = LlmAgent(
            name = "weather_agent",
            model = fakeToolCallingModel("lookup_weather", mapOf("city" to "Paris"), """{"label":"Paris"}"""),
            instruction = Instruction("Weather"),
            tools = listOf(weatherTool),
        )
        val wf = workflow("agent_and_tool_node") {
            Start.then(weatherAgent).then(badgeTool.asNode())
        }

        val appBuilder = App.builder().appName("wf_collector_app").rootNode(wf)
        val collector = AdkSupport.attach(appBuilder)
        val runner = InMemoryRunner(app = appBuilder.build())

        runner.runAsync(
            userId = "user-1",
            sessionId = "session-1",
            newMessage = Content.fromText(Role.USER, "Paris"),
        ).collect()

        assertThat(collector.toolCalls()).hasSize(1)
        assertThat(collector.toolCalls()[0].name()).isEqualTo("lookup_weather")
        assertThat(collector.toolCalls()[0].result()).contains("\"city\":\"Paris\"")

        assertThat(collector.toolDefinitions()).extracting<String> { it.name() }.containsExactly("lookup_weather")
        assertThat(collector.trace().finalResponse()).contains("[Paris]")

        val prices = PriceTable { modelId, tokensIn, tokensOut ->
            if (modelId == "gemini-3.8-flash" && tokensIn != null && tokensOut != null) {
                (tokensIn + tokensOut) * 0.001
            } else {
                null
            }
        }
        val metrics = collector.callMetrics(priceTable = prices)
        assertThat(metrics).isNotNull()
        assertThat(metrics!!.tokensIn()).isEqualTo(50)
        assertThat(metrics.tokensOut()).isEqualTo(25)
        assertThat(metrics.costUsd()).isCloseTo(0.075, within(1e-9))
    }
}
