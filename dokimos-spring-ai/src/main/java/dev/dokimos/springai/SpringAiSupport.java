package dev.dokimos.springai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.dokimos.core.AsyncTask;
import dev.dokimos.core.CallMetrics;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.Example;
import dev.dokimos.core.JudgeLM;
import dev.dokimos.core.MeasuredTask;
import dev.dokimos.core.PriceTable;
import dev.dokimos.core.Task;
import dev.dokimos.core.TaskResult;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.content.Media;
import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.tool.execution.ToolExecutionException;
import reactor.core.publisher.Mono;

/**
 * Utilities for integrating with Spring AI.
 *
 * <p>
 * This class provides bridge methods to use Spring AI components with the
 * Dokimos
 * evaluation framework.
 *
 * <h2>Using Spring AI ChatClient as a Judge</h2>
 *
 * <pre>{@code
 * ChatClient.Builder clientBuilder = ChatClient.builder(chatModel);
 * JudgeLM judge = SpringAiSupport.asJudge(clientBuilder);
 *
 * var evaluator = FaithfulnessEvaluator.builder()
 *         .judge(judge)
 *         .build();
 * }</pre>
 *
 * <h2>Converting Spring AI Evaluation Objects</h2>
 *
 * <pre>{@code
 * // Convert Spring AI EvaluationRequest to Dokimos EvalTestCase
 * EvaluationRequest request = ...;
 * EvalTestCase testCase = SpringAiSupport.toTestCase(request);
 *
 * // Run Dokimos evaluation
 * EvalResult result = evaluator.evaluate(testCase);
 *
 * // Convert back to Spring AI EvaluationResponse
 * EvaluationResponse response = SpringAiSupport.toEvaluationResponse(result);
 * }</pre>
 *
 * <h2>Evaluating an agent that calls tools</h2>
 *
 * <pre>{@code
 * Experiment.builder()
 *     .dataset(dataset)
 *     .task(SpringAiSupport.agentTask(chatClient))
 *     .evaluators(List.of(ToolCorrectnessEvaluator.builder().build()))
 *     .build()
 *     .run();
 * }</pre>
 */
public final class SpringAiSupport {

    /**
     * Default key for the model output in evaluation results.
     */
    public static final String OUTPUT_KEY = "output";

    /**
     * Default key for additional context in evaluation results.
     */
    public static final String CONTEXT_KEY = "context";

    /**
     * Default key for reading input from dataset examples.
     */
    public static final String INPUT_KEY = "input";

    private SpringAiSupport() {}

    /**
     * Creates a {@link JudgeLM} from a Spring AI {@link ChatClient.Builder}.
     *
     * <p>
     * Use this to create judges for LLM-based evaluators like
     * {@code LLMJudgeEvaluator}, {@code FaithfulnessEvaluator}, etc.
     *
     * <p>
     * Example:
     *
     * <pre>{@code
     * ChatClient.Builder clientBuilder = ChatClient.builder(chatModel);
     * JudgeLM judge = SpringAiSupport.asJudge(clientBuilder);
     *
     * var evaluator = LLMJudgeEvaluator.builder()
     *         .judge(judge)
     *         .criteria("Is the response helpful?")
     *         .build();
     * }</pre>
     *
     * @param builder the ChatClient.Builder to use as judge
     * @return a JudgeLM that delegates to the ChatClient
     */
    public static JudgeLM asJudge(ChatClient.Builder builder) {
        ChatClient client = builder.build();
        return prompt -> {
            if (prompt == null) {
                throw new IllegalArgumentException("Prompt cannot be null");
            }
            String content = client.prompt().user(prompt).call().content();

            if (content == null) {
                throw new IllegalStateException("Judge response content was null");
            }
            return content;
        };
    }

    /**
     * Creates a {@link JudgeLM} from a Spring AI {@link ChatModel}.
     *
     * <p>
     * This is a convenience overload that accepts a ChatModel directly
     * instead of a {@link ChatClient.Builder}.
     *
     * <p>
     * Example:
     *
     * <pre>{@code
     * ChatModel chatModel = OpenAiChatModel.builder()...build();
     * JudgeLM judge = SpringAiSupport.asJudge(chatModel);
     *
     * var evaluator = FaithfulnessEvaluator.builder()
     *     .judge(judge)
     *     .build();
     * }</pre>
     *
     * @param model the ChatModel to use as judge
     * @return a JudgeLM that delegates to the ChatModel
     */
    public static JudgeLM asJudge(ChatModel model) {
        if (model == null) {
            throw new IllegalArgumentException("ChatModel cannot be null");
        }
        return asJudge(ChatClient.builder(model));
    }

