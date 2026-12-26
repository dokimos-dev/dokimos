package dev.dokimos.adk;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.agents.BaseAgent;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.NodeViewAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.apps.App;
import com.google.adk.events.Event;
import com.google.adk.events.EventActions;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.models.Model;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.Session;
import com.google.adk.tools.BaseTool;
import com.google.adk.workflow.Edge;
import com.google.adk.workflow.Node;
import com.google.adk.workflow.NodeInfo;
import com.google.adk.workflow.RequestInput;
import com.google.adk.workflow.Route;
import com.google.adk.workflow.Workflow;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.GroundingChunk;
import com.google.genai.types.GroundingChunkRetrievedContext;
import com.google.genai.types.GroundingChunkWeb;
import com.google.genai.types.GroundingMetadata;
import com.google.genai.types.Part;
import com.google.genai.types.RagChunk;
import com.google.genai.types.Schema;
import com.google.genai.types.Type;
import dev.dokimos.core.AsyncTask;
import dev.dokimos.core.CallMetrics;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experimental;
import dev.dokimos.core.JudgeLM;
import dev.dokimos.core.MeasuredTask;
import dev.dokimos.core.PriceTable;
import dev.dokimos.core.Task;
import dev.dokimos.core.TaskResult;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import dev.dokimos.core.conversation.ConversationTrajectory;
import dev.dokimos.core.conversation.ConversationalApplication;
import dev.dokimos.core.conversation.Message;
import dev.dokimos.core.internal.ToolErrors;
import io.reactivex.rxjava3.core.Flowable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bridges Google Agent Development Kit (ADK) for Java types ({@link Node}, {@link Workflow},
 * {@link BaseAgent}, {@link LlmAgent}, {@link Runner}, {@link InMemoryRunner}, {@link App},
 * {@link BaseLlm}, {@link Event}, {@link Session}, {@link BaseTool}, {@link FunctionDeclaration},
 * {@link GroundingMetadata}, and {@link AdkTraceCollector})
 * to Dokimos evaluation types ({@link JudgeLM}, {@link Task}, {@link AsyncTask},
 * {@link MeasuredTask}, {@link TaskResult}, {@link AgentTrace},
 * {@link ToolCall}, {@link ToolDefinition}, {@link ConversationTrajectory},
 * {@link ConversationalApplication}, and {@link CallMetrics}).
 */
@Experimental
public final class AdkSupport {

    /** Default dataset input key read by tasks constructed in this class. */
    public static final String INPUT_KEY = "input";

    /** Default output key populated by tasks constructed in this class. */
    public static final String OUTPUT_KEY = "output";

    /** Default output key populated with retrieved context when applicable. */
    public static final String CONTEXT_KEY = "context";

    /** Default user ID used when creating isolated evaluation sessions. */
    public static final String DEFAULT_USER_ID = "dokimos-eval";

    private static final String DEFAULT_APP_NAME = "dokimos_eval";

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final List<String> ERROR_KEYS = List.of("error", "errorMessage", "error_message");

    /** The {@code response_type} that ADK's {@code ReflectAndRetryToolPlugin} gives a failed call. */
    private static final String RETRY_PLUGIN_RESPONSE_TYPE = "ERROR_HANDLED_BY_REFLECT_AND_RETRY_PLUGIN";

    private AdkSupport() {}

    // -------------------------------------------------------------------------
    // Judge adapters
    // -------------------------------------------------------------------------

    /**
     * Exposes an ADK {@link BaseLlm} (such as {@code Gemini}) as a Dokimos {@link JudgeLM}.
     *
     * @param llm the ADK LLM model (must not be null)
     * @return a JudgeLM backed by the model
     */
    public static JudgeLM asJudge(BaseLlm llm) {
        Objects.requireNonNull(llm, "llm must not be null");
        return prompt -> generateText(llm, prompt);
    }

    /**
     * Exposes an ADK {@link Runner} as a Dokimos {@link JudgeLM}. Each judge call runs in an
     * isolated session so prompts do not share state.
     *
     * @param runner the ADK runner (must not be null)
     * @return a JudgeLM backed by the runner
     */
    public static JudgeLM asJudge(Runner runner) {
        Objects.requireNonNull(runner, "runner must not be null");
        return prompt -> {
            List<Event> events = runEvents(runner, prompt != null ? prompt : "");
            return toAgentTrace(events).finalResponse();
        };
    }

    /**
     * Exposes an ADK {@link Node} (such as a {@link BaseAgent} or {@link Workflow}) as a Dokimos
     * {@link JudgeLM}. Each judge call runs in an isolated session.
     *
     * @param node the ADK node or agent (must not be null)
     * @return a JudgeLM backed by the node
     */
    public static JudgeLM asJudge(Node node) {
        Objects.requireNonNull(node, "node must not be null");
        return asJudge(runnerFor(node));
    }

    // -------------------------------------------------------------------------
    // Synchronous tasks
    // -------------------------------------------------------------------------

    /**
     * Creates a simple {@link Task} that calls an ADK {@link BaseLlm} with the example's
     * {@code input} and stores the text response under {@code output}.
     *
     * @param llm the ADK LLM model (must not be null)
     * @return a synchronous Task
     */
    public static Task simpleTask(BaseLlm llm) {
        Objects.requireNonNull(llm, "llm must not be null");
        return example -> {
            String response = generateText(llm, extractInput(example));
            return Map.of(OUTPUT_KEY, response);
        };
    }

    /**
     * Creates a simple {@link Task} that runs an ADK {@link Runner} with the example's
     * {@code input} and stores the final response under {@code output}.
     *
     * @param runner the ADK runner (must not be null)
     * @return a synchronous Task
     */
    public static Task simpleTask(Runner runner) {
        Objects.requireNonNull(runner, "runner must not be null");
        return example -> {
            List<Event> events = runEvents(runner, extractInput(example));
            String response = toAgentTrace(events).finalResponse();
            return Map.of(OUTPUT_KEY, response);
        };
    }

    /**
     * Creates a simple {@link Task} that runs an ADK {@link Node} (such as a {@link BaseAgent} or
     * {@link Workflow}) and stores the final response under {@code output}.
     *
     * @param node the ADK node or agent (must not be null)
     * @return a synchronous Task
     */
    public static Task simpleTask(Node node) {
        Objects.requireNonNull(node, "node must not be null");
        return simpleTask(runnerFor(node));
    }

    /**
     * Creates a {@link Task} for evaluating an ADK {@link Runner} with agent evaluators.
     * Each example runs in an isolated session, is converted to an {@link AgentTrace},
     * and returns {@link AgentTrace#toOutputMap()} containing {@code output},
     * {@code toolCalls}, and {@code reasoningSteps}.
     *
     * @param runner the ADK runner (must not be null)
     * @return a Task producing the agent trace output map
     */
    public static Task agentTask(Runner runner) {
        Objects.requireNonNull(runner, "runner must not be null");
        return example -> toAgentTrace(runner, extractInput(example)).toOutputMap();
    }

    /**
     * Creates a {@link Task} for evaluating an ADK {@link Node} (such as a {@link BaseAgent} or
     * {@link Workflow}) with agent evaluators.
     *
     * @param node the ADK node or agent (must not be null)
     * @return a Task producing the agent trace output map
     */
    public static Task agentTask(Node node) {
        Objects.requireNonNull(node, "node must not be null");
        return agentTask(runnerFor(node));
    }

    /**
     * Creates a RAG evaluation {@link Task} that runs an ADK {@link Runner} and populates both
     * {@code output} (the final response) and {@code context} (the retrieved context strings
     * extracted via {@link #extractTexts(List, String...)} from {@link GroundingMetadata} and/or
     * tool responses).
     *
     * @param runner             the ADK runner (must not be null)
     * @param retrievalToolNames optional names of retrieval tools whose {@link FunctionResponse}s
     *                           carry retrieved context
     * @return a Task suitable for RAG evaluation (e.g., with {@code FaithfulnessEvaluator})
     */
    public static Task ragTask(Runner runner, String... retrievalToolNames) {
        Objects.requireNonNull(runner, "runner must not be null");
        return example -> {
            List<Event> events = runEvents(runner, extractInput(example));
            return buildRagOutputMap(events, OUTPUT_KEY, CONTEXT_KEY, retrievalToolNames);
        };
    }

    /**
     * Creates a RAG evaluation {@link Task} that runs an ADK {@link Node} (such as a
     * {@link BaseAgent} or {@link Workflow}) and populates both {@code output} and {@code context}.
     *
     * @param node               the ADK node or agent (must not be null)
     * @param retrievalToolNames optional names of retrieval tools whose {@link FunctionResponse}s
     *                           carry retrieved context
     * @return a Task suitable for RAG evaluation
     */
    public static Task ragTask(Node node, String... retrievalToolNames) {
        Objects.requireNonNull(node, "node must not be null");
        return ragTask(runnerFor(node), retrievalToolNames);
    }

    // -------------------------------------------------------------------------
    // Asynchronous tasks
    // -------------------------------------------------------------------------

    /**
     * Creates an {@link AsyncTask} backed by an ADK {@link BaseLlm}'s reactive stream,
     * storing the text response under {@code output}.
     *
     * @param llm the ADK LLM model (must not be null)
     * @return an AsyncTask
     */
    public static AsyncTask asyncTask(BaseLlm llm) {
        Objects.requireNonNull(llm, "llm must not be null");
        return example -> generateResponsesAsync(llm, extractInput(example))
                .thenApply(responses -> TaskResult.of(Map.of(OUTPUT_KEY, extractTextFromLlmResponses(responses))));
    }

    /**
     * Creates an {@link AsyncTask} backed by an ADK {@link Runner}'s reactive
     * {@link Runner#runAsync} stream, storing the final response under {@code output}.
     *
     * @param runner the ADK runner (must not be null)
     * @return an AsyncTask
     */
    public static AsyncTask asyncTask(Runner runner) {
        Objects.requireNonNull(runner, "runner must not be null");
        return example -> runEventsAsync(runner, extractInput(example))
                .thenApply(events ->
                        TaskResult.of(Map.of(OUTPUT_KEY, toAgentTrace(events).finalResponse())));
    }

