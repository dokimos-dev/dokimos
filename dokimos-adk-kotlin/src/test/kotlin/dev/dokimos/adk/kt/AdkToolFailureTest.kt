package dev.dokimos.adk.kt

import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.CallbackContext
import com.google.adk.kt.agents.InvocationContext
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.AdkJavaInteropApi
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.annotations.Tool
import com.google.adk.kt.apps.App
import com.google.adk.kt.auth.AuthConfig
import com.google.adk.kt.auth.AuthScheme
import com.google.adk.kt.callbacks.CallbackChoice
import com.google.adk.kt.callbacks.OnToolErrorCallback
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.interop.ReflectiveTools
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.plugins.Plugin
import com.google.adk.kt.plugins.ReflectAndRetryToolPlugin
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.sessions.InMemorySessionService
import com.google.adk.kt.sessions.SessionKey
import com.google.adk.kt.tools.AgentTool
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.RequestInputTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.node
import com.google.adk.kt.workflow.requestInput
import com.google.adk.kt.workflow.workflow
import dev.dokimos.core.EvalTestCase
import dev.dokimos.core.agents.AgentTrace
import dev.dokimos.core.agents.ToolCall
import dev.dokimos.core.evaluators.agents.ToolCallValidityEvaluator
import dev.dokimos.core.evaluators.agents.ToolErrorEvaluator
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.Arguments.arguments
import org.junit.jupiter.params.provider.MethodSource

/** Runs agents with a scripted model and checks which tool calls count as failed or waiting. */
class AdkToolFailureTest {

    @ParameterizedTest
    @MethodSource("responses")
    fun `reads failures from the response`(response: Map<String, Any?>, failed: Boolean) {
        assertThat(AdkSupport.isErrorMap(response)).isEqualTo(failed)
    }

    @ParameterizedTest
    @MethodSource("responses")
    fun `reads failures from the return value of a @Tool function`(value: Map<String, Any?>, failed: Boolean) {
        assertThat(AdkSupport.isErrorMap(mapOf("result" to value))).isEqualTo(failed)
    }

    @OptIn(AdkJavaInteropApi::class)
    @Test
    fun `an object that a @Tool method returns can report a failure`() {
        val run = run(agent(model(call("c1", "search")), ReflectiveTools.fromMethod(ObjectTools(), "search")))

        assertThat(run.onlyCall().result()).isEqualTo("""{"result":{"status":"error"}}""")
        assertThat(run.score()).isEqualTo(0.0)
    }

    @Test
    fun `an exception that the retry plugin answers is a failure`() {
        val tool = tool("search", body = failing)

        val run = run(agent(model(call("c1", "search")), tool), listOf(ReflectAndRetryToolPlugin()))

        assertThat(run.onlyCall().metadata()).containsEntry("error", true)
        assertThat(run.score()).isEqualTo(0.0)
    }

    @Test
    fun `the collector keeps an exception that a callback replaced`() {
        // The second turn uses the same call ID
        val model = ScriptedModel(listOf(call("c1", "search")), listOf(call("c1", "search")))

        val calls = run(recoveringAgent(model, tool("search", body = failing))).collected.toolCalls()

        assertThat(calls).hasSize(2).allSatisfy { call ->
            assertThat(call.result()).isEqualTo("""{"temperature":21}""")
            assertThat(call.metadata())
                .containsEntry("error", true)
                .containsEntry("exceptionType", IllegalStateException::class.java.name)
        }
    }

    @Test
    fun `the collector finds an exception after an approval`() {
        val tool = tool("pay", requiresConfirmation = true, body = failing)

        // The exception ends the run, so the events still show the placeholder
        val lost = run(agent(model(call("c1", "pay")), tool), answer = approval(true))
        assertThat(lost.session.toolCalls().single().metadata()).containsEntry("pending", true)
        assertThat(lost.collected.toolCalls().single().metadata())
            .containsEntry("error", true)
            .doesNotContainKey("pending")

        val recovered = run(recoveringAgent(model(call("c1", "pay")), tool), answer = approval(true))
        assertThat(recovered.collected.toolCalls().single().metadata()).containsEntry("error", true)
    }