    /**
     * Converts a Spring AI {@link EvaluationRequest} to a Dokimos
     * {@link EvalTestCase}.
     *
     * <p>
     * Maps the following fields:
     * <ul>
     * <li>{@code getUserText()} → input</li>
     * <li>{@code getResponseContent()} → actual output</li>
     * <li>{@code getDataList()} → context (list of document contents)</li>
     * </ul>
     *
     * <p>
     * Example:
     *
     * <pre>{@code
     * EvaluationRequest request = new EvaluationRequest(
     *         userText,
     *         retrievedDocuments,
     *         responseContent);
     *
     * EvalTestCase testCase = SpringAiSupport.toTestCase(request);
     * EvalResult result = faithfulnessEvaluator.evaluate(testCase);
     * }</pre>
     *
     * @param request the Spring AI evaluation request
     * @return an EvalTestCase containing the request data
     */
    public static EvalTestCase toTestCase(EvaluationRequest request) {
        Map<String, Object> inputs = new HashMap<>();
        inputs.put(INPUT_KEY, request.getUserText());

        Map<String, Object> actualOutputs = new HashMap<>();
        actualOutputs.put(OUTPUT_KEY, request.getResponseContent());

        // Extract context from retrieved documents
        List<Document> documents = request.getDataList();
        if (documents != null && !documents.isEmpty()) {
            List<String> contextTexts =
                    documents.stream().map(Document::getText).toList();
            actualOutputs.put(CONTEXT_KEY, contextTexts);
        }

        return new EvalTestCase(inputs, actualOutputs, Map.of(), Map.of());
    }

    /**
     * Converts a Dokimos {@link EvalResult} to a Spring AI
     * {@link EvaluationResponse}.
     *
     * <p>
     * Maps the following fields:
     * <ul>
     * <li>{@code score} -> metadata["score"] (as float)</li>
     * <li>{@code success} -> pass/fail status</li>
     * <li>{@code reason} -> the reasoning text</li>
     * <li>{@code metadata} -> preserved in response metadata</li>
     * </ul>
     *
     * <p>
     * Example:
     *
     * <pre>{@code
     * EvalResult result = evaluator.evaluate(testCase);
     * EvaluationResponse response = SpringAiSupport.toEvaluationResponse(result);
     *
     * System.out.println("Score: " + response.getMetadata().get("score"));
     * System.out.println("Passed: " + response.isPass());
     * System.out.println("Feedback: " + response.getFeedback());
     * }</pre>
     *
     * @param result the Dokimos evaluation result
     * @return an EvaluationResponse containing the result data
     */
    public static EvaluationResponse toEvaluationResponse(EvalResult result) {
        Map<String, Object> metadata = new HashMap<>(result.metadata());
        metadata.put("score", (float) result.score());

        return new EvaluationResponse(result.success(), (float) result.score(), result.reason(), metadata);
    }

    /**
     * Creates an {@link AsyncTask} that calls a Spring AI {@link ChatClient} off the calling
     * thread and writes the response under the {@link #OUTPUT_KEY default output key}.
     *
     * <p>The example's {@link dev.dokimos.core.Example#input() input} is sent as the user message.
     * The {@link ChatClient#prompt()} call is dispatched on the common {@link java.util.concurrent.ForkJoinPool}
     * via {@link CompletableFuture#supplyAsync(java.util.function.Supplier)} so the experiment's
     * async execution path can keep many calls in flight without a blocked thread per example.
     *
     * <p>Note: because the call blocks on the common pool, the experiment's {@code parallelism} bounds
     * how many invocations are launched, but the effective concurrency of the blocking HTTP call is
     * also limited by the common pool (~one less than the CPU count), which is shared process-wide.
     * For higher, isolated concurrency use {@link #asyncTask(ChatClient, java.util.concurrent.Executor)}
     * (or the four-arg overload) to run calls on a pool you control.
     *
     * <p>Example:
     * <pre>{@code
     * ChatClient client = ChatClient.builder(chatModel).build();
     * AsyncTask task = SpringAiSupport.asyncTask(client);
     *
     * Experiment.builder()
     *     .asyncTask(task)
     *     .parallelism(8)
     *     .evaluators(List.of(evaluator))
     *     .build()
     *     .run();
     * }</pre>
     *
     * @param client the ChatClient to call, never null
     * @return an AsyncTask suitable for {@code Experiment.builder().asyncTask(...)}
     * @throws IllegalArgumentException if {@code client} is null
     */
    public static AsyncTask asyncTask(ChatClient client) {
        return asyncTask(client, INPUT_KEY, OUTPUT_KEY);
    }