    /**
     * Creates an {@link AsyncTask} backed by an ADK {@link Node} (such as a {@link BaseAgent} or
     * {@link Workflow}), storing the final response under {@code output}.
     *
     * @param node the ADK node or agent (must not be null)
     * @return an AsyncTask
     */
    public static AsyncTask asyncTask(Node node) {
        Objects.requireNonNull(node, "node must not be null");
        return asyncTask(runnerFor(node));
    }

    /**
     * Creates an {@link AsyncTask} for evaluating an ADK {@link Runner} with agent evaluators.
     * Bridges {@link Runner#runAsync} to a {@link CompletableFuture} and converts the resulting
     * events into {@link AgentTrace#toOutputMap()}.
     *
     * @param runner the ADK runner (must not be null)
     * @return an AsyncTask producing the agent trace output map
     */
    public static AsyncTask asyncAgentTask(Runner runner) {
        Objects.requireNonNull(runner, "runner must not be null");
        return example -> runEventsAsync(runner, extractInput(example))
                .thenApply(events -> TaskResult.of(toAgentTrace(events).toOutputMap()));
    }

    /**
     * Creates an {@link AsyncTask} for evaluating an ADK {@link Node} (such as a {@link BaseAgent}
     * or {@link Workflow}) with agent evaluators.
     *
     * @param node the ADK node or agent (must not be null)
     * @return an AsyncTask producing the agent trace output map
     */
    public static AsyncTask asyncAgentTask(Node node) {
        Objects.requireNonNull(node, "node must not be null");
        return asyncAgentTask(runnerFor(node));
    }

    /**
     * Creates an {@link AsyncTask} for RAG evaluation backed by an ADK {@link Runner}'s reactive
     * stream, populating {@code output} and {@code context}.
     *
     * @param runner             the ADK runner (must not be null)
     * @param retrievalToolNames optional names of retrieval tools whose {@link FunctionResponse}s
     *                           carry retrieved context
     * @return an AsyncTask suitable for RAG evaluation
     */
    public static AsyncTask asyncRagTask(Runner runner, String... retrievalToolNames) {
        Objects.requireNonNull(runner, "runner must not be null");
        return example -> runEventsAsync(runner, extractInput(example))
                .thenApply(events ->
                        TaskResult.of(buildRagOutputMap(events, OUTPUT_KEY, CONTEXT_KEY, retrievalToolNames)));
    }

    /**
     * Creates an {@link AsyncTask} for RAG evaluation backed by an ADK {@link Node} (such as a
     * {@link BaseAgent} or {@link Workflow}), populating {@code output} and {@code context}.
     *
     * @param node               the ADK node or agent (must not be null)
     * @param retrievalToolNames optional names of retrieval tools whose {@link FunctionResponse}s
     *                           carry retrieved context
     * @return an AsyncTask suitable for RAG evaluation
     */
    public static AsyncTask asyncRagTask(Node node, String... retrievalToolNames) {
        Objects.requireNonNull(node, "node must not be null");
        return asyncRagTask(runnerFor(node), retrievalToolNames);
    }

    // -------------------------------------------------------------------------
    // Measured tasks & CallMetrics
    // -------------------------------------------------------------------------

    /**
     * Converts ADK / GenAI {@link GenerateContentResponseUsageMetadata} into a Dokimos
     * {@link CallMetrics} record, computing cost via the optional {@link PriceTable}.
     * <p>
     * {@code tokensOut} is computed as {@code candidatesTokenCount + thoughtsTokenCount}
     * because thinking tokens are billed at the output token rate.
     *
     * @param usage     the usage metadata (may be null)
     * @param latencyMs the measured wall-clock latency in milliseconds
     * @param modelId   the model identifier for cost lookup (may be null)
     * @param prices    the price table for cost lookup (may be null)
     * @return a populated CallMetrics
     */
    public static CallMetrics toCallMetrics(
            GenerateContentResponseUsageMetadata usage, long latencyMs, String modelId, PriceTable prices) {
        Integer tokensIn = null;
        Integer tokensOut = null;
        if (usage != null) {
            int p = usage.promptTokenCount().orElse(0);
            int c = usage.candidatesTokenCount().orElse(0)
                    + usage.thoughtsTokenCount().orElse(0);
            if (p > 0 || c > 0) {
                tokensIn = p;
                tokensOut = c;
            }
        }
        Double costUsd = (prices != null && modelId != null && tokensIn != null && tokensOut != null)
                ? prices.costUsd(modelId, tokensIn, tokensOut)
                : null;
        return new CallMetrics(tokensIn, tokensOut, costUsd, latencyMs);
    }

    /**
     * Aggregates token usage across a list of ADK {@link Event}s into a single
     * {@link CallMetrics} record, summing {@code promptTokenCount} for {@code tokensIn} and
     * {@code candidatesTokenCount + thoughtsTokenCount} for {@code tokensOut} across all
     * non-partial events that carry usage metadata.
     *
     * @param events    the events emitted during an agent run (may be null)
     * @param latencyMs the measured wall-clock latency in milliseconds
     * @param modelId   the model identifier for cost lookup (may be null; falls back to
     *                  {@link Event#modelVersion()} when present on the events)
     * @param prices    the price table for cost lookup (may be null)
     * @return a populated CallMetrics
     */
    public static CallMetrics toCallMetrics(List<Event> events, long latencyMs, String modelId, PriceTable prices) {
        Integer tokensIn = null;
        Integer tokensOut = null;
        String detectedModelId = null;
        if (events != null && !events.isEmpty()) {
            int pSum = 0;
            int cSum = 0;
            for (Event event : nonPartialEvents(events)) {
                if (detectedModelId == null
                        && event.modelVersion().isPresent()
                        && !event.modelVersion().get().isBlank()) {
                    detectedModelId = event.modelVersion().get();
                }
                if (event.usageMetadata().isPresent()) {
                    GenerateContentResponseUsageMetadata u =
                            event.usageMetadata().get();
                    pSum += u.promptTokenCount().orElse(0);
                    cSum += u.candidatesTokenCount().orElse(0)
                            + u.thoughtsTokenCount().orElse(0);
                }
            }
            if (pSum > 0 || cSum > 0) {
                tokensIn = pSum;
                tokensOut = cSum;
            }
        }
        String effectiveModelId = (modelId != null && !modelId.isBlank()) ? modelId : detectedModelId;
        Double costUsd = (prices != null && effectiveModelId != null && tokensIn != null && tokensOut != null)
                ? prices.costUsd(effectiveModelId, tokensIn, tokensOut)
                : null;
        return new CallMetrics(tokensIn, tokensOut, costUsd, latencyMs);
    }

    /**
     * Creates a {@link MeasuredTask} that calls an ADK {@link BaseLlm}, records latency,
     * token usage, and cost, and stores the text response under {@code output}.
     *
     * @param llm     the ADK LLM model (must not be null)
     * @param modelId the model identifier for cost lookup (may be null; defaults to {@link BaseLlm#model()})
     * @param prices  the price table for cost lookup (may be null)
     * @return a MeasuredTask
     */
    public static MeasuredTask measuredTask(BaseLlm llm, String modelId, PriceTable prices) {
        Objects.requireNonNull(llm, "llm must not be null");
        String resolvedModelId = (modelId != null && !modelId.isBlank()) ? modelId : llm.model();
        return example -> {
            long startNanos = System.nanoTime();
            List<LlmResponse> responses = generateResponses(llm, extractInput(example));
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            String text = extractTextFromLlmResponses(responses);
            CallMetrics metrics = toCallMetricsFromLlmResponses(responses, latencyMs, resolvedModelId, prices);
            return new TaskResult(Map.of(OUTPUT_KEY, text), metrics);
        };
    }

    /**
     * Creates a {@link MeasuredTask} that runs an ADK {@link Runner}, records latency,
     * aggregated token usage across all emitted events, and cost, and stores the final
     * response under {@code output}.
     *
     * @param runner  the ADK runner (must not be null)
     * @param modelId the model identifier for cost lookup (may be null; falls back to the agent or event model)
     * @param prices  the price table for cost lookup (may be null)
     * @return a MeasuredTask
     */
    public static MeasuredTask measuredTask(Runner runner, String modelId, PriceTable prices) {
        Objects.requireNonNull(runner, "runner must not be null");
        String resolvedModelId = (modelId != null && !modelId.isBlank()) ? modelId : resolveModelId(runner);
        return example -> {
            long startNanos = System.nanoTime();
            List<Event> events = runEvents(runner, extractInput(example));
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            String text = toAgentTrace(events).finalResponse();
            CallMetrics metrics = toCallMetrics(events, latencyMs, resolvedModelId, prices);
            return new TaskResult(Map.of(OUTPUT_KEY, text), metrics);
        };
    }

    /**
     * Creates a {@link MeasuredTask} that runs an ADK {@link Node} (such as a {@link BaseAgent}
     * or {@link Workflow}), recording latency, aggregated token usage, and cost.
     *
     * @param node    the ADK node or agent (must not be null)
     * @param modelId the model identifier for cost lookup (may be null; falls back to the node or event model)
     * @param prices  the price table for cost lookup (may be null)
     * @return a MeasuredTask
     */
    public static MeasuredTask measuredTask(Node node, String modelId, PriceTable prices) {
        Objects.requireNonNull(node, "node must not be null");
        return measuredTask(runnerFor(node), modelId, prices);
    }

