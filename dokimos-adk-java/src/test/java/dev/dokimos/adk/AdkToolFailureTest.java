package dev.dokimos.adk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.InvocationContext;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.apps.App;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.plugins.Plugin;
import com.google.adk.plugins.ReflectAndRetryToolPlugin;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.InMemorySessionService;
import com.google.adk.tools.AgentTool;
import com.google.adk.tools.Annotations.Schema;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.FunctionTool;
import com.google.adk.tools.LongRunningFunctionTool;
import com.google.adk.tools.ToolContext;
import com.google.adk.tools.mcp.CallToolResultMapper;
import com.google.adk.tools.mcp.McpSessionManager;
import com.google.adk.tools.mcp.McpToolset;
import com.google.adk.workflow.FunctionNodes;
import com.google.adk.workflow.Node;
import com.google.adk.workflow.Workflow;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.evaluators.agents.ToolCallValidityEvaluator;
import dev.dokimos.core.evaluators.agents.ToolErrorEvaluator;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import io.reactivex.rxjava3.core.Flowable;
import io.reactivex.rxjava3.core.Single;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Runs agents with a scripted model and checks which tool calls count as failed or waiting. */
class AdkToolFailureTest {

    private enum Status {
        ERROR
    }

    /** Keep in sync with the table in the test of the same name in dokimos-adk-kotlin. */
    static Stream<Arguments> responses() {
        return Stream.of(
                arguments(Map.of("error", "No data"), true),
                arguments(Map.of("error", Map.of("code", 404)), true),
                arguments(Map.of("error", true), true),
                arguments(Map.of("errorMessage", "No data"), true),
                arguments(Map.of("error_message", "No data"), true),
                arguments(Map.of("isError", true, "content", List.of()), true),
                arguments(Map.of("is_error", true), true),
                arguments(Map.of("status", "error"), true),
                arguments(Map.of("status", "ERROR"), true),
                arguments(Map.of("status", Status.ERROR), true),
                arguments(Map.of("response_type", "ERROR_HANDLED_BY_REFLECT_AND_RETRY_PLUGIN"), true),
                arguments(Map.of(), false),
                arguments(Collections.singletonMap("error", null), false),
                arguments(Map.of("error", false), false),
                arguments(Map.of("error", ""), false),
                arguments(Map.of("error", 0), false),
                arguments(Map.of("error", List.of()), false),
                arguments(Map.of("error", Map.of()), false),
                arguments(Map.of("errorMessage", ""), false),
                arguments(Map.of("isError", false, "content", List.of()), false),
                arguments(Map.of("status", "failed"), false),
                arguments(Map.of("error_code", "404"), false),
                arguments(Map.of("response_type", "ERROR"), false),
                arguments(Map.of("result", "error"), false),
                arguments(Map.of("result", Map.of("status", "error"), "id", 1), false));
    }

    @ParameterizedTest
    @MethodSource("responses")
    void readsFailuresFromTheResponse(Map<String, Object> response, boolean failed) {
        assertThat(AdkSupport.isErrorMap(response)).isEqualTo(failed);
    }

    @Test
    void anMcpToolThatReturnsTheFullResultCanFail() {
        McpSyncClient client = mock(McpSyncClient.class);
        when(client.listTools())
                .thenReturn(new McpSchema.ListToolsResult(
                        List.of(McpSchema.Tool.builder("search", Map.of("type", "object"))
                                .build()),
                        null));
        when(client.callTool(any()))
                .thenReturn(McpSchema.CallToolResult.builder()
                        .addTextContent("No data")
                        .isError(true)
                        .build());
        McpSessionManager sessions = mock(McpSessionManager.class);
        when(sessions.createSession()).thenReturn(client);
        McpToolset toolset = McpToolset.builder()
                .mcpSessionManager(sessions)
                .callToolResultMapper(CallToolResultMapper.fullResult())
                .build();

        Run run = run(agent(model(call("c1", "search")), toolset));

        assertThat(run.onlyCall().metadata()).containsEntry("error", true);
        assertThat(run.score()).isEqualTo(0.0);
    }

    @Test
    void anExceptionThatTheRetryPluginAnswersIsAFailure() {
        Run run = run(
                agent(model(call("c1", "throwing")), FunctionTool.create(Tools.class, "throwing")),
                List.of(ReflectAndRetryToolPlugin.builder().build()));

        assertThat(run.onlyCall().metadata()).containsEntry("error", true);
        assertThat(run.score()).isEqualTo(0.0);
    }