    @Test
    fun `a call that waits for an approval is pending`() {
        val run = run(approvalAgent(mapOf("status" to "ok")))

        assertThat(run.onlyCall().name()).isEqualTo("pay")
        assertThat(run.onlyCall().metadata()).containsEntry("pending", true).doesNotContainKey("error")
        assertThat(run.collector.observedToolNames()).containsExactly("pay")
        assertThat(run.score()).isEqualTo(1.0)
    }

    @Test
    fun `an approved call counts with its final response`() {
        val ok = run(approvalAgent(mapOf("status" to "ok")), answer = approval(true))
        assertThat(ok.onlyCall().result()).isEqualTo("""{"status":"ok"}""")
        assertThat(ok.onlyCall().metadata()).containsEntry("error", false).doesNotContainKey("pending")

        val failed = run(approvalAgent(mapOf("status" to "error")), answer = approval(true))
        assertThat(failed.onlyCall().result()).isEqualTo("""{"status":"error"}""")
        assertThat(failed.onlyCall().metadata()).containsEntry("error", true)
    }

    @Test
    fun `a rejected call is a failure`() {
        val run = run(approvalAgent(mapOf("status" to "ok")), answer = approval(false))

        assertThat(run.onlyCall().result()).contains("rejected")
        assertThat(run.onlyCall().metadata()).containsEntry("error", true)
    }

    @Test
    fun `a failure after an approval replaces the placeholder of the tool`() {
        val tool = tool("pay") { context ->
            if (context.toolConfirmation == null) {
                context.requestConfirmation("Pay?")
                mapOf("status" to "waiting")
            } else {
                mapOf("status" to "error")
            }
        }

        val run = run(agent(model(call("c1", "pay")), tool), answer = approval(true))

        assertThat(run.onlyCall().result()).isEqualTo("""{"status":"error"}""")
        assertThat(run.score()).isEqualTo(0.0)
    }

    @OptIn(ExperimentalAuthApi::class)
    @Test
    fun `a call that waits for a sign-in is pending`() {
        val tool = tool("search") { context ->
            context.requestCredential(AuthConfig(AuthScheme.ApiKey("key", AuthScheme.ApiKey.Location.HEADER)))
            mapOf("error" to "Sign in first")
        }

        val run = run(agent(model(call("c1", "search")), tool))

        assertThat(run.onlyCall().name()).isEqualTo("search")
        assertThat(run.onlyCall().metadata()).containsEntry("pending", true).doesNotContainKey("error")
    }

    @Test
    fun `a long-running call is pending until it has a response`() {
        val waiting = run(agent(model(call("c1", "start")), tool("start", isLongRunning = true) { }))
        assertThat(waiting.onlyCall().metadata()).containsEntry("pending", true).doesNotContainKey("error")

        val answered = run(
            agent(model(call("c1", "start")), tool("start", isLongRunning = true) { }),
            answer = { response("c1", "start", mapOf("status" to "error")) },
        )
        assertThat(answered.onlyCall().metadata()).containsEntry("error", true).doesNotContainKey("pending")
    }

    @Test
    fun `a later answer replaces the first response of a long-running call`() {
        val run = run(
            agent(model(call("c1", "start")), tool("start", isLongRunning = true) { mapOf("status" to "started") }),
            answer = { response("c1", "start", mapOf("status" to "error")) },
        )

        assertThat(run.onlyCall().metadata()).containsEntry("error", true)
    }

    @Test
    fun `a response is not given to another call of the same tool`() {
        val tool = tool("start", isLongRunning = true) { context ->
            if (context.functionCallId == "c1") Unit else mapOf("status" to "started")
        }

        val run = run(agent(model(call("c1", "start"), call("c2", "start")), tool))

        for (trace in listOf(run.session, run.collected)) {
            assertThat(trace.toolCalls()).hasSize(2)
            assertThat(trace.toolCalls()[0].metadata()).containsEntry("pending", true)
            assertThat(trace.toolCalls()[1].metadata()).containsEntry("error", false)
        }
    }

    @Test
    fun `a model can use the same call ID again`() {
        val results = ArrayDeque(listOf(mapOf("status" to "error"), mapOf("status" to "ok")))
        val model = ScriptedModel(listOf(call("c1", "search")), listOf(call("c1", "search")))

        val run = run(agent(model, tool("search") { results.removeFirst() }))

        for (trace in listOf(run.session, run.collected)) {
            assertThat(trace.toolCalls().map { it.metadata()["error"] }).containsExactly(true, false)
        }
    }