    /**
     * Creates a {@link MeasuredTask} for evaluating an ADK {@link Runner} with agent
     * evaluators while also capturing {@link CallMetrics} (latency, aggregated token usage,
     * and cost). The task outputs {@link AgentTrace#toOutputMap()}.
     *
     * @param runner  the ADK runner (must not be null)
     * @param modelId the model identifier for cost lookup (may be null; falls back to the agent or event model)
     * @param prices  the price table for cost lookup (may be null)
     * @return a MeasuredTask producing the agent trace output map and call metrics
     */
    public static MeasuredTask measuredAgentTask(Runner runner, String modelId, PriceTable prices) {
        Objects.requireNonNull(runner, "runner must not be null");
        String resolvedModelId = (modelId != null && !modelId.isBlank()) ? modelId : resolveModelId(runner);
        return example -> {
            long startNanos = System.nanoTime();
            List<Event> events = runEvents(runner, extractInput(example));
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            Map<String, Object> outputs = toAgentTrace(events).toOutputMap();
            CallMetrics metrics = toCallMetrics(events, latencyMs, resolvedModelId, prices);
            return new TaskResult(outputs, metrics);
        };
    }

    /**
     * Creates a {@link MeasuredTask} for evaluating an ADK {@link Node} (such as a {@link BaseAgent}
     * or {@link Workflow}) with agent evaluators while capturing {@link CallMetrics}.
     *
     * @param node    the ADK node or agent (must not be null)
     * @param modelId the model identifier for cost lookup (may be null; falls back to the node or event model)
     * @param prices  the price table for cost lookup (may be null)
     * @return a MeasuredTask producing the agent trace output map and call metrics
     */
    public static MeasuredTask measuredAgentTask(Node node, String modelId, PriceTable prices) {
        Objects.requireNonNull(node, "node must not be null");
        return measuredAgentTask(runnerFor(node), modelId, prices);
    }

    /**
     * Creates a {@link MeasuredTask} for RAG evaluation that runs an ADK {@link Runner},
     * populates {@code output} and {@code context}, and captures {@link CallMetrics}
     * (latency, aggregated token usage, and optional cost).
     *
     * @param runner             the ADK runner (must not be null)
     * @param modelId            the model identifier for cost lookup (may be null)
     * @param prices             the price table for cost lookup (may be null)
     * @param retrievalToolNames optional names of retrieval tools whose {@link FunctionResponse}s
     *                           carry retrieved context
     * @return a MeasuredTask suitable for RAG evaluation
     */
    public static MeasuredTask measuredRagTask(
            Runner runner, String modelId, PriceTable prices, String... retrievalToolNames) {
        Objects.requireNonNull(runner, "runner must not be null");
        String resolvedModelId = (modelId != null && !modelId.isBlank()) ? modelId : resolveModelId(runner);
        return example -> {
            long startNanos = System.nanoTime();
            List<Event> events = runEvents(runner, extractInput(example));
            long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            Map<String, Object> outputs = buildRagOutputMap(events, OUTPUT_KEY, CONTEXT_KEY, retrievalToolNames);
            CallMetrics metrics = toCallMetrics(events, latencyMs, resolvedModelId, prices);
            return new TaskResult(outputs, metrics);
        };
    }

    /**
     * Creates a {@link MeasuredTask} for RAG evaluation that runs an ADK {@link Node} (such as a
     * {@link BaseAgent} or {@link Workflow}), populating {@code output}, {@code context}, and
     * {@link CallMetrics}.
     *
     * @param node               the ADK node or agent (must not be null)
     * @param modelId            the model identifier for cost lookup (may be null)
     * @param prices             the price table for cost lookup (may be null)
     * @param retrievalToolNames optional names of retrieval tools whose {@link FunctionResponse}s
     *                           carry retrieved context
     * @return a MeasuredTask suitable for RAG evaluation
     */
    public static MeasuredTask measuredRagTask(
            Node node, String modelId, PriceTable prices, String... retrievalToolNames) {
        Objects.requireNonNull(node, "node must not be null");
        return measuredRagTask(runnerFor(node), modelId, prices, retrievalToolNames);
    }

    // -------------------------------------------------------------------------
    // Plugin trace collector & RAG context extraction
    // -------------------------------------------------------------------------

    /**
     * Registers the given {@link AdkTraceCollector} plugin on the supplied
     * {@link Runner.Builder} and returns the builder for chaining.
     *
     * @param runnerBuilder the runner builder to configure (must not be null)
     * @param collector     the trace collector plugin to register (must not be null)
     * @return the configured {@code runnerBuilder}
     */
    public static Runner.Builder attach(Runner.Builder runnerBuilder, AdkTraceCollector collector) {
        Objects.requireNonNull(runnerBuilder, "runnerBuilder must not be null");
        Objects.requireNonNull(collector, "collector must not be null");
        return runnerBuilder.plugins(collector);
    }

    /**
     * Creates a fresh {@link AdkTraceCollector} plugin, registers it on the supplied
     * {@link Runner.Builder}, and returns the collector so you can read {@link AdkTraceCollector#trace()}
     * after the run.
     *
     * @param runnerBuilder the runner builder to configure (must not be null)
     * @return the newly created and registered {@link AdkTraceCollector}
     */
    public static AdkTraceCollector attach(Runner.Builder runnerBuilder) {
        Objects.requireNonNull(runnerBuilder, "runnerBuilder must not be null");
        AdkTraceCollector collector = new AdkTraceCollector();
        runnerBuilder.plugins(collector);
        return collector;
    }

    /**
     * Registers the given {@link AdkTraceCollector} plugin on the supplied {@link App.Builder}
     * and returns the builder for chaining.
     *
     * @param appBuilder the app builder to configure (must not be null)
     * @param collector  the trace collector plugin to register (must not be null)
     * @return the configured {@code appBuilder}
     */
    public static App.Builder attach(App.Builder appBuilder, AdkTraceCollector collector) {
        Objects.requireNonNull(appBuilder, "appBuilder must not be null");
        Objects.requireNonNull(collector, "collector must not be null");
        return appBuilder.plugins(collector);
    }

    /**
     * Creates a fresh {@link AdkTraceCollector} plugin, registers it on the supplied
     * {@link App.Builder}, and returns the collector so you can read
     * {@link AdkTraceCollector#trace()} after the run.
     *
     * @param appBuilder the app builder to configure (must not be null)
     * @return the newly created and registered {@link AdkTraceCollector}
     */
    public static AdkTraceCollector attach(App.Builder appBuilder) {
        Objects.requireNonNull(appBuilder, "appBuilder must not be null");
        AdkTraceCollector collector = new AdkTraceCollector();
        appBuilder.plugins(collector);
        return collector;
    }

    /**
     * Returns the {@link ToolDefinition}s observed by an {@link AdkTraceCollector} during a run.
     *
     * @param collector the trace collector (must not be null)
     * @return an immutable list of tool definitions
     */
    public static List<ToolDefinition> toToolDefinitions(AdkTraceCollector collector) {
        Objects.requireNonNull(collector, "collector must not be null");
        return collector.toolDefinitions();
    }

    /**
     * Extracts retrieved context strings from a list of ADK {@link Event}s.
     * <p>
     * Inspects both:
     * <ol>
     *   <li>{@link Event#groundingMetadata()} ({@link GroundingChunkRetrievedContext#text()},
     *       {@link RagChunk#text()}, or {@link GroundingChunkWeb#title()}/{@code uri()}) for
     *       agents using built-in Gemini Grounding or Vertex AI RAG.</li>
     *   <li>{@link Event#functionResponses()} for agents using retrieval tools (such as
     *       {@code VertexAiRagRetrieval} or custom search {@code FunctionTool}s). When
     *       {@code retrievalToolNames} is provided, only responses from those tools are
     *       extracted; when omitted, tool responses are extracted whenever they contain
     *       recognized context keys ({@code "response"}, {@code "context"}, {@code "contexts"},
     *       {@code "documents"}, {@code "chunks"}, {@code "results"}, {@code "text"},
     *       {@code "content"}) or when no {@link GroundingMetadata} chunks were present.</li>
     * </ol>
     *
     * @param events             the ADK events emitted during a run (may be null or empty)
     * @param retrievalToolNames optional names of retrieval tools to filter {@link FunctionResponse}s by
     * @return an immutable list of retrieved context strings in order
     */
    public static List<String> extractTexts(List<Event> events, String... retrievalToolNames) {
        if (events == null || events.isEmpty()) {
            return List.of();
        }
        List<Event> cleanEvents = nonPartialEvents(events);
        List<String> contexts = new ArrayList<>();

        for (Event event : cleanEvents) {
            if (event.groundingMetadata().isPresent()) {
                contexts.addAll(extractTexts(event.groundingMetadata().get()));
            }
        }

        Set<String> allowedTools = new LinkedHashSet<>();
        if (retrievalToolNames != null) {
            Arrays.stream(retrievalToolNames)
                    .filter(Objects::nonNull)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .forEach(allowedTools::add);
        }

        boolean hasExplicitToolFilter = !allowedTools.isEmpty();
        boolean hadGroundingChunks = !contexts.isEmpty();

        for (Event event : cleanEvents) {
            List<FunctionResponse> responses = event.functionResponses();
            if (responses == null || responses.isEmpty()) {
                continue;
            }
            for (FunctionResponse response : responses) {
                if (response == null || response.response().isEmpty()) {
                    continue;
                }
                String toolName = response.name().orElse("");
                if (hasExplicitToolFilter && !allowedTools.contains(toolName)) {
                    continue;
                }
                Map<String, Object> responseMap = response.response().get();
                boolean fallbackToWholeMap =
                        hasExplicitToolFilter || (!hadGroundingChunks && isImplicitRagToolName(toolName));
                List<String> extracted = extractContextStringsFromMap(responseMap, fallbackToWholeMap);
                contexts.addAll(extracted);
            }
        }

        return List.copyOf(contexts);
    }

