package dev.dokimos.adk.kt

import com.fasterxml.jackson.databind.ObjectMapper
import com.google.adk.kt.agents.AgentMode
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
import com.google.adk.kt.workflow.Route
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.asNode
import com.google.adk.kt.workflow.node
import com.google.adk.kt.workflow.workflow
import dev.dokimos.core.Dataset
import dev.dokimos.core.EvalResult
import dev.dokimos.core.EvalTestCase
import dev.dokimos.core.Evaluator
import dev.dokimos.core.Example
import dev.dokimos.core.Experiment
import dev.dokimos.core.ItemResult
import dev.dokimos.core.OutputType
import dev.dokimos.core.PriceTable
import dev.dokimos.core.Reporter
import dev.dokimos.core.RunHandle
import dev.dokimos.core.RunStatus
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
import java.io.IOException
import java.io.UncheckedIOException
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

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `conditional routing records visitedNodes and routes`() {
        val router = node<String, String>("router") { ctx, input ->
            if ("refund" in input) {
                ctx.routes = listOf(Route.Tag("billing"))
            }
            input
        }
        val billing = node<String, String>("billing_handler") { _, s -> "billing:$s" }
        val general = node<String, String>("general_handler") { _, s -> "general:$s" }

        val wf = workflow("routing_wf") {
            Start.then(router).route {
                on("billing") then billing
                otherwise(general)
            }
        }

        val billingTrace = wf.toAgentTrace("I want a refund")
        assertThat(billingTrace.finalResponse()).isEqualTo("billing:I want a refund")
        assertThat(billingTrace.metadata()["visitedNodes"] as List<String>)
            .containsExactly("router", "billing_handler")
        assertThat(billingTrace.metadata()["routes"] as Map<String, List<Any>>)
            .containsEntry("router", listOf("billing"))

        val fallbackTrace = wf.toAgentTrace("Just saying hi")
        assertThat(fallbackTrace.finalResponse()).isEqualTo("general:Just saying hi")
        assertThat(fallbackTrace.metadata()["visitedNodes"] as List<String>)
            .containsExactly("router", "general_handler")
        assertThat(fallbackTrace.metadata()).doesNotContainKey("routes")
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `loop workflow captures repeated node visits in visitedNodes`() {
        val attempts = AtomicInteger(0)
        val worker = node<String, String>("work") { _, input ->
            val n = attempts.incrementAndGet()
            "$input#$n"
        }
        val checker = node<String, String>("check") { ctx, input ->
            ctx.routes = listOf(Route.Flag(attempts.get() >= 2))
            input
        }
        val done = node<String, String>("done") { _, input -> "completed:$input" }

        val loopWf = workflow("loop_wf") {
            Start.then(worker).then(checker).route {
                on(false) then worker
                on(true) then done
            }
        }

        val trace = loopWf.toAgentTrace("job")
        assertThat(trace.finalResponse()).isEqualTo("completed:job#1#2")
        assertThat(trace.metadata()["visitedNodes"] as List<String>)
            .containsExactly("work", "check", "work", "check", "done")
        assertThat(trace.metadata()["routes"] as Map<String, List<Any>>)
            .containsEntry("check", listOf(false, true))
        assertThat(trace.metadata()["nodeOutputs"] as Map<String, Any>)
            .containsEntry("work", "job#1#2")
            .containsEntry("check", "job#1#2")
            .containsEntry("done", "completed:job#1#2")
    }

    enum class TicketSeverity {
        LOW,
        HIGH,
    }

    data class AuditTrail(val reviewer: String, val labels: List<String>)

    data class TriageReport(
        val ticketId: String,
        val severity: TicketSeverity,
        val audit: AuditTrail,
        val attributes: Map<String, Any>,
    )

    @Test
    fun `non-trivial structured output serializes through Reporter and ExperimentResult toJson`() {
        // 1. End-to-end ADK Kotlin Workflow using nested JSON-native maps (as ADK Kotlin requires
        //    either @Serializable or JSON-native port types on FunctionNode).
        val auditStep = node<String, Map<String, Any?>>("audit_step") { _, _ ->
            mapOf("reviewer" to "triage-bot", "labels" to listOf("billing", "vip"))
        }
        val reportStep = node<Map<String, Any?>, Map<String, Any?>>("report_step") { _, audit ->
            mapOf(
                "ticketId" to "INC-42",
                "severity" to TicketSeverity.HIGH.name,
                "audit" to audit,
                "attributes" to mapOf("retries" to 2, "escalated" to true),
            )
        }

        val wf = workflow("triage_report_wf") {
            Start.then(auditStep).then(reportStep)
        }

        val mapper = ObjectMapper()
        val reportedItemsJson = mutableListOf<String>()
        val jsonReporter = object : Reporter {
            override fun startRun(experimentName: String, metadata: Map<String, Any>): RunHandle {
                try {
                    mapper.writeValueAsString(metadata)
                } catch (e: IOException) {
                    throw UncheckedIOException("Failed to serialize run metadata", e)
                }
                return RunHandle("run-1")
            }

            override fun reportItem(handle: RunHandle, result: ItemResult) {
                try {
                    reportedItemsJson.add(mapper.writeValueAsString(result.actualOutputs()))
                } catch (e: IOException) {
                    throw UncheckedIOException("Failed to serialize item actualOutputs", e)
                }
            }

            override fun completeRun(handle: RunHandle, status: RunStatus) {}

            override fun flush() {}

            override fun close() {}
        }

        val hasOutput = object : Evaluator {
            override fun evaluate(testCase: EvalTestCase): EvalResult =
                if (testCase.actualOutputs().containsKey("output")) {
                    EvalResult.success("has_output", 1.0, "output present")
                } else {
                    EvalResult.failure("has_output", 0.0, "output missing")
                }

            override fun name(): String = "has_output"

            override fun threshold(): Double = 1.0
        }

        val dataset = Dataset.builder()
            .name("structured-output-dataset")
            .addExample(Example.of("escalate refund", ""))
            .build()

        val metadataResult = Experiment.builder()
            .name("structured-metadata-exp")
            .dataset(dataset)
            .task { example ->
                val trace = wf.toAgentTrace(example.input())
                trace.toOutputMap() + trace.metadata()
            }
            .evaluator(hasOutput)
            .reporter(jsonReporter)
            .build()
            .run()

        assertThat(reportedItemsJson).hasSize(1)
        val itemJson = mapper.readTree(reportedItemsJson[0])
        assertThat(itemJson.path("output").path("ticketId").asText()).isEqualTo("INC-42")
        assertThat(itemJson.path("output").path("severity").asText()).isEqualTo("HIGH")
        assertThat(itemJson.path("output").path("audit").path("reviewer").asText()).isEqualTo("triage-bot")
        assertThat(itemJson.path("output").path("audit").path("labels").map { it.asText() })
            .containsExactly("billing", "vip")
        assertThat(itemJson.path("output").path("attributes").path("retries").asInt()).isEqualTo(2)
        assertThat(itemJson.path("output").path("attributes").path("escalated").asBoolean()).isTrue()
        assertThat(itemJson.path("nodeOutputs").path("audit_step").path("reviewer").asText())
            .isEqualTo("triage-bot")
        assertThat(itemJson.path("nodeOutputs").path("report_step").path("ticketId").asText())
            .isEqualTo("INC-42")
        assertThat(itemJson.path("visitedNodes").map { it.asText() })
            .containsExactly("audit_step", "report_step")

        val exportedMetadataJson = metadataResult.toJson()
        assertThat(mapper.readTree(exportedMetadataJson)).isNotNull()
        assertThat(exportedMetadataJson).contains("INC-42")

        reportedItemsJson.clear()
        val agentTaskResult = Experiment.builder()
            .name("structured-agent-task-exp")
            .dataset(dataset)
            .task(AdkSupport.agentTask(wf))
            .evaluator(hasOutput)
            .reporter(jsonReporter)
            .build()
            .run()

        assertThat(reportedItemsJson).hasSize(1)
        assertThat(reportedItemsJson[0]).contains("INC-42").contains("triage-bot")
        val exportedAgentTaskJson = agentTaskResult.toJson()
        assertThat(mapper.readTree(exportedAgentTaskJson)).isNotNull()
        assertThat(exportedAgentTaskJson).contains("INC-42").contains("triage-bot")

        // 2. Raw Kotlin data class in Event.output (for custom Node implementations emitting JVM objects).
        val rawReport = TriageReport(
            ticketId = "INC-99",
            severity = TicketSeverity.HIGH,
            audit = AuditTrail("triage-bot", listOf("billing", "vip")),
            attributes = mapOf("retries" to 2, "escalated" to true),
        )
        val rawEvent = Event(
            author = "report_step",
            nodeInfo = NodeInfo(
                path = "custom_wf@1/report_step@1",
                outputFor = listOf("custom_wf@1", "custom_wf@1/report_step@1"),
            ),
            output = rawReport,
        )
        reportedItemsJson.clear()
        val rawTraceResult = Experiment.builder()
            .name("structured-raw-event-exp")
            .dataset(dataset)
            .task {
                val trace = AdkSupport.toAgentTrace(listOf(rawEvent))
                trace.toOutputMap() + trace.metadata()
            }
            .evaluator(hasOutput)
            .reporter(jsonReporter)
            .build()
            .run()

        assertThat(reportedItemsJson).hasSize(1)
        val rawJson = mapper.readTree(reportedItemsJson[0])
        assertThat(rawJson.path("output").path("ticketId").asText()).isEqualTo("INC-99")
        assertThat(rawJson.path("output").path("severity").asText()).isEqualTo("HIGH")
        assertThat(rawJson.path("output").path("audit").path("reviewer").asText()).isEqualTo("triage-bot")
        assertThat(rawJson.path("output").path("audit").path("labels").map { it.asText() })
            .containsExactly("billing", "vip")
        assertThat(rawJson.path("output").path("attributes").path("retries").asInt()).isEqualTo(2)
        assertThat(rawJson.path("output").path("attributes").path("escalated").asBoolean()).isTrue()
        assertThat(rawJson.path("nodeOutputs").path("report_step").path("ticketId").asText())
            .isEqualTo("INC-99")
        val exportedRawJson = rawTraceResult.toJson()
        assertThat(mapper.readTree(exportedRawJson)).isNotNull()
        assertThat(exportedRawJson).contains("INC-99")
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `structured output workflow populates metadata output and nodeOutputs`() {
        val step1 = node<String, String>("classify") { _, _ -> "urgent" }
        val step2 = node<String, Map<String, String>>("summarize") { _, cat ->
            mapOf("category" to cat, "priority" to "high")
        }

        val wf = workflow("structured_wf") {
            Start.then(step1).then(step2)
        }

        val trace = wf.toAgentTrace("help")
        val summary = trace.metadataAs("output", object : OutputType<Map<String, String>>() {})
        assertThat(summary).containsEntry("category", "urgent").containsEntry("priority", "high")
        assertThat(trace.metadata()["nodeOutputs"] as Map<String, Any>)
            .containsEntry("classify", "urgent")
            .containsKey("summarize")
    }

    @Test
    fun `tool call in workflow includes node metadata and supports AgentMode`() {
        val weatherTool = createSimpleTool("lookup_weather", "city") { mapOf("city" to it, "tempC" to 21) }

        val singleTurnAgent = LlmAgent(
            name = "single_turn_weather",
            mode = AgentMode.SINGLE_TURN,
            model = fakeToolCallingModel("lookup_weather", mapOf("city" to "Paris"), "21C in Paris"),
            instruction = Instruction("Look up weather"),
            tools = listOf(weatherTool),
        )

        val taskCall = AtomicInteger(0)
        val taskModel = object : Model {
            override val name: String = "gemini-3.8-flash"

            override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
                val step = taskCall.incrementAndGet()
                if (step == 1) {
                    val finish = FunctionCall(
                        id = "finish-1",
                        name = "finish_task",
                        args = mapOf("result" to "Task done for Paris"),
                    )
                    return flowOf(
                        LlmResponse(
                            content = Content(role = Role.MODEL, parts = listOf(Part(functionCall = finish))),
                        ),
                    )
                }
                return flowOf(LlmResponse(content = Content.fromText(Role.MODEL, "Finished")))
            }
        }
        val taskAgent = LlmAgent(
            name = "task_finisher",
            mode = AgentMode.TASK,
            model = taskModel,
            instruction = Instruction("Finish the task"),
        )

        val wf = workflow("agent_modes_wf") {
            Start.then(singleTurnAgent).then(taskAgent)
        }

        val trace = wf.toAgentTrace("Paris")
        assertThat(trace.toolCalls()).hasSize(2)
        val weatherCall = trace.toolCalls()[0]
        assertThat(weatherCall.name()).isEqualTo("lookup_weather")
        assertThat(weatherCall.metadata())
            .containsEntry("nodeName", "single_turn_weather")
            .containsKey("nodePath")
        assertThat(weatherCall.metadata()["nodePath"].toString()).startsWith("agent_modes_wf@")

        val finishCall = trace.toolCalls()[1]
        assertThat(finishCall.name()).isEqualTo("finish_task")
        assertThat(finishCall.metadata()).containsEntry("nodeName", "task_finisher")
        assertThat(trace.finalResponse()).contains("Task done for Paris")
    }

    @Test
    fun `plain non-workflow agent does not add workflow metadata keys`() {
        val plainAgent = LlmAgent(
            name = "plain_agent",
            model = fakeTextModel("plain reply", promptTokens = 10, outputTokens = 5),
            instruction = Instruction("Answer simply"),
        )

        val trace = plainAgent.toAgentTrace("hi")
        assertThat(trace.finalResponse()).isEqualTo("plain reply")
        assertThat(trace.metadata())
            .doesNotContainKeys("visitedNodes", "routes", "nodeOutputs", "output")
    }
}