    @Test
    fun `an unknown tool does not affect a later call with the same ID`() {
        val model = ScriptedModel(listOf(call("c1", "unknown")), listOf(call("c1", "search")))

        val run = run(agent(model, tool("search") { mapOf("status" to "ok") }))

        assertThat(run.collected.toolCalls().map { it.metadata()["error"] }).containsExactly(true, false)
    }

    @Test
    fun `a waiting call does not take the result of another tool with the same ID`() {
        val model = ScriptedModel(listOf(call("c1", "start")), listOf(call("c1", "search")))
        val start = tool("start", isLongRunning = true) { }
        val search = tool("search") { mapOf("status" to "ok") }

        val run = run(agent(model, start, search), answer = { Content.fromText(Role.USER, "Search instead") })

        val calls = run.collected.toolCalls()
        assertThat(calls.map { it.name() }).containsExactly("start", "search")
        assertThat(calls.first().metadata()).containsEntry("pending", true)
        assertThat(calls.last().metadata()).containsEntry("error", false)
    }

    @Test
    fun `parallel branches can use the same call ID`() {
        fun event(branch: String, content: Content) = Event(author = "agent", branch = branch, content = content)
        val call = Content(role = Role.MODEL, parts = listOf(call("c1", "search")))

        val calls = AdkSupport.toToolCalls(
            listOf(
                event("left", call),
                event("right", call),
                event("left", response("c1", "search", mapOf("status" to "error"))),
                event("right", response("c1", "search", mapOf("status" to "ok"))),
            ),
        )

        assertThat(calls.map { it.metadata()["branch"] to it.metadata()["error"] })
            .containsExactly("left" to true, "right" to false)
    }

    @Test
    fun `calls of one event can use the same call ID`() {
        val calls = Content(role = Role.MODEL, parts = listOf(call("c1", "search"), call("c1", "search")))

        val toolCalls = AdkSupport.toToolCalls(
            listOf(
                Event(author = "agent", content = calls),
                Event(author = "agent", content = response("c1", "search", mapOf("status" to "error"))),
                Event(author = "agent", content = response("c1", "search", mapOf("status" to "ok"))),
            ),
        )

        assertThat(toolCalls.map { it.metadata()["error"] }).containsExactly(true, false)
    }

    @Test
    fun `a tool that runs twice for one call is one call`() = runBlocking<Unit> {
        val collector = AdkTraceCollector()
        val tool = tool("search") { }
        val context = mockk<ToolContext>(relaxed = true) {
            every { functionCallId } returns "c1"
            every { actions } returns EventActions()
        }
        val call = Content(role = Role.MODEL, parts = listOf(call("c1", "search")))

        collector.onEvent(mockk(), Event(author = "agent", content = call))
        repeat(2) { collector.afterTool(context, tool, emptyMap(), mapOf("status" to "ok")) }

        assertThat(collector.toolCalls()).hasSize(1)
    }

    @Test
    fun `a model that asks the user makes a tool call, a node that asks does not`() {
        val question = mapOf("message" to "Your name?")
        val tool = run(agent(model(call("c1", "adk_request_input", question)), RequestInputTool()))
        assertThat(tool.onlyCall().metadata()).containsEntry("pending", true)

        val ask = node<Any?, String>("ask") { _, _ -> requestInput("name", "Your name?") }
        val node = run(workflow("workflow") { Start then ask })
        assertThat(node.session.toolCalls()).isEmpty()
        assertThat(node.collected.toolCalls()).isEmpty()
        assertThat(node.collector.observedToolNames()).isEmpty()
    }

    @Test
    fun `a call without a response has no error entry`() {
        val call = AdkSupport.toToolCall(FunctionCall(id = "c1", name = "search"))

        assertThat(call.result()).isNull()
        assertThat(call.metadata()).doesNotContainKey("error")
    }