    /**
     * Extracts retrieved context strings from a single GenAI {@link GroundingMetadata}.
     *
     * @param metadata the grounding metadata (may be null)
     * @return an immutable list of retrieved context strings
     */
    public static List<String> extractTexts(GroundingMetadata metadata) {
        if (metadata == null || metadata.groundingChunks().isEmpty()) {
            return List.of();
        }
        List<String> texts = new ArrayList<>();
        for (GroundingChunk chunk : metadata.groundingChunks().get()) {
            if (chunk == null) {
                continue;
            }
            if (chunk.retrievedContext().isPresent()) {
                GroundingChunkRetrievedContext rc = chunk.retrievedContext().get();
                if (rc.text().isPresent() && !rc.text().get().isBlank()) {
                    texts.add(rc.text().get());
                    continue;
                }
                if (rc.ragChunk().isPresent()
                        && rc.ragChunk().get().text().isPresent()
                        && !rc.ragChunk().get().text().get().isBlank()) {
                    texts.add(rc.ragChunk().get().text().get());
                    continue;
                }
                if (rc.title().isPresent() && !rc.title().get().isBlank()) {
                    texts.add(rc.title().get());
                }
            } else if (chunk.web().isPresent()) {
                GroundingChunkWeb web = chunk.web().get();
                String title = web.title().orElse("");
                String uri = web.uri().orElse("");
                if (!title.isBlank() && !uri.isBlank()) {
                    texts.add(title + " (" + uri + ")");
                } else if (!title.isBlank()) {
                    texts.add(title);
                } else if (!uri.isBlank()) {
                    texts.add(uri);
                }
            }
        }
        return List.copyOf(texts);
    }

    // -------------------------------------------------------------------------
    // Agent trace & tool-call extraction
    // -------------------------------------------------------------------------

    /**
     * Runs an ADK {@link Runner} for the given {@code input} in an isolated session and
     * converts the emitted {@link Event} stream into a Dokimos {@link AgentTrace}.
     *
     * @param runner the ADK runner (must not be null)
     * @param input  the user input message (must not be null)
     * @return the extracted AgentTrace
     */
    public static AgentTrace toAgentTrace(Runner runner, String input) {
        Objects.requireNonNull(runner, "runner must not be null");
        Objects.requireNonNull(input, "input must not be null");
        long startNanos = System.nanoTime();
        List<Event> events = runEvents(runner, input);
        long latencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        AgentTrace base = toAgentTrace(events);
        AgentTrace.Builder builder =
                AgentTrace.builder().toolCalls(base.toolCalls()).finalResponse(base.finalResponse());
        base.reasoningSteps().forEach(builder::addReasoningStep);
        base.metadata().forEach(builder::metadata);
        builder.metadata("latencyMs", latencyMs);
        return builder.build();
    }

    /**
     * Runs an ADK {@link Node} (such as a {@link BaseAgent} or {@link Workflow}) for the given
     * {@code input} and converts the emitted {@link Event} stream into a Dokimos
     * {@link AgentTrace}.
     *
     * @param node  the ADK node or agent (must not be null)
     * @param input the user input message (must not be null)
     * @return the extracted AgentTrace
     */
    public static AgentTrace toAgentTrace(Node node, String input) {
        Objects.requireNonNull(node, "node must not be null");
        Objects.requireNonNull(input, "input must not be null");
        return toAgentTrace(runnerFor(node), input);
    }

    /**
     * Converts the events recorded in an ADK {@link Session} into a Dokimos {@link AgentTrace}.
     *
     * @param session the ADK session (may be null)
     * @return the extracted AgentTrace, or an empty trace if the session has no events
     */
    public static AgentTrace toAgentTrace(Session session) {
        if (session == null || session.events() == null) {
            return AgentTrace.builder().finalResponse("").build();
        }
        return toAgentTrace(session.events());
    }

    /**
     * Converts a sequence of ADK {@link Event}s into a Dokimos {@link AgentTrace},
     * folding {@link FunctionCall} and {@link FunctionResponse} pairs into {@link ToolCall}s,
     * extracting model thought parts as reasoning steps, and capturing the final assistant
     * response text.
     *
     * @param events the ADK events in chronological order (may be null or empty)
     * @return the extracted AgentTrace
     */
    public static AgentTrace toAgentTrace(List<Event> events) {
        if (events == null || events.isEmpty()) {
            return AgentTrace.builder().finalResponse("").build();
        }

        List<Event> cleanEvents = nonPartialEvents(events);
        AgentTrace.Builder builder = AgentTrace.builder().toolCalls(toToolCalls(cleanEvents));

        String modelVersion = null;
        int promptTokens = 0;
        int candidatesTokens = 0;
        int thoughtsTokens = 0;
        List<String> visitedNodes = new ArrayList<>();
        String lastVisitedPath = null;
        Map<String, List<Object>> routes = new LinkedHashMap<>();
        Map<String, Object> nodeOutputs = new LinkedHashMap<>();
        Object rootOutput = null;

        for (Event event : cleanEvents) {
            for (String thought : extractThoughtTexts(event)) {
                builder.addReasoningStep(thought);
            }
            if (modelVersion == null
                    && event.modelVersion().isPresent()
                    && !event.modelVersion().get().isBlank()) {
                modelVersion = event.modelVersion().get();
            }
            if (event.usageMetadata().isPresent()) {
                GenerateContentResponseUsageMetadata u = event.usageMetadata().get();
                promptTokens += u.promptTokenCount().orElse(0);
                candidatesTokens += u.candidatesTokenCount().orElse(0);
                thoughtsTokens += u.thoughtsTokenCount().orElse(0);
            }
            if (event.nodeInfo().isPresent()) {
                NodeInfo info = event.nodeInfo().get();
                String path = info.path();
                String nodeName = info.name().orElse("");
                if (!path.isBlank() && !nodeName.isBlank() && !path.equals(lastVisitedPath)) {
                    visitedNodes.add(nodeName);
                    lastVisitedPath = path;
                }
                if (!isUserTextEvent(event) && !info.outputFor().isEmpty()) {
                    Object outputValue = extractNodeOutputValue(event, info);
                    if (outputValue != null) {
                        String key = !nodeName.isBlank() ? nodeName : (!path.isBlank() ? path : event.author());
                        if (key != null && !key.isBlank()) {
                            nodeOutputs.put(key, outputValue);
                        }
                    }
                    if (hasRootOutputTarget(event)
                            && event.output().isPresent()
                            && !(event.output().get() instanceof Content)) {
                        rootOutput = event.output().get();
                    }
                }
            }
            if (event.actions() != null && event.actions().route().isPresent()) {
                List<Route> emittedRoutes = event.actions().route().get();
                if (!emittedRoutes.isEmpty()) {
                    String routeNode = event.nodeInfo()
                            .flatMap(NodeInfo::name)
                            .filter(s -> !s.isBlank())
                            .orElseGet(() ->
                                    event.author() != null && !event.author().isBlank() ? event.author() : "unknown");
                    List<Object> scalars = routes.computeIfAbsent(routeNode, k -> new ArrayList<>());
                    for (Route r : emittedRoutes) {
                        Object scalar = unwrapRouteValue(r);
                        if (scalar != null) {
                            scalars.add(scalar);
                        }
                    }
                }
            }
        }

        if (modelVersion != null) {
            builder.metadata("modelVersion", modelVersion);
        }
        if (promptTokens > 0) {
            builder.metadata("promptTokenCount", promptTokens);
        }
        if (candidatesTokens > 0) {
            builder.metadata("candidatesTokenCount", candidatesTokens);
        }
        if (thoughtsTokens > 0) {
            builder.metadata("thoughtsTokenCount", thoughtsTokens);
        }
        if (!visitedNodes.isEmpty()) {
            builder.metadata("visitedNodes", List.copyOf(visitedNodes));
        }
        if (!routes.isEmpty()) {
            Map<String, List<Object>> immutableRoutes = new LinkedHashMap<>();
            routes.forEach((k, v) -> immutableRoutes.put(k, List.copyOf(v)));
            builder.metadata("routes", Collections.unmodifiableMap(immutableRoutes));
        }
        if (!nodeOutputs.isEmpty()) {
            builder.metadata("nodeOutputs", Collections.unmodifiableMap(nodeOutputs));
        }
        if (rootOutput != null) {
            builder.metadata("output", rootOutput);
        }

        String finalResponse = extractFinalResponse(cleanEvents);
        return builder.finalResponse(finalResponse).build();
    }