    /**
     * Creates an {@link AsyncTask} that calls a Spring AI {@link ChatClient} off the calling thread
     * using caller-chosen input and output keys.
     *
     * <p>Behaves like {@link #asyncTask(ChatClient)} but reads the user message from {@code inputKey}
     * and writes the response under {@code outputKey}, for datasets or evaluators that use different
     * key names.
     *
     * @param client    the ChatClient to call, never null
     * @param inputKey  the key to read the user message from the example inputs, never null
     * @param outputKey the key the response is written under in the result, never null
     * @return an AsyncTask suitable for {@code Experiment.builder().asyncTask(...)}
     * @throws IllegalArgumentException if any argument is null
     */
    public static AsyncTask asyncTask(ChatClient client, String inputKey, String outputKey) {
        return asyncTask(client, inputKey, outputKey, null);
    }

    /**
     * Creates an {@link AsyncTask} that calls a Spring AI {@link ChatClient} on the supplied
     * {@link Executor}, with default input and output keys.
     *
     * <p>Use this when you want the blocking call to run on a pool you control (sized to your desired
     * concurrency) rather than the shared common {@link java.util.concurrent.ForkJoinPool}. Pair the
     * executor's size with the experiment's {@code parallelism} for predictable throughput.
     *
     * @param client   the ChatClient to call, never null
     * @param executor the executor each blocking call runs on, never null
     * @return an AsyncTask suitable for {@code Experiment.builder().asyncTask(...)}
     * @throws IllegalArgumentException if {@code client} or {@code executor} is null
     */
    public static AsyncTask asyncTask(ChatClient client, Executor executor) {
        if (executor == null) {
            throw new IllegalArgumentException("executor cannot be null");
        }
        return asyncTask(client, INPUT_KEY, OUTPUT_KEY, executor);
    }

    /**
     * Creates an {@link AsyncTask} that calls a Spring AI {@link ChatClient} using caller-chosen input
     * and output keys, dispatching each blocking call on the supplied {@link Executor} (or the common
     * {@link java.util.concurrent.ForkJoinPool} when {@code executor} is {@code null}).
     *
     * <p>Supplying an executor lets you control and isolate concurrency: the experiment's
     * {@code parallelism} bounds in-flight invocations, and a pool sized to match gives true parallel
     * blocking calls instead of the common pool's ~CPU-count, process-wide ceiling.
     *
     * @param client    the ChatClient to call, never null
     * @param inputKey  the key to read the user message from the example inputs, never null
     * @param outputKey the key the response is written under in the result, never null
     * @param executor  the executor each blocking call runs on, or {@code null} for the common pool
     * @return an AsyncTask suitable for {@code Experiment.builder().asyncTask(...)}
     * @throws IllegalArgumentException if {@code client}, {@code inputKey}, or {@code outputKey} is null
     */
    public static AsyncTask asyncTask(ChatClient client, String inputKey, String outputKey, Executor executor) {
        if (client == null) {
            throw new IllegalArgumentException("ChatClient cannot be null");
        }
        if (inputKey == null) {
            throw new IllegalArgumentException("inputKey cannot be null");
        }
        if (outputKey == null) {
            throw new IllegalArgumentException("outputKey cannot be null");
        }
        return example -> {
            Supplier<TaskResult> call = () -> {
                Object input = example.inputs().get(inputKey);
                String content =
                        client.prompt().user(String.valueOf(input)).call().content();
                return TaskResult.of(Map.of(outputKey, content != null ? content : ""));
            };
            return executor == null
                    ? CompletableFuture.supplyAsync(call)
                    : CompletableFuture.supplyAsync(call, executor);
        };
    }