    @Test
    void theCollectorKeepsAnExceptionThatACallbackReplaced() {
        // The second turn uses the same call ID
        LlmAgent agent = recoveringAgent(
                FunctionTool.create(Tools.class, "throwing"), call("c1", "throwing"), call("c1", "throwing"));

        List<ToolCall> calls = run(agent).collected.toolCalls();

        assertThat(calls).hasSize(2).allSatisfy(call -> {
            assertThat(call.result()).isEqualTo("{\"temperature\":21}");
            assertThat(call.metadata())
                    .containsEntry("error", true)
                    .containsEntry("exceptionType", IllegalStateException.class.getName());
        });
    }

    @Test
    void aCallThatWaitsForAnApprovalIsPending() {
        Run run = run(approvalAgent("statusOk"));

        assertThat(run.onlyCall().name()).isEqualTo("statusOk");
        assertThat(run.onlyCall().metadata()).containsEntry("pending", true).doesNotContainKey("error");
        assertThat(run.collector.observedToolNames()).containsExactly("statusOk");
        assertThat(run.score()).isEqualTo(1.0);
    }

    @Test
    void anApprovedCallCountsWithItsFinalResponse() {
        Run ok = run(approvalAgent("statusOk"), List.of(), approval(true));
        assertThat(ok.onlyCall().result()).isEqualTo("{\"status\":\"ok\"}");
        assertThat(ok.onlyCall().metadata()).containsEntry("error", false).doesNotContainKey("pending");

        Run failed = run(approvalAgent("statusError"), List.of(), approval(true));
        assertThat(failed.onlyCall().result()).isEqualTo("{\"status\":\"error\"}");
        assertThat(failed.onlyCall().metadata()).containsEntry("error", true);
    }

    @Test
    void aRejectedCallIsAFailure() {
        Run run = run(approvalAgent("statusOk"), List.of(), approval(false));

        assertThat(run.onlyCall().result()).contains("rejected");
        assertThat(run.onlyCall().metadata()).containsEntry("error", true);
    }

    @Test
    void aFailureAfterAnApprovalReplacesThePlaceholderOfTheTool() {
        Run run = run(
                agent(model(call("c1", "pay")), FunctionTool.create(Tools.class, "pay")), List.of(), approval(true));

        assertThat(run.onlyCall().result()).isEqualTo("{\"status\":\"error\"}");
        assertThat(run.score()).isEqualTo(0.0);
    }

    @Test
    void theCollectorFindsAnExceptionAfterAnApproval() {
        FunctionTool tool = FunctionTool.create(Tools.class, "throwing", true);

        // ADK only logs the exception, so the events still show the placeholder
        Run lost = run(agent(model(call("c1", "throwing")), tool), List.of(), approval(true));
        assertThat(lost.session.toolCalls().get(0).metadata()).containsEntry("pending", true);
        assertThat(lost.collected.toolCalls()).hasSize(1);
        assertThat(lost.collected.toolCalls().get(0).metadata())
                .containsEntry("error", true)
                .doesNotContainKey("pending");

        Run recovered = run(recoveringAgent(tool, call("c1", "throwing")), List.of(), approval(true));
        assertThat(recovered.collected.toolCalls()).hasSize(1);
        assertThat(recovered.collected.toolCalls().get(0).metadata()).containsEntry("error", true);
    }

    @Test
    void aLongRunningCallIsPendingUntilItHasAResponse() {
        LlmAgent agent = agent(model(call("c1", "start")), LongRunningFunctionTool.create(Tools.class, "start"));

        Run waiting = run(agent);
        assertThat(waiting.onlyCall().metadata()).containsEntry("pending", true).doesNotContainKey("error");

        Run answered = run(
                agent(model(call("c1", "start")), LongRunningFunctionTool.create(Tools.class, "start")),
                List.of(),
                events -> response("c1", "start", Map.of("status", "error")));
        assertThat(answered.onlyCall().metadata()).containsEntry("error", true).doesNotContainKey("pending");
    }

    @Test
    void aLaterAnswerReplacesTheFirstResponseOfALongRunningCall() {
        Run run = run(
                agent(model(call("c1", "statusOk")), LongRunningFunctionTool.create(Tools.class, "statusOk")),
                List.of(),
                events -> response("c1", "statusOk", Map.of("status", "error")));

        assertThat(run.onlyCall().metadata()).containsEntry("error", true);
    }