    @Test
    fun `a call to a tool that does not exist is not valid`() {
        val model = model(call("c1", "search"), call("c2", "missing"))

        val run = run(agent(model, tool("search") { mapOf("status" to "ok") }))

        assertThat(run.collector.observedToolNames()).contains("missing")
        assertThat(run.collector.toolDefinitions().map { it.name() }).containsExactly("search")
        val testCase = run.collected.toTestCase("Go", run.collector.toolDefinitions())
        assertThat(ToolCallValidityEvaluator.builder().build().evaluate(testCase).score()).isEqualTo(0.5)
    }

    @Test
    fun `the collector defines a called tool that only the request shows`() = runBlocking<Unit> {
        // Another plugin can add a tool, and can answer a call before the collector sees the tool
        val request = LlmRequest(model()).appendTools(listOf(tool("search") { "" }, tool("other") { "" }))
        val collector = AdkTraceCollector()

        val context = mockk<CallbackContext> {
            every { agentName } returns "agent"
            every { invocationId } returns "run"
        }
        collector.beforeModel(context, request)
        val content = Content(role = Role.MODEL, parts = listOf(call("c1", "search")))
        val event = Event(author = "agent", content = content)
        collector.onEvent(mockk(), event)

        val definition = collector.toolDefinitions().single()
        assertThat(definition.name()).isEqualTo("search")
        assertThat(definition.description()).isEqualTo("Test tool")

        collector.reset()
        collector.onEvent(mockk(), event)
        assertThat(collector.toolDefinitions().single().description()).isEmpty()
    }

    @Test
    fun `a call from an agent without a local model is valid`() {
        // A remote agent reports its calls, but the collector cannot see its tools
        val definition = run(remoteAgent("remote")).collector.toolDefinitions().single()
        assertThat(definition.name()).isEqualTo("remoteTool")
        assertThat(definition.description()).isEmpty()

        val local = LlmAgent(
            name = "same",
            model = model(call("c1", "same", mapOf("request" to "Go"))),
            tools = listOf(AgentTool(remoteAgent("same"))),
        )
        assertThat(run(local).collector.toolDefinitions().map { it.name() })
            .containsExactlyInAnyOrder("same", "remoteTool")
    }

    private fun remoteAgent(name: String) = object : BaseAgent(name = name) {
        override fun runAsyncImpl(context: InvocationContext): Flow<Event> {
            val content = Content(role = Role.MODEL, parts = listOf(call("c1", "remoteTool")))
            return flowOf(Event(invocationId = context.invocationId, author = name, content = content))
        }
    }

    // ---------------------------------------------------------------------

    enum class Status { ERROR }

    class SearchResult(val status: String)

    class ObjectTools {
        @Tool(description = "Search")
        fun search(): SearchResult = SearchResult("error")
    }