    /**
     * Adapts a Reactor {@link Mono} of {@link TaskResult} to an {@link AsyncTask}.
     *
     * <p>For reactive Spring AI pipelines: supply a function that produces a {@code Mono<TaskResult>}
     * for an example, and the resulting task converts each Mono to a {@link CompletableFuture} via
     * {@link Mono#toFuture()}.
     *
     * <p>Example:
     * <pre>{@code
     * AsyncTask task = SpringAiSupport.reactiveTask(example ->
     *     reactiveChatClient.prompt()
     *         .user(example.input())
     *         .stream()
     *         .content()
     *         .collectList()
     *         .map(parts -> TaskResult.of(Map.of("output", String.join("", parts)))));
     * }</pre>
     *
     * @param taskFunction a function producing a {@code Mono<TaskResult>} for an example, never null
     * @return an AsyncTask backed by the supplied Mono
     * @throws IllegalArgumentException if {@code taskFunction} is null
     */
    public static AsyncTask reactiveTask(Function<dev.dokimos.core.Example, Mono<TaskResult>> taskFunction) {
        if (taskFunction == null) {
            throw new IllegalArgumentException("taskFunction cannot be null");
        }
        return example -> taskFunction.apply(example).toFuture();
    }

    /**
     * Adapts a Reactor {@link Mono} of {@code String} output to an {@link AsyncTask}, wrapping the
     * emitted string under the {@link #OUTPUT_KEY default output key}.
     *
     * <p>Convenience over {@link #reactiveTask(Function)} for the common case where the reactive
     * pipeline yields the model's textual response directly. A {@code null} emission is stored as an
     * empty string.
     *
     * <p>Example:
     * <pre>{@code
     * AsyncTask task = SpringAiSupport.reactiveStringTask(example ->
     *     reactiveChatClient.prompt().user(example.input()).stream().content().last());
     * }</pre>
     *
     * @param taskFunction a function producing a {@code Mono<String>} response for an example, never null
     * @return an AsyncTask that writes the emitted string under the default output key
     * @throws IllegalArgumentException if {@code taskFunction} is null
     */
    public static AsyncTask reactiveStringTask(Function<dev.dokimos.core.Example, Mono<String>> taskFunction) {
        if (taskFunction == null) {
            throw new IllegalArgumentException("taskFunction cannot be null");
        }
        return example -> taskFunction
                .apply(example)
                .map(output -> TaskResult.of(Map.of(OUTPUT_KEY, output != null ? output : "")))
                .defaultIfEmpty(TaskResult.of(Map.of(OUTPUT_KEY, "")))
                .toFuture();
    }

    /**
     * Creates a measured {@link AsyncTask} that calls a Spring AI {@link ChatClient} and captures token
     * usage, latency, and (when a {@link PriceTable} is supplied) cost, lighting up the run's metrics
     * cards.
     *
     * <p>Counterpart to {@link #asyncTask(ChatClient)}: instead of reading only {@code .call().content()},
     * it reads {@code .call().chatResponse()} so the {@link org.springframework.ai.chat.metadata.Usage}
     * (prompt/completion tokens) is available, times the call, and composes cost via {@code prices}. The
     * blocking call runs on the common {@link java.util.concurrent.ForkJoinPool}; for isolated, true
     * concurrency use {@link #measuredAsyncTask(ChatClient, String, PriceTable, Executor)} with a pool you
     * size to the experiment's {@code parallelism} (the common pool's ceiling is ~CPU-count, process-wide).
     *
     * <p>Missing usage leaves the token fields null; a null {@code prices} (or a null lookup result)
     * leaves cost null so only the Tokens and Latency cards light. Never throws on missing metrics.
     *
     * @param client  the ChatClient to call, never null
     * @param modelId the model id used as the {@link PriceTable} lookup key, or null to skip pricing
     * @param prices  the price lookup, or null to capture tokens and latency only
     * @return an AsyncTask suitable for {@code Experiment.builder().asyncTask(...)}
     * @throws IllegalArgumentException if {@code client} is null
     */
    public static AsyncTask measuredAsyncTask(ChatClient client, String modelId, PriceTable prices) {
        return measuredAsyncTask(client, INPUT_KEY, OUTPUT_KEY, modelId, prices, null);
    }

    /**
     * Creates a measured {@link AsyncTask} that dispatches each blocking call on the supplied
     * {@link Executor} so you control and isolate concurrency.
     *
     * @param client   the ChatClient to call, never null
     * @param modelId  the model id used as the {@link PriceTable} lookup key, or null to skip pricing
     * @param prices   the price lookup, or null to capture tokens and latency only
     * @param executor the executor each blocking call runs on, never null
     * @return an AsyncTask suitable for {@code Experiment.builder().asyncTask(...)}
     * @throws IllegalArgumentException if {@code client} or {@code executor} is null
     */
    public static AsyncTask measuredAsyncTask(ChatClient client, String modelId, PriceTable prices, Executor executor) {
        if (executor == null) {
            throw new IllegalArgumentException("executor cannot be null");
        }
        return measuredAsyncTask(client, INPUT_KEY, OUTPUT_KEY, modelId, prices, executor);
    }