    @Test
    void aResponseIsNotGivenToAnotherCallOfTheSameTool() {
        Run run = run(agent(
                model(call("c1", "startJob", Map.of("wait", true)), call("c2", "startJob", Map.of("wait", false))),
                LongRunningFunctionTool.create(Tools.class, "startJob")));

        for (AgentTrace trace : List.of(run.session, run.collected)) {
            assertThat(trace.toolCalls()).hasSize(2);
            assertThat(trace.toolCalls().get(0).metadata()).containsEntry("pending", true);
            assertThat(trace.toolCalls().get(1).metadata()).containsEntry("error", false);
            assertThat(trace.toolCalls().get(1).result()).isEqualTo("{\"status\":\"started\"}");
        }
    }

    @Test
    void aModelCanUseTheSameCallIdAgain() {
        ScriptedModel model = new ScriptedModel(
                List.of(List.of(call("c1", "unknown"), call("c2", "statusOk")), List.of(call("c1", "statusOk"))));

        Run run = run(agent(model, FunctionTool.create(Tools.class, "statusOk")));

        for (AgentTrace trace : List.of(run.session, run.collected)) {
            assertThat(trace.toolCalls()).hasSize(3);
            assertThat(trace.toolCalls().get(0).result()).isNull();
            assertThat(trace.toolCalls().get(2).result()).isEqualTo("{\"status\":\"ok\"}");
        }
    }

    @Test
    void parallelBranchesCanUseTheSameCallId() {
        List<ToolCall> calls = AdkSupport.toToolCalls(List.of(
                event("left", call("c1", "search")),
                event("right", call("c1", "search")),
                event("left", response("c1", "search", Map.of("status", "error"))),
                event("right", response("c1", "search", Map.of("status", "ok")))));

        assertThat(calls)
                .extracting(call -> call.metadata().get("branch"), call -> call.metadata()
                        .get("error"))
                .containsExactly(tuple("left", true), tuple("right", false));
    }

    @Test
    void callsOfOneEventCanUseTheSameCallId() {
        Event calls = event("main", call("c1", "search")).toBuilder()
                .content(Content.builder()
                        .role("model")
                        .parts(List.of(call("c1", "search"), call("c1", "search")))
                        .build())
                .build();

        List<ToolCall> toolCalls = AdkSupport.toToolCalls(List.of(
                calls,
                event("main", response("c1", "search", Map.of("status", "error"))),
                event("main", response("c1", "search", Map.of("status", "ok")))));

        assertThat(toolCalls).extracting(call -> call.metadata().get("error")).containsExactly(true, false);
    }

    @Test
    void aToolThatRunsTwiceForOneCallIsOneCall() {
        AdkTraceCollector collector = new AdkTraceCollector();
        BaseTool tool = FunctionTool.create(Tools.class, "statusOk");
        ToolContext context = mock(ToolContext.class);
        when(context.functionCallId()).thenReturn(Optional.of("c1"));
        when(context.eventActions()).thenReturn(new EventActions());

        collector.onEventCallback(null, event("main", call("c1", "statusOk")));
        collector.afterToolCallback(tool, Map.of(), context, Map.of("status", "ok"));
        collector.afterToolCallback(tool, Map.of(), context, Map.of("status", "ok"));

        assertThat(collector.toolCalls()).hasSize(1);
    }

    @Test
    void aNodeThatAsksTheUserIsNotAToolCall() {
        Workflow workflow = Workflow.builder()
                .name("workflow")
                .edges(edges -> edges.fromStart()
                        .then(FunctionNodes.of(
                                "ask",
                                String.class,
                                String.class,
                                (context, input) -> FunctionNodes.<String>requestInput("name", "Your name?"))))
                .build();

        Run run = run(workflow);

        assertThat(run.session.toolCalls()).isEmpty();
        assertThat(run.collected.toolCalls()).isEmpty();
        assertThat(run.collector.toolDefinitions()).isEmpty();
    }

    @Test
    void aCallToAToolThatDoesNotExistIsNotValid() {
        FunctionTool tool = FunctionTool.create(Tools.class, "statusOk");

        Run run = run(agent(model(call("c1", "statusOk"), call("c2", "missing")), tool));

        assertThat(run.collector.toolDefinitions()).extracting("name").containsExactly("statusOk");
        EvalTestCase testCase = run.collected.toTestCase("Go", run.collector.toolDefinitions());
        assertThat(ToolCallValidityEvaluator.builder()
                        .build()
                        .evaluate(testCase)
                        .score())
                .isEqualTo(0.5);
    }

