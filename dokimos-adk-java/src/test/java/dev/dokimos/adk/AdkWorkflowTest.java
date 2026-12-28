package dev.dokimos.adk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.agents.AgentMode;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.apps.App;
import com.google.adk.events.Event;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.runner.Runner;
import com.google.adk.tools.Annotations.Schema;
import com.google.adk.tools.FunctionTool;
import com.google.adk.workflow.FunctionNode;
import com.google.adk.workflow.FunctionNodes;
import com.google.adk.workflow.JoinNode;
import com.google.adk.workflow.NodeInfo;
import com.google.adk.workflow.Route;
import com.google.adk.workflow.ToolNodes;
import com.google.adk.workflow.Workflow;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import dev.dokimos.core.CallMetrics;
import dev.dokimos.core.Dataset;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.Evaluator;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.JudgeLM;
import dev.dokimos.core.MeasuredTask;
import dev.dokimos.core.PriceTable;
import dev.dokimos.core.Reporter;
import dev.dokimos.core.RunHandle;
import dev.dokimos.core.RunStatus;
import dev.dokimos.core.TaskResult;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import dev.dokimos.core.conversation.ConversationTrajectory;
import dev.dokimos.core.conversation.ConversationalApplication;
import dev.dokimos.core.conversation.Message;
import io.reactivex.rxjava3.core.Flowable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class AdkWorkflowTest {

    public static class WorkflowTools {
        @Schema(name = "lookup_weather", description = "Look up weather for a city")
        public static Map<String, Object> lookupWeather(@Schema(name = "city", description = "City name") String city) {
            return Map.of("city", city, "tempC", 21);
        }

        @Schema(name = "lookup_flights", description = "Look up flights to a city")
        public static Map<String, Object> lookupFlights(
                @Schema(name = "destination", description = "Destination city") String destination) {
            return Map.of("destination", destination, "flights", List.of("AF123"));
        }

        @Schema(name = "format_badge", description = "Format a label badge")
        public static Map<String, Object> formatBadge(
                @Schema(name = "label", description = "Badge label") String label) {
            return Map.of("badge", "[" + label + "]");
        }
    }

    private static BaseLlm fakeTextLlm(String replyText, int promptTokens, int outputTokens) {
        return new BaseLlm("gemini-3.8-flash") {
            @Override
            public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
                return Flowable.just(LlmResponse.builder()
                        .content(Content.builder()
                                .role("model")
                                .parts(Part.fromText(replyText))
                                .build())
                        .usageMetadata(GenerateContentResponseUsageMetadata.builder()
                                .promptTokenCount(promptTokens)
                                .candidatesTokenCount(outputTokens)
                                .build())
                        .build());
            }

            @Override
            public BaseLlmConnection connect(LlmRequest llmRequest) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static BaseLlm fakeToolCallingLlm(String toolName, Map<String, Object> args, String finalText) {
        AtomicInteger step = new AtomicInteger(0);
        return new BaseLlm("gemini-3.8-flash") {
            @Override
            public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
                int current = step.incrementAndGet();
                if (current == 1) {
                    Part callPart = Part.builder()
                            .functionCall(FunctionCall.builder()
                                    .id("call-" + toolName + "-" + current)
                                    .name(toolName)
                                    .args(args)
                                    .build())
                            .build();
                    return Flowable.just(LlmResponse.builder()
                            .content(Content.builder()
                                    .role("model")
                                    .parts(callPart)
                                    .build())
                            .usageMetadata(GenerateContentResponseUsageMetadata.builder()
                                    .promptTokenCount(20)
                                    .candidatesTokenCount(10)
                                    .build())
                            .build());
                }
                return Flowable.just(LlmResponse.builder()
                        .content(Content.builder()
                                .role("model")
                                .parts(Part.fromText(finalText))
                                .build())
                        .usageMetadata(GenerateContentResponseUsageMetadata.builder()
                                .promptTokenCount(30)
                                .candidatesTokenCount(15)
                                .build())
                        .build());
            }

            @Override
            public BaseLlmConnection connect(LlmRequest llmRequest) {
                throw new UnsupportedOperationException();
            }
        };
    }

    @Test
    void sequentialWorkflowWithTerminalFunctionNodeCapturesFinalOutputAcrossAllAdapters() {
        LlmAgent drafter = LlmAgent.builder()
                .name("drafter")
                .model(fakeTextLlm("draft text", 100, 40))
                .instruction("Draft an answer")
                .build();
        FunctionNode<String, String> formatter = FunctionNodes.of(
                "formatter", String.class, String.class, (ctx, text) -> "FINAL: " + text.toUpperCase());

        Workflow workflow = Workflow.builder()
                .name("draft_and_format")
                .edges(g -> g.fromStart().chain(drafter, formatter))
                .build();

        PriceTable prices =
                (model, in, out) -> "gemini-3.8-flash".equals(model) ? (in * 0.10 + out * 0.40) / 1_000_000.0 : null;

        assertThat(AdkSupport.simpleTask(workflow).run(Example.of("hello", "")))
                .containsEntry("output", "FINAL: DRAFT TEXT");
        assertThat(AdkSupport.agentTask(workflow).run(Example.of("hello", "")))
                .containsEntry("output", "FINAL: DRAFT TEXT");
        assertThat(AdkSupport.asyncAgentTask(workflow)
                        .run(Example.of("hello", ""))
                        .join()
                        .outputs())
                .containsEntry("output", "FINAL: DRAFT TEXT");

        TaskResult measured =
                AdkSupport.measuredAgentTask(workflow, null, prices).run(Example.of("hello", ""));
        assertThat(measured.outputs()).containsEntry("output", "FINAL: DRAFT TEXT");
        assertThat(measured.metrics().tokensIn()).isEqualTo(100);
        assertThat(measured.metrics().tokensOut()).isEqualTo(40);
        assertThat(measured.metrics().costUsd()).isCloseTo((100 * 0.10 + 40 * 0.40) / 1_000_000.0, within(1e-9));

        AgentTrace trace = AdkSupport.toAgentTrace(workflow, "hello");
        assertThat(trace.finalResponse()).isEqualTo("FINAL: DRAFT TEXT");

        JudgeLM judge = AdkSupport.asJudge(workflow);
        assertThat(judge.generate("hello")).isEqualTo("FINAL: DRAFT TEXT");

        ConversationalApplication app = AdkSupport.asConversationalApp(workflow);
        Message reply = app.respond(
                ConversationTrajectory.builder().userMessage("hello").build());
        assertThat(reply.content()).isEqualTo("FINAL: DRAFT TEXT");
    }

    @Test
    void workflowWithTerminalMapOutputSerializesJsonOutput() {
        FunctionNode<String, Map<String, Object>> summarizer = FunctionNodes.of(
                "summarizer",
                new TypeReference<String>() {},
                new TypeReference<Map<String, Object>>() {},
                (ctx, input) -> Map.of("status", "ok", "input", input));

        Workflow workflow = Workflow.builder()
                .name("map_workflow")
                .edges(g -> g.fromStart().then(summarizer))
                .build();

        AgentTrace trace = AdkSupport.toAgentTrace(workflow, "ping");
        assertThat(trace.finalResponse()).contains("\"status\":\"ok\"").contains("\"input\":\"ping\"");
    }

    @Test
    void parallelFanOutWorkflowMatchesInterleavedToolCalls() {
        FunctionTool weatherTool = FunctionTool.create(WorkflowTools.class, "lookupWeather");
        FunctionTool flightsTool = FunctionTool.create(WorkflowTools.class, "lookupFlights");

        LlmAgent weatherAgent = LlmAgent.builder()
                .name("weather_branch")
                .model(fakeToolCallingLlm("lookup_weather", Map.of("city", "Paris"), "21C"))
                .instruction("Check weather")
                .tools(weatherTool)
                .build();

        LlmAgent flightsAgent = LlmAgent.builder()
                .name("flights_branch")
                .model(fakeToolCallingLlm("lookup_flights", Map.of("destination", "Paris"), "AF123"))
                .instruction("Check flights")
                .tools(flightsTool)
                .build();

        JoinNode join = JoinNode.create("join_results");
        FunctionNode<Map<String, Object>, String> combine = FunctionNodes.of(
                "combine",
                new TypeReference<Map<String, Object>>() {},
                new TypeReference<String>() {},
                (ctx, map) -> "Weather=" + map.get("weather_branch") + ";Flights=" + map.get("flights_branch"));

        Workflow parallel = Workflow.builder()
                .name("travel_parallel")
                .edges(g -> g.fromStart()
                        .then(weatherAgent, flightsAgent)
                        .joinTo(join)
                        .then(combine))
                .build();

        AgentTrace trace = AdkSupport.toAgentTrace(parallel, "Plan Paris");
        assertThat(trace.toolCalls()).hasSize(2);
        assertThat(trace.toolCalls())
                .extracting(ToolCall::name)
                .containsExactlyInAnyOrder("lookup_weather", "lookup_flights");
        assertThat(trace.toolCalls())
                .allSatisfy(call -> assertThat(call.result()).isNotNull());
        assertThat(trace.finalResponse()).contains("Weather=21C").contains("Flights=AF123");
    }

    @Test
    void toToolCallsMatchesDeterministicInterleavedBranchEvents() {
        Event callA = Event.builder()
                .author("branch_a")
                .nodeInfo(NodeInfo.builder().path("wf@1/branch_a@1").build())
                .content(Content.builder()
                        .role("model")
                        .parts(Part.builder()
                                .functionCall(FunctionCall.builder()
                                        .id("id-a")
                                        .name("tool_a")
                                        .args(Map.of("x", 1))
                                        .build())
                                .build())
                        .build())
                .build();
        Event callB = Event.builder()
                .author("branch_b")
                .nodeInfo(NodeInfo.builder().path("wf@1/branch_b@1").build())
                .content(Content.builder()
                        .role("model")
                        .parts(Part.builder()
                                .functionCall(FunctionCall.builder()
                                        .id("id-b")
                                        .name("tool_b")
                                        .args(Map.of("y", 2))
                                        .build())
                                .build())
                        .build())
                .build();
        Event respA = Event.builder()
                .author("branch_a")
                .nodeInfo(NodeInfo.builder().path("wf@1/branch_a@1").build())
                .content(Content.builder()
                        .role("user")
                        .parts(Part.builder()
                                .functionResponse(FunctionResponse.builder()
                                        .id("id-a")
                                        .name("tool_a")
                                        .response(Map.of("answer", "A"))
                                        .build())
                                .build())
                        .build())
                .build();
        Event respB = Event.builder()
                .author("branch_b")
                .nodeInfo(NodeInfo.builder().path("wf@1/branch_b@1").build())
                .content(Content.builder()
                        .role("user")
                        .parts(Part.builder()
                                .functionResponse(FunctionResponse.builder()
                                        .id("id-b")
                                        .name("tool_b")
                                        .response(Map.of("answer", "B"))
                                        .build())
                                .build())
                        .build())
                .build();

        List<ToolCall> calls = AdkSupport.toToolCalls(List.of(callA, callB, respA, respB));
        assertThat(calls).hasSize(2);
        assertThat(calls.get(0).name()).isEqualTo("tool_a");
        assertThat(calls.get(0).result()).contains("\"answer\":\"A\"");
        assertThat(calls.get(1).name()).isEqualTo("tool_b");
        assertThat(calls.get(1).result()).contains("\"answer\":\"B\"");
    }

    @Test
    void nestedWorkflowsExposeToolDefinitionsAndModelIdForMeasuredTasks() {
        FunctionTool weatherTool = FunctionTool.create(WorkflowTools.class, "lookupWeather");
        FunctionTool flightsTool = FunctionTool.create(WorkflowTools.class, "lookupFlights");

        LlmAgent innerAgent = LlmAgent.builder()
                .name("inner_agent")
                .model(fakeTextLlm("inner", 50, 20))
                .instruction("Inner")
                .tools(weatherTool)
                .build();
        Workflow innerWorkflow = Workflow.builder()
                .name("inner_wf")
                .edges(g -> g.fromStart().then(innerAgent))
                .build();

        LlmAgent outerAgent = LlmAgent.builder()
                .name("outer_agent")
                .model(fakeTextLlm("outer", 60, 30))
                .instruction("Outer")
                .tools(flightsTool)
                .build();
        Workflow outerWorkflow = Workflow.builder()
                .name("outer_wf")
                .edges(g -> g.fromStart().chain(innerWorkflow, outerAgent))
                .build();

        List<ToolDefinition> definitions = AdkSupport.toToolDefinitions(outerWorkflow);
        assertThat(definitions).extracting(ToolDefinition::name).containsExactly("lookup_weather", "lookup_flights");

        PriceTable prices = (model, in, out) -> "gemini-3.8-flash".equals(model) ? (in + out) * 0.001 : null;
        MeasuredTask task = AdkSupport.measuredAgentTask(outerWorkflow, null, prices);
        TaskResult result = task.run(Example.of("go", ""));
        assertThat(result.metrics().tokensIn()).isEqualTo(110);
        assertThat(result.metrics().tokensOut()).isEqualTo(50);
        assertThat(result.metrics().costUsd()).isCloseTo(0.16, within(1e-9));
    }

    @Test
    void attachOnAppBuilderCapturesAgentAndToolNodeExecutions() {
        FunctionTool weatherTool = FunctionTool.create(WorkflowTools.class, "lookupWeather");
        FunctionTool badgeTool = FunctionTool.create(WorkflowTools.class, "formatBadge");

        LlmAgent weatherAgent = LlmAgent.builder()
                .name("weather_agent")
                .model(fakeToolCallingLlm("lookup_weather", Map.of("city", "Paris"), "Paris"))
                .instruction("Look up weather and return the city name")
                .tools(weatherTool)
                .build();

        Workflow workflow = Workflow.builder()
                .name("agent_and_tool_node")
                .edges(g -> g.fromStart().chain(weatherAgent, ToolNodes.asNode(badgeTool)))
                .build();

        App.Builder appBuilder = App.builder().name("wf_collector_app").rootNode(workflow);
        AdkTraceCollector collector = AdkSupport.attach(appBuilder);
        Runner runner = Runner.builder().app(appBuilder.build()).build();

        runner.runAsync(
                        "user-1",
                        "session-1",
                        Content.fromParts(Part.fromText("Paris")),
                        RunConfig.builder().autoCreateSession(true).build())
                .toList()
                .blockingGet();

        assertThat(collector.toolCalls()).hasSize(2);
        assertThat(collector.toolCalls().get(0).name()).isEqualTo("lookup_weather");
        assertThat(collector.toolCalls().get(0).result()).contains("\"city\":\"Paris\"");
        assertThat(collector.toolCalls().get(1).name()).isEqualTo("format_badge");
        assertThat(collector.toolCalls().get(1).result()).contains("[Paris]");

        assertThat(collector.toolDefinitions())
                .extracting(ToolDefinition::name)
                .containsExactlyInAnyOrder("lookup_weather", "format_badge");

        assertThat(collector.trace().finalResponse()).contains("[Paris]");

        PriceTable prices = (model, in, out) -> "gemini-3.8-flash".equals(model) ? (in + out) * 0.001 : null;
        CallMetrics metrics = collector.callMetrics(prices);
        assertThat(metrics).isNotNull();
        assertThat(metrics.tokensIn()).isEqualTo(50);
        assertThat(metrics.tokensOut()).isEqualTo(25);
        assertThat(metrics.costUsd()).isCloseTo(0.075, within(1e-9));
    }

    public record StructuredSummary(String category, int priority) {}

    @Test
    @SuppressWarnings("unchecked")
    void conditionalRoutingRecordsVisitedNodesAndRoutes() {
        FunctionNode<String, String> router = FunctionNodes.of("router", String.class, String.class, (ctx, input) -> {
            if (input.contains("refund")) {
                ctx.routes(List.of(new Route.Tag("billing")));
            }
            return input;
        });
        FunctionNode<String, String> billing =
                FunctionNodes.of("billing_handler", String.class, String.class, (ctx, s) -> "billing:" + s);
        FunctionNode<String, String> general =
                FunctionNodes.of("general_handler", String.class, String.class, (ctx, s) -> "general:" + s);

        Workflow workflow = Workflow.builder()
                .name("routing_wf")
                .edges(g -> g.fromStart().then(router).route(r -> {
                    r.on("billing").then(billing);
                    r.otherwise(general);
                }))
                .build();

        AgentTrace billingTrace = AdkSupport.toAgentTrace(workflow, "I want a refund");
        assertThat(billingTrace.finalResponse()).isEqualTo("billing:I want a refund");
        assertThat((List<String>) billingTrace.metadata().get("visitedNodes"))
                .containsExactly("router", "billing_handler");
        assertThat((Map<String, List<Object>>) billingTrace.metadata().get("routes"))
                .containsEntry("router", List.of("billing"));

        AgentTrace fallbackTrace = AdkSupport.toAgentTrace(workflow, "Just saying hi");
        assertThat(fallbackTrace.finalResponse()).isEqualTo("general:Just saying hi");
        assertThat((List<String>) fallbackTrace.metadata().get("visitedNodes"))
                .containsExactly("router", "general_handler");
        assertThat(fallbackTrace.metadata()).doesNotContainKey("routes");
    }

    @Test
    @SuppressWarnings("unchecked")
    void loopWorkflowCapturesRepeatedNodeVisitsInVisitedNodes() {
        AtomicInteger attempts = new AtomicInteger(0);
        FunctionNode<String, String> worker = FunctionNodes.of("work", String.class, String.class, (ctx, input) -> {
            int n = attempts.incrementAndGet();
            return input + "#" + n;
        });
        FunctionNode<String, String> checker = FunctionNodes.of("check", String.class, String.class, (ctx, input) -> {
            if (attempts.get() < 2) {
                ctx.routes(List.of(new Route.Flag(false)));
            } else {
                ctx.routes(List.of(new Route.Flag(true)));
            }
            return input;
        });
        FunctionNode<String, String> done =
                FunctionNodes.of("done", String.class, String.class, (ctx, input) -> "completed:" + input);

        Workflow loopWorkflow = Workflow.builder()
                .name("loop_wf")
                .edges(g -> {
                    g.fromStart().chain(worker, checker).route(r -> {
                        r.on(false).then(worker);
                        r.on(true).then(done);
                    });
                })
                .build();

        AgentTrace trace = AdkSupport.toAgentTrace(loopWorkflow, "job");
        assertThat(trace.finalResponse()).isEqualTo("completed:job#1#2");
        assertThat((List<String>) trace.metadata().get("visitedNodes"))
                .containsExactly("work", "check", "work", "check", "done");
        assertThat((Map<String, List<Object>>) trace.metadata().get("routes"))
                .containsEntry("check", List.of(false, true));
        assertThat((Map<String, Object>) trace.metadata().get("nodeOutputs"))
                .containsEntry("work", "job#1#2")
                .containsEntry("check", "job#1#2")
                .containsEntry("done", "completed:job#1#2");
    }

    public enum TicketSeverity {
        LOW,
        HIGH
    }

    public record AuditTrail(String reviewer, List<String> labels) {}

    public record TriageReport(
            String ticketId, TicketSeverity severity, AuditTrail audit, Map<String, Object> attributes) {}

    @Test
    void nonTrivialStructuredOutputSerializesThroughReporterAndJsonExport() throws IOException {
        FunctionNode<String, AuditTrail> auditStep = FunctionNodes.of(
                "audit_step",
                String.class,
                AuditTrail.class,
                (ctx, input) -> new AuditTrail("triage-bot", List.of("billing", "vip")));
        FunctionNode<AuditTrail, TriageReport> reportStep = FunctionNodes.of(
                "report_step",
                AuditTrail.class,
                TriageReport.class,
                (ctx, audit) -> new TriageReport(
                        "INC-42", TicketSeverity.HIGH, audit, Map.of("retries", 2, "escalated", true)));

        Workflow workflow = Workflow.builder()
                .name("triage_report_wf")
                .edges(g -> g.fromStart().chain(auditStep, reportStep))
                .build();

        ObjectMapper mapper = new ObjectMapper();
        List<String> reportedItemsJson = new ArrayList<>();
        Reporter jsonReporter = new Reporter() {
            @Override
            public RunHandle startRun(String experimentName, Map<String, Object> metadata) {
                try {
                    mapper.writeValueAsString(metadata);
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to serialize run metadata", e);
                }
                return new RunHandle("run-1");
            }

            @Override
            public void reportItem(RunHandle handle, ItemResult result) {
                try {
                    reportedItemsJson.add(mapper.writeValueAsString(result.actualOutputs()));
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to serialize item actualOutputs", e);
                }
            }

            @Override
            public void completeRun(RunHandle handle, RunStatus status) {}

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };

        Evaluator hasOutput = new Evaluator() {
            @Override
            public EvalResult evaluate(EvalTestCase testCase) {
                boolean present = testCase.actualOutputs().containsKey("output");
                return present
                        ? EvalResult.success("has_output", 1.0, "output present")
                        : EvalResult.failure("has_output", 0.0, "output missing");
            }

            @Override
            public String name() {
                return "has_output";
            }

            @Override
            public double threshold() {
                return 1.0;
            }
        };

        Dataset dataset = Dataset.builder()
                .name("structured-output-dataset")
                .addExample(Example.of("escalate refund", ""))
                .build();

        ExperimentResult metadataResult = Experiment.builder()
                .name("structured-metadata-exp")
                .dataset(dataset)
                .task(example -> {
                    AgentTrace trace = AdkSupport.toAgentTrace(workflow, example.input());
                    Map<String, Object> combined = new LinkedHashMap<>(trace.toOutputMap());
                    combined.putAll(trace.metadata());
                    return combined;
                })
                .evaluator(hasOutput)
                .reporter(jsonReporter)
                .build()
                .run();

        assertThat(reportedItemsJson).hasSize(1);
        JsonNode itemJson = mapper.readTree(reportedItemsJson.get(0));
        assertThat(itemJson.path("output").path("ticketId").asText()).isEqualTo("INC-42");
        assertThat(itemJson.path("output").path("severity").asText()).isEqualTo("HIGH");
        assertThat(itemJson.path("output").path("audit").path("reviewer").asText())
                .isEqualTo("triage-bot");
        assertThat(itemJson.path("output").path("audit").path("labels"))
                .extracting(JsonNode::asText)
                .containsExactly("billing", "vip");
        assertThat(itemJson.path("output").path("attributes").path("retries").asInt())
                .isEqualTo(2);
        assertThat(itemJson.path("output").path("attributes").path("escalated").asBoolean())
                .isTrue();
        assertThat(itemJson.path("nodeOutputs")
                        .path("audit_step")
                        .path("reviewer")
                        .asText())
                .isEqualTo("triage-bot");
        assertThat(itemJson.path("nodeOutputs")
                        .path("report_step")
                        .path("ticketId")
                        .asText())
                .isEqualTo("INC-42");
        assertThat(itemJson.path("visitedNodes"))
                .extracting(JsonNode::asText)
                .containsExactly("audit_step", "report_step");

        String exportedMetadataJson = metadataResult.toJson();
        assertThat(mapper.readTree(exportedMetadataJson)).isNotNull();
        assertThat(exportedMetadataJson).contains("INC-42");

        reportedItemsJson.clear();
        ExperimentResult agentTaskResult = Experiment.builder()
                .name("structured-agent-task-exp")
                .dataset(dataset)
                .task(AdkSupport.agentTask(workflow))
                .evaluator(hasOutput)
                .reporter(jsonReporter)
                .build()
                .run();

        assertThat(reportedItemsJson).hasSize(1);
        assertThat(reportedItemsJson.get(0)).contains("INC-42").contains("triage-bot");
        String exportedAgentTaskJson = agentTaskResult.toJson();
        assertThat(mapper.readTree(exportedAgentTaskJson)).isNotNull();
        assertThat(exportedAgentTaskJson).contains("INC-42").contains("triage-bot");
    }

    @Test
    @SuppressWarnings("unchecked")
    void structuredOutputWorkflowPopulatesMetadataOutputAndNodeOutputs() {
        FunctionNode<String, String> step1 =
                FunctionNodes.of("classify", String.class, String.class, (ctx, s) -> "urgent");
        FunctionNode<String, StructuredSummary> step2 = FunctionNodes.of(
                "summarize", String.class, StructuredSummary.class, (ctx, cat) -> new StructuredSummary(cat, 1));

        Workflow workflow = Workflow.builder()
                .name("structured_wf")
                .edges(g -> g.fromStart().chain(step1, step2))
                .build();

        AgentTrace trace = AdkSupport.toAgentTrace(workflow, "help");
        StructuredSummary summary = trace.metadataAs("output", StructuredSummary.class);
        assertThat(summary).isEqualTo(new StructuredSummary("urgent", 1));
        assertThat((Map<String, Object>) trace.metadata().get("nodeOutputs"))
                .containsEntry("classify", "urgent")
                .containsKey("summarize");
    }

    @Test
    void toolCallInWorkflowIncludesNodeMetadataAndSupportsAgentModes() {
        FunctionTool weatherTool = FunctionTool.create(WorkflowTools.class, "lookupWeather");

        LlmAgent singleTurnAgent = LlmAgent.builder()
                .name("single_turn_weather")
                .mode(AgentMode.SINGLE_TURN)
                .model(fakeToolCallingLlm("lookup_weather", Map.of("city", "Paris"), "21C in Paris"))
                .instruction("Look up weather")
                .tools(weatherTool)
                .build();

        AtomicInteger taskCall = new AtomicInteger(0);
        BaseLlm taskModel = new BaseLlm("gemini-3.8-flash") {
            @Override
            public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
                int step = taskCall.incrementAndGet();
                if (step == 1) {
                    Part finishCall = Part.builder()
                            .functionCall(FunctionCall.builder()
                                    .id("finish-1")
                                    .name("finish_task")
                                    .args(Map.of("result", "Task done for Paris"))
                                    .build())
                            .build();
                    return Flowable.just(LlmResponse.builder()
                            .content(Content.builder()
                                    .role("model")
                                    .parts(finishCall)
                                    .build())
                            .build());
                }
                return Flowable.just(LlmResponse.builder()
                        .content(Content.builder()
                                .role("model")
                                .parts(Part.fromText("Finished"))
                                .build())
                        .build());
            }

            @Override
            public BaseLlmConnection connect(LlmRequest llmRequest) {
                throw new UnsupportedOperationException();
            }
        };
        LlmAgent taskAgent = LlmAgent.builder()
                .name("task_finisher")
                .mode(AgentMode.TASK)
                .model(taskModel)
                .instruction("Finish the task")
                .build();

        Workflow workflow = Workflow.builder()
                .name("agent_modes_wf")
                .edges(g -> g.fromStart().chain(singleTurnAgent, taskAgent))
                .build();

        AgentTrace trace = AdkSupport.toAgentTrace(workflow, "Paris");
        assertThat(trace.toolCalls()).hasSize(2);
        ToolCall weatherCall = trace.toolCalls().get(0);
        assertThat(weatherCall.name()).isEqualTo("lookup_weather");
        assertThat(weatherCall.metadata())
                .containsEntry("nodeName", "single_turn_weather")
                .containsKey("nodePath");
        assertThat(weatherCall.metadata().get("nodePath").toString()).startsWith("agent_modes_wf@");

        ToolCall finishCall = trace.toolCalls().get(1);
        assertThat(finishCall.name()).isEqualTo("finish_task");
        assertThat(finishCall.metadata()).containsEntry("nodeName", "task_finisher");
        assertThat(trace.finalResponse()).contains("Task done for Paris");
    }

    @Test
    void plainNonWorkflowAgentDoesNotAddWorkflowMetadataKeys() {
        LlmAgent plainAgent = LlmAgent.builder()
                .name("plain_agent")
                .model(fakeTextLlm("plain reply", 10, 5))
                .instruction("Answer simply")
                .build();

        AgentTrace trace = AdkSupport.toAgentTrace(plainAgent, "hi");
        assertThat(trace.finalResponse()).isEqualTo("plain reply");
        assertThat(trace.metadata()).doesNotContainKeys("visitedNodes", "routes", "nodeOutputs", "output");
    }
}