    /**
     * Creates a measured {@link AsyncTask} with caller-chosen input and output keys, dispatching each
     * blocking call on the supplied {@link Executor} (or the common
     * {@link java.util.concurrent.ForkJoinPool} when {@code executor} is {@code null}).
     *
     * @param client    the ChatClient to call, never null
     * @param inputKey  the key to read the user message from the example inputs, never null
     * @param outputKey the key the response is written under in the result, never null
     * @param modelId   the model id used as the {@link PriceTable} lookup key, or null to skip pricing
     * @param prices    the price lookup, or null to capture tokens and latency only
     * @param executor  the executor each blocking call runs on, or {@code null} for the common pool
     * @return an AsyncTask suitable for {@code Experiment.builder().asyncTask(...)}
     * @throws IllegalArgumentException if {@code client}, {@code inputKey}, or {@code outputKey} is null
     */
    public static AsyncTask measuredAsyncTask(
            ChatClient client,
            String inputKey,
            String outputKey,
            String modelId,
            PriceTable prices,
            Executor executor) {
        if (client == null) {
            throw new IllegalArgumentException("ChatClient cannot be null");
        }
        if (inputKey == null) {
            throw new IllegalArgumentException("inputKey cannot be null");
        }
        if (outputKey == null) {
            throw new IllegalArgumentException("outputKey cannot be null");
        }
        return example -> {
            Supplier<TaskResult> call = () -> {
                Object input = example.inputs().get(inputKey);
                long start = System.nanoTime();
                ChatResponse response =
                        client.prompt().user(String.valueOf(input)).call().chatResponse();
                long latencyMs = (System.nanoTime() - start) / 1_000_000L;
                String content = textOf(response);
                return new TaskResult(
                        Map.of(outputKey, content != null ? content : ""),
                        toCallMetrics(response, latencyMs, modelId, prices));
            };
            return executor == null
                    ? CompletableFuture.supplyAsync(call)
                    : CompletableFuture.supplyAsync(call, executor);
        };
    }

    /**
     * Creates a synchronous {@link Task} that sends each example's input to a Spring AI
     * {@link ChatClient} and stores the answer under {@link #OUTPUT_KEY}.
     *
     * @param client the ChatClient to call, never null
     * @return a Task suitable for {@code Experiment.builder().task(...)}
     * @throws IllegalArgumentException if {@code client} is null
     */
    public static Task simpleTask(ChatClient client) {
        requireClient(client);
        return example -> {
            String content = client.prompt().user(userText(example)).call().content();
            return Map.of(OUTPUT_KEY, content != null ? content : "");
        };
    }

    /**
     * Creates a synchronous {@link MeasuredTask} that behaves like {@link #simpleTask(ChatClient)} and
     * also captures token usage, latency, and (when a {@link PriceTable} is supplied) cost.
     *
     * @param client  the ChatClient to call, never null
     * @param modelId the model id used as the {@link PriceTable} lookup key, or null to skip pricing
     * @param prices  the price lookup, or null to capture tokens and latency only
     * @return a MeasuredTask suitable for {@code Experiment.builder().measuredTask(...)}
     * @throws IllegalArgumentException if {@code client} is null
     */
    public static MeasuredTask measuredTask(ChatClient client, String modelId, PriceTable prices) {
        requireClient(client);
        return example -> {
            long start = System.nanoTime();
            ChatResponse response =
                    client.prompt().user(userText(example)).call().chatResponse();
            long latencyMs = (System.nanoTime() - start) / 1_000_000L;
            String content = textOf(response);
            return new TaskResult(
                    Map.of(OUTPUT_KEY, content != null ? content : ""),
                    toCallMetrics(response, latencyMs, modelId, prices));
        };
    }

    /**
     * Creates a {@link Task} for evaluating a tool-calling {@link ChatClient} with agent evaluators.
     *
     * <p>Each example's input is sent to the client, and the tool calls it makes are recorded with a
     * {@link SpringAiTraceCollector}. The task returns {@link AgentTrace#toOutputMap()}, which contains
     * {@code output}, {@code toolCalls}, and {@code reasoningSteps}.
     *
     * @param client the ChatClient to evaluate, with its tools set as default tools, never null
     * @return a Task producing the agent trace output map
     * @throws IllegalArgumentException if {@code client} is null
     */
    public static Task agentTask(ChatClient client) {
        requireClient(client);
        return example -> toAgentTrace(client, userText(example)).toOutputMap();
    }