    @Test
    void theCollectorDefinesACalledToolThatOnlyTheRequestShows() {
        // Another plugin can add a tool, and can answer a call before the collector sees the tool
        FunctionTool called = FunctionTool.create(Tools.class, "statusOk");
        FunctionTool notCalled = FunctionTool.create(Tools.class, "statusError");
        AdkTraceCollector collector = new AdkTraceCollector();

        collector.beforeModelCallback(
                null, LlmRequest.builder().tools(Map.of("statusOk", called, "statusError", notCalled)));
        collector.onEventCallback(null, event("main", call("c1", "statusOk")));

        assertThat(collector.toolDefinitions())
                .extracting("name", "description")
                .containsExactly(tuple("statusOk", "Returns an ok status"));

        collector.reset();
        collector.onEventCallback(null, event("main", call("c1", "statusOk")));
        assertThat(collector.toolDefinitions()).extracting("description").containsExactly("");
    }

    @Test
    void aCallFromAnAgentWithoutALocalModelIsValid() {
        // A remote agent reports its calls, but the collector cannot see its tools
        BaseAgent remote = remoteAgent("remote");

        assertThat(run(remote).collector.toolDefinitions())
                .extracting("name", "description")
                .containsExactly(tuple("remoteTool", ""));

        LlmAgent local = LlmAgent.builder()
                .name("same")
                .model(model(call("c1", "same", Map.of("request", "Go"))))
                .tools(AgentTool.create(remoteAgent("same"), false, true))
                .build();
        assertThat(run(local).collector.toolDefinitions())
                .extracting("name")
                .containsExactlyInAnyOrder("same", "remoteTool");
    }

    private static BaseAgent remoteAgent(String name) {
        return new BaseAgent(name, "", List.of(), List.of(), List.of()) {
            @Override
            protected Flowable<Event> runAsyncImpl(InvocationContext context) {
                return Flowable.just(Event.builder()
                        .id(Event.generateEventId())
                        .invocationId(context.invocationId())
                        .author(name())
                        .content(Content.builder()
                                .role("model")
                                .parts(call("c1", "remoteTool"))
                                .build())
                        .build());
            }

            @Override
            protected Flowable<Event> runLiveImpl(InvocationContext context) {
                return runAsyncImpl(context);
            }
        };
    }

    // -------------------------------------------------------------------------

    public static class Tools {
        @Schema(description = "Returns an ok status")
        public static Map<String, Object> statusOk() {
            return Map.of("status", "ok");
        }

        @Schema(description = "Returns an error status")
        public static Map<String, Object> statusError() {
            return Map.of("status", "error");
        }

        @Schema(description = "Throws")
        public static Single<Map<String, Object>> throwing() {
            return Single.error(new IllegalStateException("No data"));
        }

        @Schema(description = "Asks for an approval, then fails")
        public static Map<String, Object> pay(@Schema(name = "toolContext") ToolContext toolContext) {
            if (toolContext.toolConfirmation().isEmpty()) {
                toolContext.requestConfirmation("Pay?");
                return Map.of("status", "waiting");
            }
            return Map.of("status", "error");
        }

        @Schema(description = "Starts a job without a result")
        public static void start() {}

        @Schema(description = "Starts a job")
        public static Map<String, Object> startJob(@Schema(name = "wait") boolean wait) {
            return wait ? null : Map.of("status", "started");
        }
    }

    private static final class ScriptedModel extends BaseLlm {
        private final List<List<Part>> turns;
        private int turn;

        ScriptedModel(List<List<Part>> turns) {
            super("scripted");
            this.turns = turns;
        }

        @Override
        public Flowable<LlmResponse> generateContent(LlmRequest request, boolean stream) {
            List<Part> parts = turn < turns.size() ? turns.get(turn) : List.of(Part.fromText("Done."));
            turn++;
            return Flowable.just(LlmResponse.builder()
                    .content(Content.builder().role("model").parts(parts).build())
                    .build());
        }

        @Override
        public BaseLlmConnection connect(LlmRequest request) {
            throw new UnsupportedOperationException();
        }
    }

    /** The trace of the session and the trace of the collector for one run. */
    private record Run(AgentTrace session, AgentTrace collected, AdkTraceCollector collector) {