    private class ScriptedModel(vararg val turns: List<Part>) : Model {
        override val name: String = "scripted"
        private var turn = 0

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
            val parts = turns.getOrNull(turn++) ?: listOf(Part(text = "Done."))
            return flowOf(LlmResponse(content = Content(role = Role.MODEL, parts = parts)))
        }
    }

    /** The trace of the session and the trace of the collector for one run. */
    private class Run(val session: AgentTrace, val collected: AgentTrace, val collector: AdkTraceCollector) {

        fun onlyCall(): ToolCall {
            assertThat(session.toolCalls()).hasSize(1)
            assertThat(collected.toolCalls()).hasSize(1)
            val call = session.toolCalls().first()
            // The collector also knows the type of an exception
            assertThat(collected.toolCalls().first().metadata() - "exceptionType").isEqualTo(call.metadata())
            assertThat(collected.toolCalls().first().result()).isEqualTo(call.result())
            return call
        }

        fun score(): Double {
            val testCase = EvalTestCase.builder().actualOutputs(session.toOutputMap()).build()
            return ToolErrorEvaluator.builder().build().evaluate(testCase).score()
        }
    }

    private fun run(root: Node, plugins: List<Plugin> = emptyList(), answer: ((List<Event>) -> Content)? = null): Run =
        runBlocking {
            val collector = AdkTraceCollector()
            val sessions = InMemorySessionService()
            val allPlugins = listOf(collector) + plugins
            val runner = if (root is BaseAgent) {
                InMemoryRunner(agent = root, appName = "test", sessionService = sessions, plugins = allPlugins)
            } else {
                InMemoryRunner(App(appName = "test", rootNode = root, plugins = allPlugins), sessions)
            }
            val events = runner.runAsync("u", "s", newMessage = Content.fromText(Role.USER, "Go")).toList()
            // Some tools throw on purpose, which ends the run
            answer?.let { runCatching { runner.runAsync("u", "s", newMessage = it(events)).toList() } }
            val session = checkNotNull(sessions.getSession(SessionKey("test", "u", "s")))
            Run(session.toAgentTrace(), collector.trace(), collector)
        }

    private fun agent(model: Model, vararg tools: BaseTool) =
        LlmAgent(name = "agent", model = model, tools = tools.toList())

    private val failing: (ToolContext) -> Any = { throw IllegalStateException("No data") }

    /** An agent that replaces the exceptions of the tool with a result. */
    private fun recoveringAgent(model: Model, tool: BaseTool) = LlmAgent(
        name = "agent",
        model = model,
        tools = listOf(tool),
        onToolErrorCallbacks = listOf(
            OnToolErrorCallback { _, _, _, _ -> CallbackChoice.Break(mapOf("temperature" to 21)) },
        ),
    )

    private fun approvalAgent(result: Map<String, Any>) =
        agent(model(call("c1", "pay")), tool("pay", requiresConfirmation = true) { result })

    private fun model(vararg calls: Part) = ScriptedModel(calls.toList())

    private fun tool(
        name: String,
        isLongRunning: Boolean = false,
        requiresConfirmation: Boolean = false,
        body: (ToolContext) -> Any,
    ): BaseTool = object : FunctionTool(
        name = name,
        description = "Test tool",
        isLongRunning = isLongRunning,
        requiresConfirmation = requiresConfirmation,
    ) {
        override fun declaration() = FunctionDeclaration(name = name, description = description)

        override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any = body(context)
    }

    private fun call(id: String, name: String, args: Map<String, Any?> = emptyMap()) =
        Part(functionCall = FunctionCall(id = id, name = name, args = args))

    private fun approval(confirmed: Boolean): (List<Event>) -> Content = { events ->
        val request = events.flatMap { it.functionCalls() }.first { it.name == "adk_request_confirmation" }
        response(checkNotNull(request.id), request.name, mapOf("confirmed" to confirmed))
    }

    private fun response(id: String, name: String, response: Map<String, Any?>) = Content(
        role = Role.USER,
        parts = listOf(Part(functionResponse = FunctionResponse(id = id, name = name, response = response))),
    )

    companion object {
        /** Keep in sync with the table in the test of the same name in dokimos-adk-java. */
        @JvmStatic
        fun responses(): List<Arguments> = listOf(
            arguments(mapOf("error" to "No data"), true),
            arguments(mapOf("error" to mapOf("code" to 404)), true),
            arguments(mapOf("error" to true), true),
            arguments(mapOf("errorMessage" to "No data"), true),
            arguments(mapOf("error_message" to "No data"), true),
            arguments(mapOf("isError" to true, "content" to emptyList<Any>()), true),
            arguments(mapOf("is_error" to true), true),
            arguments(mapOf("status" to "error"), true),
            arguments(mapOf("status" to "ERROR"), true),
            arguments(mapOf("status" to Status.ERROR), true),
            arguments(mapOf("response_type" to "ERROR_HANDLED_BY_REFLECT_AND_RETRY_PLUGIN"), true),
            arguments(emptyMap<String, Any>(), false),
            arguments(mapOf("error" to null), false),
            arguments(mapOf("error" to false), false),
            arguments(mapOf("error" to ""), false),
            arguments(mapOf("error" to 0), false),
            arguments(mapOf("error" to emptyList<Any>()), false),
            arguments(mapOf("error" to emptyMap<String, Any>()), false),
            arguments(mapOf("errorMessage" to ""), false),
            arguments(mapOf("isError" to false, "content" to emptyList<Any>()), false),
            arguments(mapOf("status" to "failed"), false),
            arguments(mapOf("error_code" to "404"), false),
            arguments(mapOf("response_type" to "ERROR"), false),
            arguments(mapOf("result" to "error"), false),
            arguments(mapOf("result" to mapOf("status" to "error"), "id" to 1), false),
        )
    }
}