    /**
     * Creates a {@link MeasuredTask} that behaves like {@link #agentTask(ChatClient)} and also captures
     * token usage, latency, and (when a {@link PriceTable} is supplied) cost.
     *
     * <p>Tokens are the usage that Spring AI reports on the final response. Latency covers the whole
     * call, including the tools.
     *
     * @param client  the ChatClient to evaluate, with its tools set as default tools, never null
     * @param modelId the model id used as the {@link PriceTable} lookup key, or null to skip pricing
     * @param prices  the price lookup, or null to capture tokens and latency only
     * @return a MeasuredTask producing the agent trace output map with metrics
     * @throws IllegalArgumentException if {@code client} is null
     */
    public static MeasuredTask measuredAgentTask(ChatClient client, String modelId, PriceTable prices) {
        requireClient(client);
        return example -> {
            SpringAiTraceCollector collector = new SpringAiTraceCollector();
            long start = System.nanoTime();
            ChatResponse response = client.prompt()
                    .user(userText(example))
                    .advisors(collector)
                    .call()
                    .chatResponse();
            long latencyMs = (System.nanoTime() - start) / 1_000_000L;
            return new TaskResult(collector.trace().toOutputMap(), toCallMetrics(response, latencyMs, modelId, prices));
        };
    }

    private static void requireClient(ChatClient client) {
        if (client == null) {
            throw new IllegalArgumentException("ChatClient cannot be null");
        }
    }

    private static String userText(Example example) {
        return String.valueOf(example.inputs().get(INPUT_KEY));
    }

    static String textOf(ChatResponse response) {
        if (response == null
                || response.getResult() == null
                || response.getResult().getOutput() == null) {
            return null;
        }
        return response.getResult().getOutput().getText();
    }

    /**
     * Builds {@link CallMetrics} from a Spring AI {@link ChatResponse}, the measured latency, and an
     * optional {@link PriceTable}. Returns null token fields when usage is absent and null cost when no
     * price is available; never throws.
     */
    private static CallMetrics toCallMetrics(ChatResponse response, long latencyMs, String modelId, PriceTable prices) {
        Integer tokensIn = null;
        Integer tokensOut = null;
        if (response != null
                && response.getMetadata() != null
                && response.getMetadata().getUsage() != null) {
            Usage usage = response.getMetadata().getUsage();
            Integer promptTokens = usage.getPromptTokens();
            Integer completionTokens = usage.getCompletionTokens();
            // Spring AI returns an EmptyUsage (0/0/0) when the provider reported none; treat all-zero as
            // "not measured" (null) so the card stays dark rather than showing a false 0. A real call
            // always has prompt tokens > 0, so this only nulls out the sentinel, not genuine counts.
            boolean measured = !((promptTokens == null || promptTokens == 0)
                    && (completionTokens == null || completionTokens == 0));
            if (measured) {
                tokensIn = promptTokens;
                tokensOut = completionTokens;
            }
        }
        Double costUsd = (prices != null && modelId != null) ? prices.costUsd(modelId, tokensIn, tokensOut) : null;
        return new CallMetrics(tokensIn, tokensOut, costUsd, latencyMs);
    }

    private static final ObjectMapper TOOL_ARG_MAPPER = new ObjectMapper();

    /**
     * Sends one user message to a {@link ChatClient} and records what it did as an {@link AgentTrace}:
     * every tool call with its arguments and result, and the final answer.
     *
     * <pre>{@code
     * AgentTrace trace = SpringAiSupport.toAgentTrace(chatClient, "What's the weather in Paris?");
     * }</pre>
     *
     * <p>To set anything else on the request, or to get the tool definitions, use a
     * {@link SpringAiTraceCollector}.
     *
     * @param client      the ChatClient to call, never null
     * @param userMessage the user message to send, never null
     * @return the recorded trace, never null
     * @throws IllegalArgumentException if any argument is null
     */
    public static AgentTrace toAgentTrace(ChatClient client, String userMessage) {
        requireClient(client);
        if (userMessage == null) {
            throw new IllegalArgumentException("userMessage cannot be null");
        }
        SpringAiTraceCollector collector = new SpringAiTraceCollector();
        client.prompt().user(userMessage).advisors(collector).call().chatResponse();
        return collector.trace();
    }