        ToolCall onlyCall() {
            assertThat(session.toolCalls()).hasSize(1);
            assertThat(collected.toolCalls()).hasSize(1);
            ToolCall call = session.toolCalls().get(0);
            // The collector also knows the type of an exception
            Map<String, Object> metadata =
                    new HashMap<>(collected.toolCalls().get(0).metadata());
            metadata.remove("exceptionType");
            assertThat(metadata).isEqualTo(call.metadata());
            assertThat(collected.toolCalls().get(0).result()).isEqualTo(call.result());
            return call;
        }

        double score() {
            EvalTestCase testCase =
                    EvalTestCase.builder().actualOutputs(session.toOutputMap()).build();
            return ToolErrorEvaluator.builder().build().evaluate(testCase).score();
        }
    }

    private interface Answer {
        Content to(List<Event> events);
    }

    private static Run run(Node root) {
        return run(root, List.of());
    }

    private static Run run(Node root, List<Plugin> plugins, Answer... answers) {
        AdkTraceCollector collector = new AdkTraceCollector();
        List<Plugin> allPlugins = new ArrayList<>(plugins);
        allPlugins.add(0, collector);
        InMemorySessionService sessions = new InMemorySessionService();
        Runner.Builder builder = Runner.builder().sessionService(sessions);
        if (root instanceof BaseAgent agent) {
            builder.agent(agent).appName("test").plugins(allPlugins);
        } else {
            builder.app(App.builder()
                    .name("test")
                    .rootNode(root)
                    .plugins(allPlugins)
                    .build());
        }
        Runner runner = builder.build();
        RunConfig config = RunConfig.builder().autoCreateSession(true).build();

        List<Event> events = new ArrayList<>(runner.runAsync("u", "s", Content.fromParts(Part.fromText("Go")), config)
                .toList()
                .blockingGet());
        for (Answer answer : answers) {
            events.addAll(runner.runAsync("u", "s", answer.to(events), config)
                    .toList()
                    .blockingGet());
        }
        AgentTrace session = AdkSupport.toAgentTrace(
                sessions.getSession("test", "u", "s", Optional.empty()).blockingGet());
        return new Run(session, collector.trace(), collector);
    }

    private static LlmAgent agent(BaseLlm model, Object... tools) {
        return LlmAgent.builder().name("agent").model(model).tools(tools).build();
    }

    /** An agent that calls the tool once per turn and replaces its exceptions with a result. */
    private static LlmAgent recoveringAgent(BaseTool tool, Part... calls) {
        ScriptedModel model = new ScriptedModel(Stream.of(calls).map(List::of).toList());
        return LlmAgent.builder()
                .name("agent")
                .model(model)
                .tools(tool)
                .onToolErrorCallbackSync(
                        (context, failed, args, toolContext, error) -> Optional.of(Map.of("temperature", 21)))
                .build();
    }

    private static Event event(String branch, Part part) {
        return event(branch, Content.builder().role("model").parts(part).build());
    }

    private static Event event(String branch, Content content) {
        return Event.builder().author("agent").branch(branch).content(content).build();
    }

    private static LlmAgent approvalAgent(String tool) {
        return agent(model(call("c1", tool)), FunctionTool.create(Tools.class, tool, true));
    }

    private static ScriptedModel model(Part... calls) {
        return new ScriptedModel(List.of(List.of(calls)));
    }

    private static Part call(String id, String name) {
        return call(id, name, Map.of());
    }

    private static Part call(String id, String name, Map<String, Object> args) {
        return Part.builder()
                .functionCall(
                        FunctionCall.builder().id(id).name(name).args(args).build())
                .build();
    }

    private static Answer approval(boolean confirmed) {
        return events -> events.stream()
                .flatMap(event -> event.functionCalls().stream())
                .filter(call -> call.name().orElse("").equals("adk_request_confirmation"))
                .map(call ->
                        response(call.id().orElseThrow(), "adk_request_confirmation", Map.of("confirmed", confirmed)))
                .findFirst()
                .orElseThrow();
    }

    private static Content response(String id, String name, Map<String, Object> response) {
        return Content.builder()
                .role("user")
                .parts(Part.builder()
                        .functionResponse(FunctionResponse.builder()
                                .id(id)
                                .name(name)
                                .response(response)
                                .build())
                        .build())
                .build();
    }
}
