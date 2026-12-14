package dev.dokimos.examples.adk;

import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.apps.App;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.runner.Runner;
import com.google.adk.tools.Annotations.Schema;
import com.google.adk.tools.FunctionTool;
import com.google.adk.workflow.FunctionNode;
import com.google.adk.workflow.FunctionNodes;
import com.google.adk.workflow.Route;
import com.google.adk.workflow.Workflow;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import dev.dokimos.adk.AdkSupport;
import dev.dokimos.adk.AdkTraceCollector;
import dev.dokimos.core.Dataset;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.PriceTable;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import dev.dokimos.core.evaluators.agents.ToolCallValidityEvaluator;
import dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator;
import io.reactivex.rxjava3.core.Flowable;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runnable example demonstrating how to evaluate a Google ADK for Java 2.0 {@link Workflow}
 * with Dokimos:
 * <ul>
 *   <li>Conditional routing with {@link FunctionNode} and {@link Route}</li>
 *   <li>Passive trace collection via {@link AdkSupport#attach(App.Builder)}</li>
 *   <li>Inspecting workflow metadata ({@code visitedNodes}, {@code routes}, {@code nodeOutputs},
 *       and structured {@code output}) on {@link AgentTrace}</li>
 *   <li>Evaluating a {@link Workflow} directly in an {@link Experiment} via
 *       {@link AdkSupport#measuredAgentTask}</li>
 * </ul>
 *
 * <p>Uses live {@code gemini-3.8-flash} when {@code GOOGLE_API_KEY} or {@code GEMINI_API_KEY}
 * is set in the environment, and falls back to an offline simulated {@link BaseLlm} otherwise.
 */
public class AdkWorkflowEvaluationExample {

    /** Typed structured output emitted by the workflow's terminal node. */
    public record SupportTicketSummary(String route, String resolution) {}

    /** Tool exposed to the billing specialist agent. */
    public static class BillingTools {
        @Schema(name = "lookup_invoice", description = "Look up invoice status for a customer")
        public static Map<String, Object> lookupInvoice(
                @Schema(name = "invoiceId", description = "Invoice identifier") String invoiceId) {
            return Map.of("invoiceId", invoiceId, "status", "PAID", "refundable", true);
        }
    }

    public static void main(String[] args) {
        FunctionTool invoiceTool = FunctionTool.create(BillingTools.class, "lookupInvoice");

        FunctionNode<String, String> triageRouter =
                FunctionNodes.of("triage_router", String.class, String.class, (ctx, input) -> {
                    String lower = input.toLowerCase();
                    if (lower.contains("invoice") || lower.contains("refund")) {
                        ctx.routes(List.of(new Route.Tag("billing")));
                    }
                    return input;
                });

        LlmAgent billingAgent = buildBillingAgent(invoiceTool);
        LlmAgent generalAgent = buildGeneralAgent();

        FunctionNode<String, SupportTicketSummary> formatSummary = FunctionNodes.of(
                "format_summary",
                String.class,
                SupportTicketSummary.class,
                (ctx, reply) -> new SupportTicketSummary("support", reply));

        Workflow supportWorkflow = Workflow.builder()
                .name("support_triage_workflow")
                .edges(g -> {
                    g.fromStart().then(triageRouter).route(r -> {
                        r.on("billing").then(billingAgent);
                        r.otherwise(generalAgent);
                    });
                    g.from(billingAgent).then(formatSummary);
                    g.from(generalAgent).then(formatSummary);
                })
                .build();

        // ---------------------------------------------------------------------
        // Part 1: Passive workflow observation via AdkSupport.attach(App.Builder)
        // ---------------------------------------------------------------------
        App.Builder appBuilder = App.builder().name("support_triage_app").rootNode(supportWorkflow);
        AdkTraceCollector collector = AdkSupport.attach(appBuilder);
        Runner runner = Runner.builder().app(appBuilder.build()).build();

        String query = "Please check refund status for invoice INV-42.";
        RunConfig runConfig = RunConfig.builder().autoCreateSession(true).build();
        runner.runAsync("user-1", "session-1", Content.fromParts(Part.fromText(query)), runConfig)
                .toList()
                .blockingGet();

        AgentTrace trace = collector.trace();
        List<ToolDefinition> tools = AdkSupport.toToolDefinitions(collector);
        SupportTicketSummary structured = trace.metadataAs("output", SupportTicketSummary.class);

        EvalTestCase testCase = EvalTestCase.builder()
                .input(query)
                .actualOutputs(trace.toOutputMap())
                .expectedOutput("toolCalls", List.of(ToolCall.of("lookup_invoice", Map.of("invoiceId", "INV-42"))))
                .metadata("tools", tools)
                .build();

        EvalResult validity = ToolCallValidityEvaluator.builder().build().evaluate(testCase);
        EvalResult correctness = ToolCorrectnessEvaluator.builder().build().evaluate(testCase);

        System.out.println("=== Part 1: ADK 2.0 Workflow Trace Collector ===");
        System.out.println("Visited nodes:       " + trace.metadata().get("visitedNodes"));
        System.out.println("Routes taken:        " + trace.metadata().get("routes"));
        System.out.println("Structured output:   " + structured);
        System.out.println("Final response:      " + trace.finalResponse());
        System.out.printf("Tool Call Validity:  %.2f (%s)%n", validity.score(), validity.reason());
        System.out.printf("Tool Correctness:    %.2f (%s)%n", correctness.score(), correctness.reason());

        // ---------------------------------------------------------------------
        // Part 2: Evaluate the Workflow directly in a Dokimos Experiment
        // ---------------------------------------------------------------------
        PriceTable prices = (model, in, out) -> (in * 0.00015 / 1000.0) + (out * 0.00060 / 1000.0);
        Dataset dataset = Dataset.builder()
                .name("adk-workflow-eval")
                .addExample(Example.builder()
                        .input("input", query)
                        .expectedOutput(
                                "toolCalls", List.of(ToolCall.of("lookup_invoice", Map.of("invoiceId", "INV-42"))))
                        .metadata("tools", AdkSupport.toToolDefinitions(supportWorkflow))
                        .build())
                .build();

        ExperimentResult result = Experiment.builder()
                .name("ADK 2.0 Support Workflow Evaluation")
                .dataset(dataset)
                .measuredTask(AdkSupport.measuredAgentTask(supportWorkflow, "gemini-3.8-flash", prices))
                .evaluators(List.of(
                        ToolCallValidityEvaluator.builder().build(),
                        ToolCorrectnessEvaluator.builder().build()))
                .build()
                .run();

        System.out.println("\n=== Part 2: ADK 2.0 Workflow Experiment ===");
        System.out.printf("Pass rate:           %.0f%%%n", result.passRate() * 100);
    }

    private static LlmAgent buildBillingAgent(FunctionTool invoiceTool) {
        LlmAgent.Builder builder = LlmAgent.builder()
                .name("billing_agent")
                .instruction("Use lookup_invoice to verify invoice status and summarize concisely.")
                .tools(invoiceTool);
        if (hasApiKey()) {
            return builder.model("gemini-3.8-flash").build();
        }
        return builder.model(simulatedBillingLlm()).build();
    }

    private static LlmAgent buildGeneralAgent() {
        LlmAgent.Builder builder =
                LlmAgent.builder().name("general_agent").instruction("Answer general support questions concisely.");
        if (hasApiKey()) {
            return builder.model("gemini-3.8-flash").build();
        }
        return builder.model(simulatedGeneralLlm()).build();
    }

    private static boolean hasApiKey() {
        String key = System.getenv("GOOGLE_API_KEY");
        if (key == null || key.isBlank()) {
            key = System.getenv("GEMINI_API_KEY");
        }
        return key != null && !key.isBlank();
    }

    private static BaseLlm simulatedBillingLlm() {
        AtomicInteger calls = new AtomicInteger(0);
        return new BaseLlm("gemini-3.8-flash-simulated") {
            @Override
            public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
                int step = calls.incrementAndGet();
                if (step % 2 == 1) {
                    Part callPart = Part.builder()
                            .functionCall(FunctionCall.builder()
                                    .id("inv-call-" + step)
                                    .name("lookup_invoice")
                                    .args(Map.of("invoiceId", "INV-42"))
                                    .build())
                            .build();
                    return Flowable.just(LlmResponse.builder()
                            .content(Content.builder()
                                    .role("model")
                                    .parts(callPart)
                                    .build())
                            .usageMetadata(GenerateContentResponseUsageMetadata.builder()
                                    .promptTokenCount(35)
                                    .candidatesTokenCount(12)
                                    .build())
                            .build());
                }
                return Flowable.just(LlmResponse.builder()
                        .content(Content.builder()
                                .role("model")
                                .parts(Part.fromText("Invoice INV-42 is PAID and eligible for refund."))
                                .build())
                        .usageMetadata(GenerateContentResponseUsageMetadata.builder()
                                .promptTokenCount(48)
                                .candidatesTokenCount(16)
                                .build())
                        .build());
            }

            @Override
            public BaseLlmConnection connect(LlmRequest llmRequest) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static BaseLlm simulatedGeneralLlm() {
        return new BaseLlm("gemini-3.8-flash-simulated") {
            @Override
            public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
                return Flowable.just(LlmResponse.builder()
                        .content(Content.builder()
                                .role("model")
                                .parts(Part.fromText("How can I help with your account today?"))
                                .build())
                        .build());
            }

            @Override
            public BaseLlmConnection connect(LlmRequest llmRequest) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