    /**
     * Builds an {@link AgentTrace} from a Spring AI {@link AssistantMessage}.
     *
     * <p>The message's text becomes the final response and its
     * {@code getToolCalls()} become {@link ToolCall}s with parsed arguments. Tool
     * results are not part of an {@code AssistantMessage}; use
     * {@link #toAgentTrace(AssistantMessage, List)} to attach them.
     *
     * @param message the assistant message (may be null)
     * @return an agent trace, never null
     */
    public static AgentTrace toAgentTrace(AssistantMessage message) {
        return toAgentTrace(message, List.of());
    }

    /**
     * Builds an {@link AgentTrace} from a Spring AI {@link AssistantMessage} and the
     * tool responses produced for it.
     *
     * <p>Each tool call is matched to its result from the supplied {@link ToolResponseMessage}s as in
     * {@link #toToolCalls(AssistantMessage, List)}, so the resulting trace carries both the agent's
     * tool calls and what those tools returned.
     *
     * <pre>{@code
     * AgentTrace trace = SpringAiSupport.toAgentTrace(assistantMessage, toolResponseMessages);
     * EvalTestCase testCase = trace.toTestCase(userMessage, tools);
     * }</pre>
     *
     * @param message       the assistant message (may be null)
     * @param toolResponses the tool response messages whose responses carry results (may be null)
     * @return an agent trace, never null
     */
    public static AgentTrace toAgentTrace(AssistantMessage message, List<ToolResponseMessage> toolResponses) {
        AgentTrace.Builder builder = AgentTrace.builder().toolCalls(toToolCalls(message, toolResponses));
        if (message != null && message.getText() != null) {
            builder.finalResponse(message.getText());
        }
        return builder.build();
    }

    /**
     * Extracts {@link ToolCall}s from a Spring AI {@link AssistantMessage} without results.
     *
     * @param message the assistant message (may be null)
     * @return the tool calls in order, or an empty list
     */
    public static List<ToolCall> toToolCalls(AssistantMessage message) {
        return toToolCalls(message, List.of());
    }

    /**
     * Extracts {@link ToolCall}s from a Spring AI {@link AssistantMessage}, attaching
     * results from the supplied tool responses by tool-call id. If ids are missing or repeated, results
     * are matched by tool name and position.
     *
     * <p>Since Spring AI 2.1, a tool response can say that the tool failed. The metadata of such a call has
     * {@code "error": true}. Spring AI itself does not set this flag when it runs a tool.
     *
     * @param message       the assistant message (may be null)
     * @param toolResponses the tool response messages (may be null)
     * @return the tool calls in order, or an empty list
     */
    public static List<ToolCall> toToolCalls(AssistantMessage message, List<ToolResponseMessage> toolResponses) {
        if (message == null || message.getToolCalls() == null) {
            return List.of();
        }
        List<ToolResult> results = toolResults(toolResponses);
        List<ToolCall> toolCalls = new ArrayList<>();
        for (int i = 0; i < message.getToolCalls().size(); i++) {
            AssistantMessage.ToolCall call = message.getToolCalls().get(i);
            ToolResult result = findResult(message.getToolCalls(), i, results);
            ToolCall.Builder toolCall =
                    ToolCall.builder().name(call.name()).arguments(parseArguments(call.arguments()));
            if (result != null) {
                toolCall.result(result.text());
                if (result.failed()) {
                    toolCall.metadata("error", true);
                }
            }
            toolCalls.add(toolCall.build());
        }
        return List.copyOf(toolCalls);
    }

    /**
     * Converts Spring AI {@link org.springframework.ai.tool.definition.ToolDefinition}s
     * to Dokimos {@link ToolDefinition}s so tool calls can be evaluated against the
     * tools the agent was given.
     *
     * @param toolDefinitions the Spring AI tool definitions (may be null)
     * @return the Dokimos tool definitions, or an empty list
     */
    public static List<ToolDefinition> toToolDefinitions(
            List<org.springframework.ai.tool.definition.ToolDefinition> toolDefinitions) {
        if (toolDefinitions == null) {
            return List.of();
        }
        return toolDefinitions.stream()
                .map(def -> ToolDefinition.builder()
                        .name(def.name())
                        .description(def.description() != null ? def.description() : "")
                        .inputSchema(parseSchema(def.inputSchema()))
                        .build())
                .toList();
    }