    /**
     * Extracts {@link ToolCall}s in chronological order from a sequence of ADK {@link Event}s.
     * <p>
     * Each model event containing {@link FunctionCall}s is matched against the
     * {@link FunctionResponse}s in the current turn window (up to the next event containing
     * {@link FunctionCall}s), first by call {@code id} when present and non-empty, and then
     * by tool {@code name} in order for calls without an {@code id}. When a call gets a second
     * response, for example after an approval, the last one counts.
     * <p>
     * A call that waits for an approval, a sign-in or a later answer has {@code "pending"} set to
     * {@code true} in its metadata instead of {@code "error"}. The function calls that ADK adds
     * itself to ask the user are left out.
     *
     * @param events the ADK events in chronological order (may be null or empty)
     * @return the extracted tool calls in order, never null
     */
    public static List<ToolCall> toToolCalls(List<Event> events) {
        if (events == null || events.isEmpty()) {
            return List.of();
        }

        List<Event> cleanEvents = nonPartialEvents(events);
        boolean[][] usedResponse = new boolean[cleanEvents.size()][];
        for (int i = 0; i < cleanEvents.size(); i++) {
            List<FunctionResponse> responses = cleanEvents.get(i).functionResponses();
            usedResponse[i] = new boolean[responses != null ? responses.size() : 0];
        }
        Map<String, List<Integer>> eventsById = eventsById(cleanEvents);

        List<ToolCall> result = new ArrayList<>();
        for (int i = 0; i < cleanEvents.size(); i++) {
            Event event = cleanEvents.get(i);
            List<FunctionCall> calls = event.functionCalls();
            if (calls == null || calls.isEmpty()) {
                continue;
            }
            for (FunctionCall call : calls) {
                if (call == null || isRequestToUser(call)) {
                    continue;
                }
                String name = call.name().orElse("");
                if (name.isBlank()) {
                    continue;
                }
                String callId = call.id().orElse("");
                FunctionResponse matchedResponse = null;
                Event responseEvent = null;

                // 1. Match by non-empty call ID across subsequent events (handles parallel branches).
                // The last response wins, unless another call uses the same ID.
                if (!callId.isBlank()) {
                    boolean sharedId = calls.stream()
                                    .filter(other -> other != null
                                            && callId.equals(other.id().orElse("")))
                                    .count()
                            > 1;
                    for (int j : eventsById.getOrDefault(callId, List.of())) {
                        if (j < i) {
                            continue;
                        }
                        if (sharedId && matchedResponse != null) {
                            break;
                        }
                        Event next = cleanEvents.get(j);
                        if (j > i && hasCall(next, callId)) {
                            if (sameExecutionStream(event, next)) {
                                break;
                            }
                            sharedId = true;
                            continue;
                        }
                        List<FunctionResponse> responses = next.functionResponses();
                        if (responses == null || responses.isEmpty()) {
                            continue;
                        }
                        for (int r = 0; r < responses.size(); r++) {
                            if (usedResponse[j][r]) {
                                continue;
                            }
                            FunctionResponse candidate = responses.get(r);
                            if (candidate != null
                                    && callId.equals(candidate.id().orElse(""))) {
                                matchedResponse = candidate;
                                responseEvent = next;
                                usedResponse[j][r] = true;
                                break;
                            }
                        }
                    }
                }

                // 2. Fallback: match by tool name within the same execution stream up to its next call
                if (matchedResponse == null) {
                    for (int j = i; j < cleanEvents.size() && matchedResponse == null; j++) {
                        Event next = cleanEvents.get(j);
                        if (j > i
                                && next.functionCalls() != null
                                && !next.functionCalls().isEmpty()
                                && sameExecutionStream(event, next)) {
                            break;
                        }
                        List<FunctionResponse> responses = next.functionResponses();
                        if (responses == null || responses.isEmpty()) {
                            continue;
                        }
                        for (int r = 0; r < responses.size(); r++) {
                            if (usedResponse[j][r]) {
                                continue;
                            }
                            FunctionResponse candidate = responses.get(r);
                            if (candidate != null
                                    && name.equals(candidate.name().orElse(""))
                                    && (callId.isBlank()
                                            || candidate.id().orElse("").isBlank())) {
                                matchedResponse = candidate;
                                responseEvent = next;
                                usedResponse[j][r] = true;
                                break;
                            }
                        }
                    }
                }

                result.add(toToolCall(call, matchedResponse, event, isPending(callId, event, responseEvent)));
            }
        }

        return List.copyOf(result);
    }

    /**
     * Converts a single ADK / GenAI {@link FunctionCall} and its optional
     * {@link FunctionResponse} into a Dokimos {@link ToolCall}.
     * <p>
     * When {@code response} is non-null and carries a response map, the map is serialized
     * as compact JSON so both {@link ToolCall#resultAs(Class)} and
     * {@code ToolErrorEvaluator} (which inspects top-level {@code "error"} fields) work
     * seamlessly.
     *
     * @param call     the function call (must not be null)
     * @param response the matching function response (may be null)
     * @return the Dokimos ToolCall
     */
    public static ToolCall toToolCall(FunctionCall call, FunctionResponse response) {
        Objects.requireNonNull(call, "call must not be null");
        return toToolCall(call, response, null, false);
    }

    // -------------------------------------------------------------------------
    // Tool definitions
    // -------------------------------------------------------------------------

    /**
     * Extracts {@link ToolDefinition}s from an ADK {@link Node} (including sub-agents and
     * {@link Workflow} nodes), deduplicating by tool name while preserving first-seen order.
     *
     * @param node the ADK node or agent (may be null)
     * @return the Dokimos tool definitions, or an empty list
     */
    public static List<ToolDefinition> toToolDefinitions(Node node) {
        if (node == null) {
            return List.of();
        }
        return toToolDefinitions(collectTools(node));
    }

    /**
     * Converts a list of ADK {@link BaseTool}s into Dokimos {@link ToolDefinition}s,
     * deduplicating by tool name while preserving first-seen order.
     *
     * @param tools the ADK tools (may be null or empty)
     * @return the Dokimos tool definitions, or an empty list
     */
    public static List<ToolDefinition> toToolDefinitions(List<? extends BaseTool> tools) {
        if (tools == null || tools.isEmpty()) {
            return List.of();
        }
        Map<String, ToolDefinition> byName = new LinkedHashMap<>();
        for (BaseTool tool : tools) {
            if (tool != null) {
                ToolDefinition def = toToolDefinition(tool);
                byName.putIfAbsent(def.name(), def);
            }
        }
        return List.copyOf(byName.values());
    }

    /**
     * Converts a single ADK {@link BaseTool} into a Dokimos {@link ToolDefinition}.
     * Uses {@link BaseTool#declaration()} when present, falling back to
     * {@link BaseTool#name()} and {@link BaseTool#description()} with an empty object schema.
     *
     * @param tool the ADK tool (must not be null)
     * @return the Dokimos ToolDefinition
     */
    public static ToolDefinition toToolDefinition(BaseTool tool) {
        Objects.requireNonNull(tool, "tool must not be null");
        Optional<FunctionDeclaration> declOpt = tool.declaration();
        if (declOpt.isPresent()) {
            FunctionDeclaration decl = declOpt.get();
            String name = decl.name().filter(s -> !s.isBlank()).orElse(tool.name());
            String description = decl.description().filter(s -> !s.isBlank()).orElse(tool.description());
            Map<String, Object> schema = extractSchemaFromDeclaration(decl);
            return ToolDefinition.of(name, description != null ? description : "", schema);
        }
        return ToolDefinition.of(
                tool.name(),
                tool.description() != null ? tool.description() : "",
                Map.of("type", "object", "properties", Map.of()));
    }

    /**
     * Converts an ADK / GenAI {@link FunctionDeclaration} into a Dokimos {@link ToolDefinition}.
     *
     * @param declaration the function declaration (must not be null)
     * @return the Dokimos ToolDefinition
     */
    public static ToolDefinition toToolDefinition(FunctionDeclaration declaration) {
        Objects.requireNonNull(declaration, "declaration must not be null");
        String name = declaration.name().orElse("");
        String description = declaration.description().orElse("");
        Map<String, Object> schema = extractSchemaFromDeclaration(declaration);
        return ToolDefinition.of(name, description, schema);
    }

    /**
     * Converts a GenAI {@link Schema} into a standard JSON Schema {@code Map<String, Object>}
     * with lowercase type names ({@code "object"}, {@code "string"}, {@code "integer"},
     * {@code "number"}, {@code "boolean"}, {@code "array"}) expected by Dokimos tool evaluators.
     *
     * @param schema the GenAI Schema (may be null)
     * @return a JSON Schema map, or an empty map if {@code schema} is null
     */
    public static Map<String, Object> toSchemaMap(Schema schema) {
        if (schema == null) {
            return Map.of();
        }
        Map<String, Object> map = new LinkedHashMap<>();

        if (schema.type().isPresent()) {
            Type type = schema.type().get();
            String typeName = type.toString().toLowerCase(Locale.ROOT);
            if (!typeName.isBlank() && !"type_unspecified".equals(typeName)) {
                map.put("type", typeName);
            }
        }

        if (schema.title().isPresent() && !schema.title().get().isBlank()) {
            map.put("title", schema.title().get());
        }

        if (schema.description().isPresent() && !schema.description().get().isBlank()) {
            map.put("description", schema.description().get());
        }

        if (schema.format().isPresent() && !schema.format().get().isBlank()) {
            map.put("format", schema.format().get());
        }

        if (schema.pattern().isPresent() && !schema.pattern().get().isBlank()) {
            map.put("pattern", schema.pattern().get());
        }

        if (schema.nullable().isPresent()) {
            map.put("nullable", schema.nullable().get());
        }

        if (schema.default_().isPresent()) {
            map.put("default", schema.default_().get());
        }

        if (schema.enum_().isPresent() && !schema.enum_().get().isEmpty()) {
            map.put("enum", List.copyOf(schema.enum_().get()));
        }

        if (schema.minimum().isPresent()) {
            map.put("minimum", schema.minimum().get());
        }

        if (schema.maximum().isPresent()) {
            map.put("maximum", schema.maximum().get());
        }

        if (schema.minItems().isPresent()) {
            map.put("minItems", schema.minItems().get());
        }

        if (schema.maxItems().isPresent()) {
            map.put("maxItems", schema.maxItems().get());
        }

        if (schema.minLength().isPresent()) {
            map.put("minLength", schema.minLength().get());
        }

        if (schema.maxLength().isPresent()) {
            map.put("maxLength", schema.maxLength().get());
        }

        if (schema.minProperties().isPresent()) {
            map.put("minProperties", schema.minProperties().get());
        }

        if (schema.maxProperties().isPresent()) {
            map.put("maxProperties", schema.maxProperties().get());
        }

        if (schema.properties().isPresent() && !schema.properties().get().isEmpty()) {
            Map<String, Object> props = new LinkedHashMap<>();
            for (Map.Entry<String, Schema> entry : schema.properties().get().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    props.put(entry.getKey(), toSchemaMap(entry.getValue()));
                }
            }
            map.put("properties", Collections.unmodifiableMap(props));
            map.putIfAbsent("type", "object");
        }

        if (schema.required().isPresent() && !schema.required().get().isEmpty()) {
            map.put("required", List.copyOf(schema.required().get()));
        }

        if (schema.items().isPresent()) {
            map.put("items", toSchemaMap(schema.items().get()));
            map.putIfAbsent("type", "array");
        }

        if (schema.anyOf().isPresent() && !schema.anyOf().get().isEmpty()) {
            List<Map<String, Object>> anyOfList = schema.anyOf().get().stream()
                    .filter(Objects::nonNull)
                    .map(AdkSupport::toSchemaMap)
                    .toList();
            map.put("anyOf", anyOfList);
        }