    /** What a tool returned. An id is an empty string if the model provider sent none. */
    private record ToolResult(String id, String name, String text, boolean failed) {}

    private static List<ToolResult> toolResults(List<ToolResponseMessage> toolResponses) {
        if (toolResponses == null) {
            return List.of();
        }
        List<ToolResult> results = new ArrayList<>();
        for (ToolResponseMessage message : toolResponses) {
            if (message.getResponses() == null) {
                continue;
            }
            // Spring AI builds the responses from the parts, so both have the same order
            Iterator<?> parts = resultParts(message).iterator();
            for (ToolResponseMessage.ToolResponse response : message.getResponses()) {
                Object part = parts.hasNext() ? parts.next() : null;
                String text = response.responseData();
                results.add(new ToolResult(
                        idOf(response.id()),
                        response.name(),
                        text != null ? text : mediaText(part),
                        Boolean.TRUE.equals(read(part, "isError"))));
            }
        }
        return results;
    }

    /**
     * Finds the result of the call at {@code index} by its id. Some providers send no ids or the same id twice.
     * Then the tool name must match too, and the last results belong to the calls, in the same order.
     */
    private static ToolResult findResult(List<AssistantMessage.ToolCall> calls, int index, List<ToolResult> results) {
        AssistantMessage.ToolCall call = calls.get(index);
        String id = idOf(call.id());
        List<ToolResult> sameId =
                results.stream().filter(result -> result.id().equals(id)).toList();
        long callsWithId =
                calls.stream().filter(other -> idOf(other.id()).equals(id)).count();
        if (!id.isEmpty() && callsWithId == 1) {
            return sameId.isEmpty() ? null : sameId.get(sameId.size() - 1);
        }
        List<ToolResult> candidates = sameId.stream()
                .filter(result -> result.name() == null
                        || result.name().isBlank()
                        || result.name().equals(call.name()))
                .toList();
        int before = countSameCalls(calls.subList(0, index), call);
        int first = Math.max(0, candidates.size() - countSameCalls(calls, call));
        return first + before < candidates.size() ? candidates.get(first + before) : null;
    }

    private static int countSameCalls(List<AssistantMessage.ToolCall> calls, AssistantMessage.ToolCall call) {
        return (int) calls.stream()
                .filter(other ->
                        idOf(other.id()).equals(idOf(call.id())) && other.name().equals(call.name()))
                .count();
    }

    private static String idOf(String id) {
        return id == null || id.isBlank() ? "" : id;
    }

    /** Returns the {@code ToolResultPart}s of the message, which exist since Spring AI 2.1, or an empty list. */
    private static List<?> resultParts(ToolResponseMessage message) {
        return read(message, "getResults") instanceof List<?> parts ? parts : List.of();
    }

    /** Describes a result without any text, for example as {@code [image]}, or returns null if it is empty. */
    private static String mediaText(Object resultPart) {
        if (!(read(resultPart, "content") instanceof List<?> content) || content.isEmpty()) {
            return null;
        }
        return content.stream()
                .map(part -> read(part, "media") instanceof Media media
                        ? "[" + media.getMimeType().getType() + "]"
                        : "[unknown]")
                .collect(Collectors.joining("\n"));
    }

    /** Calls a method that the oldest supported Spring AI version does not have. */
    private static Object read(Object target, String method) {
        if (target == null) {
            return null;
        }
        try {
            return target.getClass().getMethod(method).invoke(target);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    /** Renders a tool failure the way {@code ToolErrorEvaluator} detects it. */
    static String toolErrorResult(Throwable error) {
        Throwable cause =
                error instanceof ToolExecutionException && error.getCause() != null ? error.getCause() : error;
        String message = cause.getMessage() != null ? cause.getMessage() : cause.toString();
        return TOOL_ARG_MAPPER.createObjectNode().put("error", message).toString();
    }

    static Map<String, Object> parseArguments(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = TOOL_ARG_MAPPER.readValue(argumentsJson, new TypeReference<>() {});
            return parsed != null ? parsed : Map.of();
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static Map<String, Object> parseSchema(String schemaJson) {
        if (schemaJson == null || schemaJson.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = TOOL_ARG_MAPPER.readValue(schemaJson, new TypeReference<>() {});
            return parsed != null ? parsed : Map.of();
        } catch (Exception e) {
            return Map.of();
        }
    }
}