        return Collections.unmodifiableMap(map);
    }

    // -------------------------------------------------------------------------
    // Multi-turn ConversationTrajectory & ConversationalApplication
    // -------------------------------------------------------------------------

    /**
     * Converts the events recorded in an ADK {@link Session} into a multi-turn
     * {@link ConversationTrajectory}.
     *
     * @param session the ADK session (may be null)
     * @return the extracted ConversationTrajectory
     */
    public static ConversationTrajectory toConversationTrajectory(Session session) {
        return toConversationTrajectory(session, "");
    }

    /**
     * Converts the events recorded in an ADK {@link Session} into a multi-turn
     * {@link ConversationTrajectory} with the given {@code scenario} description.
     *
     * @param session  the ADK session (may be null)
     * @param scenario the scenario description (may be null)
     * @return the extracted ConversationTrajectory
     */
    public static ConversationTrajectory toConversationTrajectory(Session session, String scenario) {
        if (session == null || session.events() == null) {
            return ConversationTrajectory.builder()
                    .scenario(scenario != null ? scenario : "")
                    .build();
        }
        return toConversationTrajectory(session.events(), scenario);
    }

    /**
     * Converts a chronological list of ADK {@link Event}s into a multi-turn
     * {@link ConversationTrajectory}.
     * <p>
     * User text events become {@link Message#user(String)} turns, and all subsequent model
     * and tool events up to the next user text event are folded into a single
     * {@link Message#assistant(String, List)} turn carrying the assistant's final reply for
     * that turn and all {@link ToolCall}s (with matched results) executed during that turn.
     *
     * @param events the ADK events in chronological order (may be null or empty)
     * @return the extracted ConversationTrajectory
     */
    public static ConversationTrajectory toConversationTrajectory(List<Event> events) {
        return toConversationTrajectory(events, "");
    }

    /**
     * Converts a chronological list of ADK {@link Event}s into a multi-turn
     * {@link ConversationTrajectory} with the given {@code scenario} description.
     *
     * @param events   the ADK events in chronological order (may be null or empty)
     * @param scenario the scenario description (may be null)
     * @return the extracted ConversationTrajectory
     */
    public static ConversationTrajectory toConversationTrajectory(List<Event> events, String scenario) {
        ConversationTrajectory.Builder builder =
                ConversationTrajectory.builder().scenario(scenario != null ? scenario : "");
        if (events == null || events.isEmpty()) {
            return builder.build();
        }

        List<Event> cleanEvents = nonPartialEvents(events);
        List<Event> currentAssistantTurnEvents = new ArrayList<>();

        for (Event event : cleanEvents) {
            if (isUserTextEvent(event)) {
                if (!currentAssistantTurnEvents.isEmpty()) {
                    appendAssistantTurnMessage(builder, currentAssistantTurnEvents);
                    currentAssistantTurnEvents.clear();
                }
                builder.userMessage(extractNonThoughtText(event));
            } else {
                currentAssistantTurnEvents.add(event);
            }
        }

        if (!currentAssistantTurnEvents.isEmpty()) {
            appendAssistantTurnMessage(builder, currentAssistantTurnEvents);
        }

        return builder.build();
    }

    /**
     * Adapts an ADK {@link Runner} as a Dokimos {@link ConversationalApplication} suitable
     * for driving multi-turn simulations with {@code ConversationSimulator}.
     * <p>
     * Each call to {@link ConversationalApplication#respond(ConversationTrajectory)} sends
     * the new user message(s) from the trajectory to a session managed by the runner and
     * returns a {@link Message#assistant(String, List)} containing both the assistant's text
     * response and any {@link ToolCall}s executed on that turn. When a new trajectory is
     * started on the same {@link ConversationalApplication} instance, a fresh ADK session ID
     * is automatically allocated.
     *
     * @param runner the ADK runner (must not be null)
     * @return a ConversationalApplication backed by the runner
     */
    public static ConversationalApplication asConversationalApp(Runner runner) {
        Objects.requireNonNull(runner, "runner must not be null");
        AtomicReference<String> sessionIdRef =
                new AtomicReference<>(UUID.randomUUID().toString());
        AtomicInteger processedUserMessages = new AtomicInteger(0);
        AtomicReference<String> firstUserMessageRef = new AtomicReference<>(null);
        return trajectory -> {
            if (trajectory == null || trajectory.userMessages().isEmpty()) {
                return Message.assistant("");
            }
            List<Message> userMessages = trajectory.userMessages();
            String firstContent = userMessages.get(0).content();
            int prevProcessed = processedUserMessages.get();
            if (prevProcessed > 0
                    && (userMessages.size() <= prevProcessed
                            || !Objects.equals(firstUserMessageRef.get(), firstContent))) {
                sessionIdRef.set(UUID.randomUUID().toString());
                processedUserMessages.set(0);
            }
            firstUserMessageRef.set(firstContent);
            int startIndex = processedUserMessages.get();
            if (startIndex >= userMessages.size()) {
                startIndex = userMessages.size() - 1;
            }
            String activeSessionId = sessionIdRef.get();
            List<Event> lastTurnEvents = List.of();
            for (int i = startIndex; i < userMessages.size(); i++) {
                lastTurnEvents = runEventsInSession(
                        runner,
                        DEFAULT_USER_ID,
                        activeSessionId,
                        userMessages.get(i).content());
                processedUserMessages.set(i + 1);
            }
            AgentTrace trace = toAgentTrace(lastTurnEvents);
            return Message.assistant(trace.finalResponse(), trace.toolCalls());
        };
    }

    /**
     * Adapts an ADK {@link Node} (such as a {@link BaseAgent} or {@link Workflow}) as a Dokimos
     * {@link ConversationalApplication}.
     *
     * @param node the ADK node or agent (must not be null)
     * @return a ConversationalApplication backed by the node
     */
    public static ConversationalApplication asConversationalApp(Node node) {
        Objects.requireNonNull(node, "node must not be null");
        return asConversationalApp(runnerFor(node));
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private static final List<String> RECOGNIZED_CONTEXT_KEYS =
            List.of("response", "context", "contexts", "documents", "chunks", "results", "text", "content");

    private static Map<String, Object> buildRagOutputMap(
            List<Event> events, String outputKey, String contextKey, String... retrievalToolNames) {
        AgentTrace trace = toAgentTrace(events);
        Map<String, Object> outputs = new LinkedHashMap<>(trace.toOutputMap());
        if (!OUTPUT_KEY.equals(outputKey)) {
            outputs.remove(OUTPUT_KEY);
        }
        outputs.put(outputKey, trace.finalResponse());
        outputs.put(contextKey, extractTexts(events, retrievalToolNames));
        return Map.copyOf(outputs);
    }

    private static boolean isImplicitRagToolName(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        String lower = toolName.toLowerCase(Locale.ROOT);
        return lower.contains("rag")
                || lower.contains("retriev")
                || lower.contains("search")
                || lower.contains("knowledge")
                || lower.contains("doc");
    }

    static boolean isErrorMap(Map<String, Object> map) {
        if (map == null || map.isEmpty()) {
            return false;
        }
        for (String key : ERROR_KEYS) {
            if (ToolErrors.isErrorValue(map.get(key))) {
                return true;
            }
        }
        if (ToolErrors.isSet(map.get("isError")) || ToolErrors.isSet(map.get("is_error"))) {
            return true;
        }
        Object status = map.get("status");
        return (status != null && "error".equalsIgnoreCase(status.toString()))
                || RETRY_PLUGIN_RESPONSE_TYPE.equals(map.get("response_type"));
    }

    /**
     * Returns whether ADK added this function call itself to ask the user for something. A model can
     * call a tool with the name {@code adk_request_input} too, but only ADK sends an interrupt ID.
     */
    static boolean isRequestToUser(FunctionCall call) {
        String name = call.name().orElse("");
        return name.equals("adk_request_confirmation")
                || name.equals("adk_request_credential")
                || (name.equals(RequestInput.FUNCTION_CALL_NAME)
                        && call.args().orElse(Map.of()).containsKey("interruptId"));
    }

    /** Returns whether the tool asked for an approval or a sign-in, so its response is a placeholder. */
    static boolean isWaitingForUser(EventActions actions, String callId) {
        return actions != null
                && (actions.requestedToolConfirmations().containsKey(callId)
                        || actions.requestedAuthConfigs().containsKey(callId));
    }

    private static boolean isPending(String callId, Event callEvent, Event responseEvent) {
        if (responseEvent != null) {
            return isWaitingForUser(responseEvent.actions(), callId);
        }
        return callEvent.longRunningToolIds().orElse(Set.of()).contains(callId);
    }

    /** Maps each call ID to the positions of the events that have a call or a response with it. */
    private static Map<String, List<Integer>> eventsById(List<Event> events) {
        Map<String, List<Integer>> positions = new HashMap<>();
        for (int i = 0; i < events.size(); i++) {
            Set<String> ids = new HashSet<>();
            if (events.get(i).functionCalls() != null) {
                events.get(i).functionCalls().stream()
                        .filter(Objects::nonNull)
                        .forEach(call -> ids.add(call.id().orElse("")));
            }
            if (events.get(i).functionResponses() != null) {
                events.get(i).functionResponses().stream()
                        .filter(Objects::nonNull)
                        .forEach(response -> ids.add(response.id().orElse("")));
            }
            for (String id : ids) {
                positions.computeIfAbsent(id, key -> new ArrayList<>()).add(i);
            }
        }
        return positions;
    }

    private static boolean hasCall(Event event, String callId) {
        return event.functionCalls() != null
                && event.functionCalls().stream()
                        .anyMatch(call -> callId.equals(call.id().orElse("")));
    }

    static Runner runnerFor(Node node) {
        Node target = node instanceof NodeViewAgent nva ? nva.node() : node;
        if (target instanceof BaseAgent agent) {
            return new InMemoryRunner(agent);
        }
        return Runner.builder()
                .app(App.builder().name(DEFAULT_APP_NAME).rootNode(target).build())
                .build();
    }

    static List<BaseTool> collectTools(Node node) {
        if (node == null) {
            return List.of();
        }
        Map<String, BaseTool> byName = new LinkedHashMap<>();
        for (LlmAgent agent : collectLlmAgents(node)) {
            try {
                List<BaseTool> tools = agent.tools().blockingGet();
                if (tools != null) {
                    for (BaseTool tool : tools) {
                        if (tool != null && tool.name() != null && !tool.name().isBlank()) {
                            byName.putIfAbsent(tool.name(), tool);
                        }
                    }
                }
            } catch (Exception ignored) {
                // Best-effort extraction
            }
        }
        return List.copyOf(byName.values());
    }

    static List<LlmAgent> collectLlmAgents(Node node) {
        List<LlmAgent> agents = new ArrayList<>();
        collectLlmAgentsRecursive(node, agents, Collections.newSetFromMap(new IdentityHashMap<>()));
        return agents;
    }

    private static void collectLlmAgentsRecursive(Node node, List<LlmAgent> agents, Set<Node> visited) {
        if (node == null || !visited.add(node)) {
            return;
        }
        if (node instanceof NodeViewAgent nva) {
            collectLlmAgentsRecursive(nva.node(), agents, visited);
            return;
        }
        if (node instanceof LlmAgent llmAgent) {
            agents.add(llmAgent);
        }
        if (node instanceof BaseAgent agent && agent.subAgents() != null) {
            for (BaseAgent sub : agent.subAgents()) {
                collectLlmAgentsRecursive(sub, agents, visited);
            }
        }
        if (node instanceof Workflow workflow && workflow.edges() != null) {
            for (Edge edge : workflow.edges()) {
                if (edge != null) {
                    collectLlmAgentsRecursive(edge.from(), agents, visited);
                    collectLlmAgentsRecursive(edge.to(), agents, visited);
                }
            }
        }
    }

    static String resolveModelId(Runner runner) {
        if (runner == null) {
            return null;
        }
        Optional<Node> nodeOpt = runner.node();
        Node root = (nodeOpt != null && nodeOpt.isPresent()) ? nodeOpt.get() : runner.agent();
        return resolveModelId(root);
    }

    static String resolveModelId(Node node) {
        return resolveModelIdRecursive(node, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static String resolveModelIdRecursive(Node node, Set<Node> visited) {
        if (node == null || !visited.add(node)) {
            return null;
        }
        if (node instanceof NodeViewAgent nva) {
            return resolveModelIdRecursive(nva.node(), visited);
        }
        if (node instanceof LlmAgent llmAgent) {
            Optional<Model> modelOpt = llmAgent.model();
            if (modelOpt.isPresent()) {
                Model m = modelOpt.get();
                if (m.modelName().isPresent() && !m.modelName().get().isBlank()) {
                    return m.modelName().get();
                }
                if (m.model().isPresent()
                        && m.model().get().model() != null
                        && !m.model().get().model().isBlank()) {
                    return m.model().get().model();
                }
            }
        }
        if (node instanceof BaseAgent agent && agent.subAgents() != null) {
            for (BaseAgent sub : agent.subAgents()) {
                String subModel = resolveModelIdRecursive(sub, visited);
                if (subModel != null) {
                    return subModel;
                }
            }
        }
        if (node instanceof Workflow workflow && workflow.edges() != null) {
            for (Edge edge : workflow.edges()) {
                if (edge != null) {
                    String fromModel = resolveModelIdRecursive(edge.from(), visited);
                    if (fromModel != null) {
                        return fromModel;
                    }
                    String toModel = resolveModelIdRecursive(edge.to(), visited);
                    if (toModel != null) {
                        return toModel;
                    }
                }
            }
        }
        return null;
    }

    private static String extractInput(Example example) {
        if (example == null) {
            return "";
        }
        Object raw = example.inputs().get(INPUT_KEY);
        if (raw != null) {
            return raw.toString();
        }
        String input = example.input();
        return input != null ? input : "";
    }

    private static List<String> extractContextStringsFromMap(
            Map<String, Object> responseMap, boolean fallbackToWholeMap) {
        if (responseMap == null || responseMap.isEmpty()) {
            return List.of();
        }
        List<String> extracted = new ArrayList<>();
        for (String key : RECOGNIZED_CONTEXT_KEYS) {
            if (responseMap.containsKey(key)) {
                collectStrings(responseMap.get(key), extracted);
            }
        }
        if (!extracted.isEmpty()) {
            return extracted;
        }
        if (fallbackToWholeMap) {
            try {
                extracted.add(OBJECT_MAPPER.writeValueAsString(responseMap));
            } catch (Exception e) {
                extracted.add(responseMap.toString());
            }
        }
        return extracted;
    }

    private static void collectStrings(Object value, List<String> out) {
        if (value == null) {
            return;
        }
        if (value instanceof String str) {
            if (!str.isBlank()) {
                out.add(str);
            }
        } else if (value instanceof Collection<?> collection) {
            for (Object item : collection) {
                collectStrings(item, out);
            }
        } else if (value instanceof Map<?, ?> map) {
            Object text = map.get("text");
            if (text == null) {
                text = map.get("content");
            }
            if (text != null) {
                collectStrings(text, out);
            } else {
                try {
                    out.add(OBJECT_MAPPER.writeValueAsString(map));
                } catch (Exception e) {
                    out.add(map.toString());
                }
            }
        } else {
            String str = value.toString();
            if (!str.isBlank()) {
                out.add(str);
            }
        }
    }

    private static List<LlmResponse> generateResponses(BaseLlm llm, String prompt) {
        LlmRequest request = buildLlmRequest(prompt);
        Flowable<LlmResponse> flowable = llm.generateContent(request, false);
        if (flowable == null) {
            return List.of();
        }
        List<LlmResponse> responses = flowable.toList().blockingGet();
        return responses != null ? responses : List.of();
    }

    private static CompletableFuture<List<LlmResponse>> generateResponsesAsync(BaseLlm llm, String prompt) {
        try {
            LlmRequest request = buildLlmRequest(prompt);
            Flowable<LlmResponse> flowable = llm.generateContent(request, false);
            if (flowable == null) {
                return CompletableFuture.completedFuture(List.of());
            }
            return flowable.toList()
                    .toCompletionStage()
                    .toCompletableFuture()
                    .thenApply(list -> list != null ? list : List.of());
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
    }

    private static LlmRequest buildLlmRequest(String prompt) {
        String safePrompt = prompt != null ? prompt : "";
        return LlmRequest.builder()
                .contents(List.of(Content.fromParts(Part.fromText(safePrompt))))
                .build();
    }

    private static String generateText(BaseLlm llm, String prompt) {
        return extractTextFromLlmResponses(generateResponses(llm, prompt));
    }

    private static String extractTextFromLlmResponses(List<LlmResponse> responses) {
        if (responses == null || responses.isEmpty()) {
            return "";
        }
        List<LlmResponse> nonPartial = responses.stream()
                .filter(Objects::nonNull)
                .filter(r -> !r.partial().orElse(false))
                .toList();
        List<LlmResponse> candidates = nonPartial.isEmpty()
                ? responses.stream().filter(Objects::nonNull).toList()
                : nonPartial;

        StringBuilder sb = new StringBuilder();
        for (LlmResponse response : candidates) {
            if (response.content().isPresent()) {
                String text = extractNonThoughtText(response.content().get());
                if (!text.isEmpty()) {
                    sb.append(text);
                }
            }
        }
        return sb.toString();
    }

    private static CallMetrics toCallMetricsFromLlmResponses(
            List<LlmResponse> responses, long latencyMs, String modelId, PriceTable prices) {
        Integer tokensIn = null;
        Integer tokensOut = null;
        String detectedModelId = null;
        if (responses != null && !responses.isEmpty()) {
            int pSum = 0;
            int cSum = 0;
            for (LlmResponse response : responses) {
                if (response != null && !response.partial().orElse(false)) {
                    if (detectedModelId == null
                            && response.modelVersion().isPresent()
                            && !response.modelVersion().get().isBlank()) {
                        detectedModelId = response.modelVersion().get();
                    }
                    if (response.usageMetadata().isPresent()) {
                        GenerateContentResponseUsageMetadata u =
                                response.usageMetadata().get();
                        pSum += u.promptTokenCount().orElse(0);
                        cSum += u.candidatesTokenCount().orElse(0)
                                + u.thoughtsTokenCount().orElse(0);
                    }
                }
            }
            if (pSum > 0 || cSum > 0) {
                tokensIn = pSum;
                tokensOut = cSum;
            }
        }
        String effectiveModelId = (modelId != null && !modelId.isBlank()) ? modelId : detectedModelId;
        Double costUsd = (prices != null && effectiveModelId != null && tokensIn != null && tokensOut != null)
                ? prices.costUsd(effectiveModelId, tokensIn, tokensOut)
                : null;
        return new CallMetrics(tokensIn, tokensOut, costUsd, latencyMs);
    }

    private static List<Event> runEvents(Runner runner, String input) {
        return runEventsInSession(runner, DEFAULT_USER_ID, UUID.randomUUID().toString(), input);
    }

    private static List<Event> runEventsInSession(Runner runner, String userId, String sessionId, String input) {
        String safeInput = input != null ? input : "";
        Content message = Content.fromParts(Part.fromText(safeInput));
        RunConfig runConfig = RunConfig.builder().autoCreateSession(true).build();
        Flowable<Event> flowable = runner.runAsync(userId, sessionId, message, runConfig);
        if (flowable == null) {
            return List.of();
        }
        List<Event> events = flowable.toList().blockingGet();
        return events != null ? events : List.of();
    }

    private static CompletableFuture<List<Event>> runEventsAsync(Runner runner, String input) {
        try {
            String safeInput = input != null ? input : "";
            Content message = Content.fromParts(Part.fromText(safeInput));
            RunConfig runConfig = RunConfig.builder().autoCreateSession(true).build();
            Flowable<Event> flowable =
                    runner.runAsync(DEFAULT_USER_ID, UUID.randomUUID().toString(), message, runConfig);
            if (flowable == null) {
                return CompletableFuture.completedFuture(List.of());
            }
            return flowable.toList()
                    .toCompletionStage()
                    .toCompletableFuture()
                    .thenApply(list -> list != null ? list : List.of());
        } catch (Throwable t) {
            return CompletableFuture.failedFuture(t);
        }
    }

    private static List<Event> nonPartialEvents(List<Event> events) {
        if (events == null || events.isEmpty()) {
            return List.of();
        }
        List<Event> nonPartial = events.stream()
                .filter(Objects::nonNull)
                .filter(e -> !e.partial().orElse(false))
                .toList();
        return nonPartial.isEmpty() ? events.stream().filter(Objects::nonNull).toList() : nonPartial;
    }

    private static boolean sameExecutionStream(Event a, Event b) {
        String pathA = a.nodeInfo().map(NodeInfo::path).orElse("");
        String pathB = b.nodeInfo().map(NodeInfo::path).orElse("");
        if (!pathA.isBlank() || !pathB.isBlank()) {
            return Objects.equals(pathA, pathB);
        }
        String branchA = a.branch().orElse("");
        String branchB = b.branch().orElse("");
        if (!branchA.isBlank() || !branchB.isBlank()) {
            return Objects.equals(branchA, branchB);
        }
        String authorA = a.author() != null ? a.author() : "";
        String authorB = b.author() != null ? b.author() : "";
        if (!authorA.isBlank() || !authorB.isBlank()) {
            return Objects.equals(authorA, authorB);
        }
        return true;
    }

    private static ToolCall toToolCall(FunctionCall call, FunctionResponse response, Event callEvent, boolean pending) {
        String name = call.name().orElse("");
        Map<String, Object> args = call.args().orElse(Map.of());
        String result = serializeFunctionResponse(response);
        ToolCall.Builder builder = ToolCall.builder().name(name).arguments(args).result(result);
        if (call.id().isPresent() && !call.id().get().isBlank()) {
            builder.metadata("id", call.id().get());
        } else if (response != null
                && response.id().isPresent()
                && !response.id().get().isBlank()) {
            builder.metadata("id", response.id().get());
        }
        if (pending) {
            builder.metadata("pending", true);
        } else if (response != null && response.response().isPresent()) {
            builder.metadata("error", isErrorMap(response.response().get()));
        }
        if (callEvent != null) {
            if (callEvent.author() != null && !callEvent.author().isBlank()) {
                builder.metadata("author", callEvent.author());
            }
            if (callEvent.branch().isPresent() && !callEvent.branch().get().isBlank()) {
                builder.metadata("branch", callEvent.branch().get());
            }
            if (callEvent.nodeInfo().isPresent()) {
                NodeInfo info = callEvent.nodeInfo().get();
                if (!info.path().isBlank()) {
                    builder.metadata("nodePath", info.path());
                }
                if (info.name().isPresent() && !info.name().get().isBlank()) {
                    builder.metadata("nodeName", info.name().get());
                }
            }
        }
        return builder.build();
    }

    private static Object extractNodeOutputValue(Event event, NodeInfo info) {
        if (event.output().isPresent()) {
            Object out = event.output().get();
            if (out instanceof Content content) {
                String text = extractNonThoughtText(content);
                return text.isEmpty() ? null : text;
            }
            return out;
        }
        if (info.messageAsOutput()) {
            String text = extractNonThoughtText(event);
            return text.isEmpty() ? null : text;
        }
        return null;
    }

    private static Object unwrapRouteValue(Route route) {
        if (route instanceof Route.Tag tag) {
            return tag.value();
        }
        if (route instanceof Route.Num num) {
            return num.value();
        }
        if (route instanceof Route.Flag flag) {
            return flag.value();
        }
        if (route instanceof Route.Default) {
            return Route.DEFAULT_ROUTE_SENTINEL;
        }
        return route != null ? route.toString() : null;
    }

    private static String serializeFunctionResponse(FunctionResponse response) {
        if (response == null || response.response().isEmpty()) {
            return null;
        }
        Map<String, Object> responseMap = response.response().get();
        if (responseMap == null) {
            return null;
        }
        try {
            return OBJECT_MAPPER.writeValueAsString(responseMap);
        } catch (Exception e) {
            return responseMap.toString();
        }
    }

    private static List<String> extractThoughtTexts(Event event) {
        if (event == null
                || event.content().isEmpty()
                || event.content().get().parts().isEmpty()) {
            return List.of();
        }
        List<String> thoughts = new ArrayList<>();
        for (Part part : event.content().get().parts().get()) {
            if (part != null && part.thought().orElse(false) && part.text().isPresent()) {
                String text = part.text().get();
                if (!text.isBlank()) {
                    thoughts.add(text);
                }
            }
        }
        return thoughts;
    }

    private static String extractNonThoughtText(Event event) {
        if (event == null || event.content().isEmpty()) {
            return "";
        }
        return extractNonThoughtText(event.content().get());
    }

    private static String extractNonThoughtText(Content content) {
        if (content == null || content.parts().isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Part part : content.parts().get()) {
            if (part != null && !part.thought().orElse(false) && part.text().isPresent()) {
                sb.append(part.text().get());
            }
        }
        return sb.toString();
    }

    private static String extractOutputText(Event event) {
        if (event == null) {
            return "";
        }
        if (event.output().isPresent()) {
            Object out = event.output().get();
            if (out instanceof Content content) {
                return extractNonThoughtText(content);
            }
            if (out instanceof String str) {
                return str;
            }
            try {
                return OBJECT_MAPPER.writeValueAsString(out);
            } catch (Exception e) {
                return out.toString();
            }
        }
        return extractNonThoughtText(event);
    }

    private static boolean hasRootOutputTarget(Event event) {
        if (event == null || event.nodeInfo().isEmpty()) {
            return false;
        }
        for (String target : event.nodeInfo().get().outputFor()) {
            if (target != null && !target.isBlank() && target.indexOf('/') < 0) {
                return true;
            }
        }
        return false;
    }

    private static String extractFinalResponse(List<Event> cleanEvents) {
        for (int i = cleanEvents.size() - 1; i >= 0; i--) {
            Event event = cleanEvents.get(i);
            if (isUserTextEvent(event)) {
                continue;
            }
            if (hasFunctionResponsesWithoutOutput(event)) {
                continue;
            }
            if (hasRootOutputTarget(event)) {
                String text = extractOutputText(event);
                if (!text.isEmpty()) {
                    return text;
                }
            }
        }
        for (int i = cleanEvents.size() - 1; i >= 0; i--) {
            Event event = cleanEvents.get(i);
            if (isUserTextEvent(event)) {
                continue;
            }
            if (hasFunctionResponsesWithoutOutput(event)) {
                continue;
            }
            if (event.nodeInfo().isPresent()
                    && !event.nodeInfo().get().outputFor().isEmpty()) {
                String text = extractOutputText(event);
                if (!text.isEmpty()) {
                    return text;
                }
            }
        }
        for (int i = cleanEvents.size() - 1; i >= 0; i--) {
            Event event = cleanEvents.get(i);
            if (isUserTextEvent(event)) {
                continue;
            }
            if (hasFunctionResponsesWithoutOutput(event)) {
                continue;
            }
            if (event.finalResponse()) {
                String text = extractNonThoughtText(event);
                if (!text.isEmpty()) {
                    return text;
                }
            }
        }
        for (int i = cleanEvents.size() - 1; i >= 0; i--) {
            Event event = cleanEvents.get(i);
            if (isUserTextEvent(event)) {
                continue;
            }
            if (hasFunctionResponsesWithoutOutput(event)) {
                continue;
            }
            String text = extractOutputText(event);
            if (!text.isEmpty()) {
                return text;
            }
        }
        return "";
    }

    private static boolean hasFunctionResponsesWithoutOutput(Event event) {
        return event.functionResponses() != null
                && !event.functionResponses().isEmpty()
                && event.output().isEmpty();
    }

    private static boolean isUserTextEvent(Event event) {
        if (event == null) {
            return false;
        }
        if (event.functionCalls() != null && !event.functionCalls().isEmpty()) {
            return false;
        }
        if (event.functionResponses() != null && !event.functionResponses().isEmpty()) {
            return false;
        }
        String author = event.author();
        if (author != null && !author.isBlank()) {
            return "user".equalsIgnoreCase(author);
        }
        if (event.content().isPresent() && event.content().get().role().isPresent()) {
            return "user".equalsIgnoreCase(event.content().get().role().get());
        }
        return false;
    }

    private static void appendAssistantTurnMessage(ConversationTrajectory.Builder builder, List<Event> turnEvents) {
        List<ToolCall> turnToolCalls = toToolCalls(turnEvents);
        String turnText = extractFinalResponse(turnEvents);
        if (!turnText.isEmpty() || !turnToolCalls.isEmpty()) {
            builder.assistantMessage(turnText, turnToolCalls);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractSchemaFromDeclaration(FunctionDeclaration decl) {
        if (decl.parameters().isPresent()) {
            Map<String, Object> schema = toSchemaMap(decl.parameters().get());
            if (!schema.isEmpty()) {
                return schema;
            }
        }
        if (decl.parametersJsonSchema().isPresent()) {
            Object raw = decl.parametersJsonSchema().get();
            if (raw instanceof Map<?, ?> map) {
                Map<String, Object> copy = new LinkedHashMap<>();
                map.forEach((k, v) -> {
                    if (k != null) {
                        copy.put(k.toString(), v);
                    }
                });
                return Collections.unmodifiableMap(copy);
            }
            try {
                Map<String, Object> converted =
                        OBJECT_MAPPER.convertValue(raw, new TypeReference<LinkedHashMap<String, Object>>() {});
                if (converted != null && !converted.isEmpty()) {
                    return Collections.unmodifiableMap(converted);
                }
            } catch (Exception ignored) {
                // Fall through to default empty object schema
            }
        }
        return Map.of("type", "object", "properties", Map.of());
    }
}
