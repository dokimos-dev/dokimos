package dev.dokimos.langchain4j;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.dokimos.core.AsyncTask;
import dev.dokimos.core.CallMetrics;
import dev.dokimos.core.JudgeLM;
import dev.dokimos.core.MeasuredTask;
import dev.dokimos.core.PriceTable;
import dev.dokimos.core.Task;
import dev.dokimos.core.TaskResult;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ContentType;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Utilities for integrating with LangChain4j.
 *
 * <p>This class provides factory methods to create {@link Task}s and {@link JudgeLM}s
 * from LangChain4j components.
 *
 * <h2>RAG Evaluation</h2>
 * <pre>{@code
 * // 1. Define your AiService to return Result<String>
 * interface Assistant {
 *     Result<String> chat(String userMessage);
 * }
 *
 * // 2. Build your assistant
 * Assistant assistant = AiServices.builder(Assistant.class)
 *     .chatModel(chatModel)
 *     .retrievalAugmentor(DefaultRetrievalAugmentor.builder()
 *         .queryTransformer(compressingQueryTransformer)
 *         .contentRetriever(retriever)
 *         .contentAggregator(reRankingAggregator)
 *         .build())
 *     .build();
 *
 * // 3. Create a Task for evaluation
 * Task task = LangChain4jSupport.ragTask(assistant::chat);
 *
 * // 4. Run evaluation with some metrics
 * Experiment.builder()
 *     .task(task)
 *     .evaluators(List.of(faithfulness, contextRelevancy))
 *     .build()
 *     .run();
 * }</pre>
 */
public final class LangChain4jSupport {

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

    private LangChain4jSupport() {}

    /**
     * Creates a {@link JudgeLM} from a LangChain4j {@link ChatModel}.
     *
     * <p>Use this to create judges for LLM-based evaluators like
     * {@code LLMJudgeEvaluator}, {@code FaithfulnessEvaluator}, etc.
     *
     * <p>Example:
     * <pre>{@code
     * ChatModel gemini = VertexAiGeminiChatModel.builder()...build();
     * JudgeLM judge = LangChain4jSupport.asJudge(gemini);
     *
     * var evaluator = LLMJudgeEvaluator.builder()
     *     .judge(judge)
     *     .criteria("Is the response helpful?")
     *     .build();
     * }</pre>
     *
     * @param model the ChatModel to use as judge
     * @return a JudgeLM that delegates to the ChatModel
     */
    public static JudgeLM asJudge(ChatModel model) {
        return prompt -> {
            String content = model.chat(prompt);
            if (content == null) {
                throw new IllegalStateException("Judge response content was null");
            }
            return content;
        };
    }

    /**
     * Creates a simple {@link Task} for Q&amp;A evaluation.
     *
     * <p>The task reads "input" from the example and returns a Map with "output".
     *
     * <p>Example:
     * <pre>{@code
     * ChatModel model = OpenAiChatModel.builder()...build();
     * Task task = LangChain4jSupport.simpleTask(model);
     *
     * // Dataset examples just need "input"
     * Example example = Example.of("What is 2+2?", "4");
     * }</pre>
     *
     * @param model the ChatModel to evaluate
     * @return a Task suitable for the Experiment
     */
    public static Task simpleTask(ChatModel model) {
        return simpleTask(model, OUTPUT_KEY);
    }

    /**
     * Creates a simple {@link Task} for Q&amp;A evaluation that writes the response
     * under a caller-chosen key.
     *
     * <p>Behaves like {@link #simpleTask(ChatModel)} but lets you override the
     * {@link #OUTPUT_KEY default output key} when your evaluators or dataset expect
     * a different name.
     *
     * <p>Example:
     * <pre>{@code
     * ChatModel model = OpenAiChatModel.builder()...build();
     * Task task = LangChain4jSupport.simpleTask(model, "answer");
     * }</pre>
     *
     * @param model     the ChatModel to evaluate
     * @param outputKey the key for the output in the result map
     * @return a Task suitable for the Experiment
     */
    public static Task simpleTask(ChatModel model, String outputKey) {
        return example -> {
            String output = model.chat(example.input());
            return Map.of(outputKey, output != null ? output : "");
        };
    }

    /**
     * Creates a RAG evaluation {@link Task} from a function that returns {@link Result}.
     *
     * <p>This is the primary integration point for RAG evaluation. LangChain4j's
     * Result class already contains the retrieved sources via {@code result.sources()}.
     *
     * <p>Example:
     * <pre>{@code
     * interface Assistant {
     *     Result<String> chat(String userMessage);
     * }
     *
     * Assistant assistant = AiServices.builder(Assistant.class)
     *     .chatModel(chatModel)
     *     .retrievalAugmentor(retrievalAugmentor)
     *     .build();
     *
     * Task task = LangChain4jSupport.ragTask(assistant::chat);
     * }</pre>
     *
     * @param assistantCall a function that takes the input string and returns a Result
     * @return a Task suitable for evaluation
     */
    public static Task ragTask(Function<String, Result<String>> assistantCall) {
        return ragTask(assistantCall, INPUT_KEY, OUTPUT_KEY, CONTEXT_KEY);
    }

    /**
     * Creates a RAG evaluation {@link Task} with custom key names.
     *
     * <p>Use this when your dataset or evaluators expect different keys.
     *
     * <p>Example:
     * <pre>{@code
     * // Dataset uses "question" instead of "input"
     * Task task = LangChain4jSupport.ragTask(
     *     assistant::chat,
     *     "question",        // input key
     *     "answer",          // output key
     *     "retrievalContext" // context key
     * );
     * }</pre>
     *
     * @param assistantCall a function that takes the input string and returns a Result
     * @param inputKey      the key to read from example inputs
     * @param outputKey     the key for the output in the result map
     * @param contextKey    the key for the retrieval context in the result map
     * @return a Task suitable for RAG evaluation
     */
    public static Task ragTask(
            Function<String, Result<String>> assistantCall, String inputKey, String outputKey, String contextKey) {
        return example -> {
            String input = (String) example.inputs().get(inputKey);
            Result<String> result = assistantCall.apply(input);

            Map<String, Object> outputs = new HashMap<>();
            outputs.put(outputKey, result.content() != null ? result.content() : "");
            outputs.put(contextKey, extractTexts(result.sources()));
            return outputs;
        };
    }

    /**
     * Creates a flexible {@link Task} that allows full control over output mapping.
     *
     * <p>Use this for complex scenarios where you want to capture additional data
     * beyond what the standard RAG task implementation provides.
     *
     * <p>Example:
     * <pre>{@code
     * Task task = LangChain4jSupport.customTask(example -> {
     *     String query = example.input();
     *
     *     // Track the latency
     *     long start = System.currentTimeMillis();
     *     Result<String> result = assistant.chat(query);
     *     long duration = System.currentTimeMillis() - start;
     *
     *     return Map.of(
     *         "output", result.content(),
     *         "context", LangChain4jSupport.extractTexts(result.sources()),
     *         "latencyMs", duration,
     *         "sourceCount", result.sources().size()
     *     );
     * });
     * }</pre>
     *
     * @param taskFunction a function that takes an Example and returns outputs
     * @return a Task suitable for Experiment
     */
    public static Task customTask(Task taskFunction) {
        return taskFunction;
    }

    /**
     * Creates a measured Q&amp;A {@link MeasuredTask} that captures token usage, latency, and (when a
     * {@link PriceTable} is supplied) cost, lighting up the run's metrics cards.
     *
     * <p>This is the metrics-bearing counterpart to {@link #simpleTask(ChatModel)}. Where the plain
     * {@code simpleTask} returns a {@link Task} whose result structurally cannot carry
     * {@link CallMetrics}, this returns a {@link MeasuredTask}, so switch the builder call from
     * {@code .task(...)} to {@code .measuredTask(...)}:
     * <pre>{@code
     * PriceTable prices = (model, in, out) -> ...;  // your price map, or null for tokens+latency only
     * Experiment.builder()
     *     .measuredTask(LangChain4jSupport.measuredTask(model, "<your-model>", prices))
     *     .evaluators(...)
     *     .build()
     *     .run();
     * }</pre>
     *
     * <p>The call uses the {@link ChatRequest}-based overload of {@link ChatModel} so the
     * {@link ChatResponse}'s {@link TokenUsage} is available; the String-returning {@code chat(String)}
     * used by {@code simpleTask} does not expose usage. When usage is absent the token fields are null;
     * when {@code prices} is null (or returns null) the cost stays null and only the Tokens and Latency
     * cards light up. Never throws on missing metrics.
     *
     * @param model   the ChatModel to evaluate, never null
     * @param modelId the model id used as the {@link PriceTable} lookup key, or null to skip pricing
     * @param prices  the price lookup, or null to capture tokens and latency only
     * @return a MeasuredTask suitable for {@code Experiment.builder().measuredTask(...)}
     * @throws IllegalArgumentException if {@code model} is null
     */
    public static MeasuredTask measuredTask(ChatModel model, String modelId, PriceTable prices) {
        return measuredTask(model, modelId, prices, OUTPUT_KEY);
    }

    /**
     * Creates a measured Q&amp;A {@link MeasuredTask} that writes the response under a caller-chosen key.
     *
     * <p>Behaves like {@link #measuredTask(ChatModel, String, PriceTable)} but lets you override the
     * {@link #OUTPUT_KEY default output key}.
     *
     * @param model     the ChatModel to evaluate, never null
     * @param modelId   the model id used as the {@link PriceTable} lookup key, or null to skip pricing
     * @param prices    the price lookup, or null to capture tokens and latency only
     * @param outputKey the key for the output in the result map, never null
     * @return a MeasuredTask suitable for {@code Experiment.builder().measuredTask(...)}
     * @throws IllegalArgumentException if {@code model} or {@code outputKey} is null
     */
    public static MeasuredTask measuredTask(ChatModel model, String modelId, PriceTable prices, String outputKey) {
        if (model == null) {
            throw new IllegalArgumentException("ChatModel cannot be null");
        }
        if (outputKey == null) {
            throw new IllegalArgumentException("outputKey cannot be null");
        }
        return example -> {
            long start = System.nanoTime();
            ChatResponse response = model.chat(ChatRequest.builder()
                    .messages(UserMessage.from(example.input()))
                    .build());
            long latencyMs = (System.nanoTime() - start) / 1_000_000L;
            String text = response != null && response.aiMessage() != null
                    ? response.aiMessage().text()
                    : null;
            Map<String, Object> outputs = Map.of(outputKey, text != null ? text : "");
            TokenUsage usage = response != null ? response.tokenUsage() : null;
            return new TaskResult(outputs, toCallMetrics(usage, latencyMs, modelId, prices));
        };
    }

    /**
     * Creates a measured RAG {@link MeasuredTask} from a function returning {@link Result}, capturing
     * the {@link Result#tokenUsage() token usage}, latency, and (when a {@link PriceTable} is supplied)
     * cost alongside the output and retrieved context.
     *
     * <p>Metrics-bearing counterpart to {@link #ragTask(Function)}; use {@code .measuredTask(...)} on
     * the builder. When the Result carries no usage the token fields are null; a null {@code prices}
     * (or a null lookup result) leaves cost null and lights only the Tokens and Latency cards.
     *
     * @param assistantCall a function that takes the input string and returns a Result, never null
     * @param modelId       the model id used as the {@link PriceTable} lookup key, or null to skip pricing
     * @param prices        the price lookup, or null to capture tokens and latency only
     * @return a MeasuredTask suitable for RAG evaluation
     * @throws IllegalArgumentException if {@code assistantCall} is null
     */
    public static MeasuredTask measuredRagTask(
            Function<String, Result<String>> assistantCall, String modelId, PriceTable prices) {
        return measuredRagTask(assistantCall, INPUT_KEY, OUTPUT_KEY, CONTEXT_KEY, modelId, prices);
    }

    /**
     * Creates a measured RAG {@link MeasuredTask} with custom key names.
     *
     * @param assistantCall a function that takes the input string and returns a Result, never null
     * @param inputKey      the key to read from example inputs, never null
     * @param outputKey     the key for the output in the result map, never null
     * @param contextKey    the key for the retrieval context in the result map, never null
     * @param modelId       the model id used as the {@link PriceTable} lookup key, or null to skip pricing
     * @param prices        the price lookup, or null to capture tokens and latency only
     * @return a MeasuredTask suitable for RAG evaluation
     * @throws IllegalArgumentException if {@code assistantCall}, {@code inputKey}, {@code outputKey}, or
     *     {@code contextKey} is null
     */
    public static MeasuredTask measuredRagTask(
            Function<String, Result<String>> assistantCall,
            String inputKey,
            String outputKey,
            String contextKey,
            String modelId,
            PriceTable prices) {
        if (assistantCall == null) {
            throw new IllegalArgumentException("assistantCall cannot be null");
        }
        if (inputKey == null) {
            throw new IllegalArgumentException("inputKey cannot be null");
        }
        if (outputKey == null) {
            throw new IllegalArgumentException("outputKey cannot be null");
        }
        if (contextKey == null) {
            throw new IllegalArgumentException("contextKey cannot be null");
        }
        return example -> {
            String input = (String) example.inputs().get(inputKey);
            long start = System.nanoTime();
            Result<String> result = assistantCall.apply(input);
            long latencyMs = (System.nanoTime() - start) / 1_000_000L;

            Map<String, Object> outputs = new HashMap<>();
            outputs.put(outputKey, result.content() != null ? result.content() : "");
            outputs.put(contextKey, extractTexts(result.sources()));
            return new TaskResult(outputs, toCallMetrics(result.tokenUsage(), latencyMs, modelId, prices));
        };
    }

    /**
     * Builds {@link CallMetrics} from a LangChain4j {@link TokenUsage}, the measured latency, and an
     * optional {@link PriceTable}. Returns null token fields when usage is absent and null cost when no
     * price is available; never throws.
     *
     * @param usage     the token usage, or null when the response carried none
     * @param latencyMs the measured wall-clock latency in milliseconds
     * @param modelId   the model id (price lookup key), or null to skip pricing
     * @param prices    the price lookup, or null to skip pricing
     * @return populated call metrics (any field may be null)
     */
    private static CallMetrics toCallMetrics(TokenUsage usage, long latencyMs, String modelId, PriceTable prices) {
        Integer tokensIn = null;
        Integer tokensOut = null;
        if (usage != null) {
            Integer in = usage.inputTokenCount();
            Integer out = usage.outputTokenCount();
            // Treat all-zero usage as "not measured" (null), mirroring the Spring AI and Embabel adapters,
            // so a provider that reports TokenUsage(0, 0) does not show a false zero. LangChain4j usually
            // returns a null TokenUsage when nothing is reported; this also guards the explicit-zero case.
            boolean measured = !((in == null || in == 0) && (out == null || out == 0));
            if (measured) {
                tokensIn = in;
                tokensOut = out;
            }
        }
        Double costUsd = (prices != null && modelId != null) ? prices.costUsd(modelId, tokensIn, tokensOut) : null;
        return new CallMetrics(tokensIn, tokensOut, costUsd, latencyMs);
    }

    /**
     * Creates an {@link AsyncTask} for RAG evaluation from a function that returns {@link Result}.
     *
     * <p>Async version of {@link #ragTask(Function)}: the blocking assistant call is dispatched on the
     * common {@link java.util.concurrent.ForkJoinPool} via
     * {@link CompletableFuture#supplyAsync(java.util.function.Supplier)}, so the experiment's async
     * execution path can keep many calls in flight without a thread blocked per example. The output
     * and retrieved context are written under the {@link #OUTPUT_KEY default} and
     * {@link #CONTEXT_KEY context} keys.
     *
     * <p>Note: because the call blocks on the common pool, the experiment's {@code parallelism} bounds
     * how many invocations are launched, but the effective concurrency of the blocking call is also
     * limited by the common pool (~one less than the CPU count), which is shared process-wide. For
     * higher, isolated concurrency use the {@link Executor}-accepting overload
     * ({@link #asyncRagTask(Function, java.util.concurrent.Executor)}) to run calls on a pool you control.
     *
     * <p>Example:
     * <pre>{@code
     * interface Assistant {
     *     Result<String> chat(String userMessage);
     * }
     *
     * Assistant assistant = AiServices.builder(Assistant.class)
     *     .chatModel(chatModel)
     *     .retrievalAugmentor(retrievalAugmentor)
     *     .build();
     *
     * AsyncTask task = LangChain4jSupport.asyncRagTask(assistant::chat);
     *
     * Experiment.builder()
     *     .asyncTask(task)
     *     .parallelism(8)
     *     .evaluators(List.of(faithfulness, contextRelevancy))
     *     .build()
     *     .run();
     * }</pre>
     *
     * @param assistantCall a function that takes the input string and returns a Result, never null
     * @return an AsyncTask suitable for {@code Experiment.builder().asyncTask(...)}
     * @throws IllegalArgumentException if {@code assistantCall} is null
     */
    public static AsyncTask asyncRagTask(Function<String, Result<String>> assistantCall) {
        return asyncRagTask(assistantCall, INPUT_KEY, OUTPUT_KEY, CONTEXT_KEY);
    }

    /**
     * Creates an {@link AsyncTask} for RAG evaluation with default key names, dispatching each blocking
     * assistant call on the supplied {@link Executor} so you control and isolate concurrency.
     *
     * @param assistantCall a function that takes the input string and returns a Result, never null
     * @param executor      the executor each blocking call runs on, never null
     * @return an AsyncTask suitable for RAG evaluation
     * @throws IllegalArgumentException if {@code assistantCall} or {@code executor} is null
     */
    public static AsyncTask asyncRagTask(Function<String, Result<String>> assistantCall, Executor executor) {
        if (executor == null) {
            throw new IllegalArgumentException("executor cannot be null");
        }
        return asyncRagTask(assistantCall, INPUT_KEY, OUTPUT_KEY, CONTEXT_KEY, executor);
    }

    /**
     * Creates an {@link AsyncTask} for RAG evaluation with custom key names.
     *
     * <p>Behaves like {@link #asyncRagTask(Function)} but reads the input from {@code inputKey} and
     * writes the output and context under {@code outputKey} and {@code contextKey}, for datasets or
     * evaluators that use different key names.
     *
     * @param assistantCall a function that takes the input string and returns a Result, never null
     * @param inputKey      the key to read from example inputs, never null
     * @param outputKey     the key for the output in the result map, never null
     * @param contextKey    the key for the retrieval context in the result map, never null
     * @return an AsyncTask suitable for RAG evaluation
     * @throws IllegalArgumentException if any argument is null
     */
    public static AsyncTask asyncRagTask(
            Function<String, Result<String>> assistantCall, String inputKey, String outputKey, String contextKey) {
        return asyncRagTask(assistantCall, inputKey, outputKey, contextKey, null);
    }

    /**
     * Creates an {@link AsyncTask} for RAG evaluation that dispatches each blocking assistant call on
     * the supplied {@link Executor} (or the common {@link java.util.concurrent.ForkJoinPool} when
     * {@code executor} is {@code null}).
     *
     * <p>Supplying an executor lets you control and isolate concurrency: the experiment's
     * {@code parallelism} bounds in-flight invocations, and a pool sized to match gives true parallel
     * blocking calls instead of the common pool's ~CPU-count, process-wide ceiling.
     *
     * @param assistantCall a function that takes the input string and returns a Result, never null
     * @param inputKey      the key to read from example inputs, never null
     * @param outputKey     the key for the output in the result map, never null
     * @param contextKey    the key for the retrieval context in the result map, never null
     * @param executor      the executor each blocking call runs on, or {@code null} for the common pool
     * @return an AsyncTask suitable for RAG evaluation
     * @throws IllegalArgumentException if {@code assistantCall}, {@code inputKey}, {@code outputKey},
     *     or {@code contextKey} is null
     */
    public static AsyncTask asyncRagTask(
            Function<String, Result<String>> assistantCall,
            String inputKey,
            String outputKey,
            String contextKey,
            Executor executor) {
        if (assistantCall == null) {
            throw new IllegalArgumentException("assistantCall cannot be null");
        }
        if (inputKey == null) {
            throw new IllegalArgumentException("inputKey cannot be null");
        }
        if (outputKey == null) {
            throw new IllegalArgumentException("outputKey cannot be null");
        }
        if (contextKey == null) {
            throw new IllegalArgumentException("contextKey cannot be null");
        }
        return example -> {
            Supplier<TaskResult> call = () -> {
                String input = (String) example.inputs().get(inputKey);
                Result<String> result = assistantCall.apply(input);

                Map<String, Object> outputs = new HashMap<>();
                outputs.put(outputKey, result.content() != null ? result.content() : "");
                outputs.put(contextKey, extractTexts(result.sources()));
                return TaskResult.of(outputs);
            };
            return executor == null
                    ? CompletableFuture.supplyAsync(call)
                    : CompletableFuture.supplyAsync(call, executor);
        };
    }

    /**
     * Creates a simple {@link AsyncTask} for Q&amp;A evaluation from a LangChain4j {@link ChatModel}.
     *
     * <p>Async version of {@link #simpleTask(ChatModel)}: the blocking {@code model.chat(...)} call is
     * dispatched on the common {@link java.util.concurrent.ForkJoinPool} via
     * {@link CompletableFuture#supplyAsync(java.util.function.Supplier)}. The response is written
     * under the {@link #OUTPUT_KEY default output key}.
     *
     * <p>Example:
     * <pre>{@code
     * ChatModel model = OpenAiChatModel.builder()...build();
     * AsyncTask task = LangChain4jSupport.asyncTask(model);
     * }</pre>
     *
     * @param model the ChatModel to evaluate, never null
     * @return an AsyncTask suitable for {@code Experiment.builder().asyncTask(...)}
     * @throws IllegalArgumentException if {@code model} is null
     */
    public static AsyncTask asyncTask(ChatModel model) {
        return asyncTask(model, OUTPUT_KEY);
    }

    /**
     * Creates a simple {@link AsyncTask} for Q&amp;A evaluation with the default output key, dispatching
     * each blocking {@code model.chat(...)} call on the supplied {@link Executor} so you control and
     * isolate concurrency.
     *
     * @param model    the ChatModel to evaluate, never null
     * @param executor the executor each blocking call runs on, never null
     * @return an AsyncTask suitable for {@code Experiment.builder().asyncTask(...)}
     * @throws IllegalArgumentException if {@code model} or {@code executor} is null
     */
    public static AsyncTask asyncTask(ChatModel model, Executor executor) {
        if (executor == null) {
            throw new IllegalArgumentException("executor cannot be null");
        }
        return asyncTask(model, OUTPUT_KEY, executor);
    }

    /**
     * Creates a simple {@link AsyncTask} for Q&amp;A evaluation that writes the response under a
     * caller-chosen key.
     *
     * <p>Behaves like {@link #asyncTask(ChatModel)} but lets you override the
     * {@link #OUTPUT_KEY default output key}.
     *
     * @param model     the ChatModel to evaluate, never null
     * @param outputKey the key for the output in the result map, never null
     * @return an AsyncTask suitable for {@code Experiment.builder().asyncTask(...)}
     * @throws IllegalArgumentException if any argument is null
     */
    public static AsyncTask asyncTask(ChatModel model, String outputKey) {
        return asyncTask(model, outputKey, null);
    }

    /**
     * Creates a simple {@link AsyncTask} for Q&amp;A evaluation that dispatches each blocking
     * {@code model.chat(...)} call on the supplied {@link Executor} (or the common
     * {@link java.util.concurrent.ForkJoinPool} when {@code executor} is {@code null}).
     *
     * <p>Supplying an executor lets you control and isolate concurrency: the experiment's
     * {@code parallelism} bounds in-flight invocations, and a pool sized to match gives true parallel
     * blocking calls instead of the common pool's ~CPU-count, process-wide ceiling.
     *
     * @param model     the ChatModel to evaluate, never null
     * @param outputKey the key for the output in the result map, never null
     * @param executor  the executor each blocking call runs on, or {@code null} for the common pool
     * @return an AsyncTask suitable for {@code Experiment.builder().asyncTask(...)}
     * @throws IllegalArgumentException if {@code model} or {@code outputKey} is null
     */
    public static AsyncTask asyncTask(ChatModel model, String outputKey, Executor executor) {
        if (model == null) {
            throw new IllegalArgumentException("ChatModel cannot be null");
        }
        if (outputKey == null) {
            throw new IllegalArgumentException("outputKey cannot be null");
        }
        return example -> {
            Supplier<TaskResult> call = () -> {
                String output = model.chat(example.input());
                return TaskResult.of(Map.of(outputKey, output != null ? output : ""));
            };
            return executor == null
                    ? CompletableFuture.supplyAsync(call)
                    : CompletableFuture.supplyAsync(call, executor);
        };
    }

    /**
     * Extracts text content from a list of LangChain4j {@link Content} objects.
     *
     * <p>This is useful when building custom Tasks.
     *
     * @param contents the list of Content from result.sources()
     * @return list of text strings, empty list if contents is null
     */
    public static List<String> extractTexts(List<Content> contents) {
        if (contents == null) {
            return List.of();
        }
        return contents.stream()
                .filter(c -> c.textSegment() != null)
                .map(c -> c.textSegment().text())
                .toList();
    }

    /**
     * Extracts text content with metadata from a list of LangChain4j {@link Content} objects.
     *
     * <p>Returns a list of maps, where each map contains:
     * <ul>
     *   <li>{@code text} - the segment text</li>
     *   <li>{@code metadata} - the segment metadata as a map</li>
     * </ul>
     *
     * <p>This is useful when you need source attribution in evaluations.
     *
     * @param contents the list of Content from result.sources()
     * @return list of maps containing text and metadata
     */
    public static List<Map<String, Object>> extractTextsWithMetadata(List<Content> contents) {
        if (contents == null) {
            return List.of();
        }
        return contents.stream()
                .filter(c -> c.textSegment() != null)
                .map(c -> {
                    Map<String, Object> entry = new HashMap<>();
                    entry.put("text", c.textSegment().text());
                    entry.put("metadata", c.textSegment().metadata().toMap());
                    return entry;
                })
                .toList();
    }

    private static final ObjectMapper TOOL_ARG_MAPPER = new ObjectMapper();

    /**
     * Builds an {@link AgentTrace} from a LangChain4j {@link Result}.
     *
     * <p>The result's {@code content()} becomes the final response and its
     * {@code toolExecutions()} become {@link ToolCall}s carrying the tool name, parsed
     * arguments, and the tool result string. Use it to evaluate tool-calling agents
     * built with {@code AiServices} that return {@code Result<T>}.
     *
     * <pre>{@code
     * Result<String> result = assistant.chat(userMessage);
     * AgentTrace trace = LangChain4jSupport.toAgentTrace(result);
     * EvalTestCase testCase = trace.toTestCase(userMessage, tools);
     * }</pre>
     *
     * @param result the LangChain4j result (may be null)
     * @return an agent trace, never null
     */
    public static AgentTrace toAgentTrace(Result<?> result) {
        AgentTrace.Builder builder = AgentTrace.builder().toolCalls(toToolCalls(result));
        if (result != null && result.content() != null) {
            builder.finalResponse(String.valueOf(result.content()));
        }
        return builder.build();
    }

    /**
     * Extracts {@link ToolCall}s from a LangChain4j {@link Result} in execution order.
     *
     * @param result the result (may be null)
     * @return the tool calls, or an empty list when there are none
     */
    public static List<ToolCall> toToolCalls(Result<?> result) {
        if (result == null || result.toolExecutions() == null) {
            return List.of();
        }
        return result.toolExecutions().stream()
                .map(LangChain4jSupport::toToolCall)
                .toList();
    }

    /**
     * Converts a single LangChain4j {@link ToolExecution} to a {@link ToolCall}. If the tool failed, the metadata
     * has {@code "error": true}. In a result with several parts or with other content than text, such as an image,
     * every part that is not text becomes a placeholder like {@code [image]}.
     *
     * @param execution the tool execution
     * @return the tool call
     */
    public static ToolCall toToolCall(ToolExecution execution) {
        ToolExecutionRequest request = execution.request();
        ToolCall.Builder call = ToolCall.builder()
                .name(request.name())
                .arguments(parseArguments(request.arguments()))
                .result(resultText(execution));
        if (execution.hasFailed()) {
            call.metadata("error", true);
        }
        return call.build();
    }

    private static String resultText(ToolExecution execution) {
        try {
            return execution.result();
        } catch (IllegalStateException e) {
            // Since version 1.13, LangChain4j throws unless the result is a single text
            return contentsText(execution);
        }
    }

    /** Calls {@code resultContents()} by reflection, because the oldest supported version does not have it. */
    private static String contentsText(ToolExecution execution) {
        try {
            List<?> contents =
                    (List<?>) ToolExecution.class.getMethod("resultContents").invoke(execution);
            return contents.stream().map(LangChain4jSupport::describe).collect(Collectors.joining("\n"));
        } catch (ReflectiveOperationException e) {
            return "[unknown]";
        }
    }

    private static String describe(Object content) {
        if (content instanceof TextContent text) {
            return text.text();
        }
        ContentType type = ((dev.langchain4j.data.message.Content) content).type();
        return "[" + type.name().toLowerCase(Locale.ROOT) + "]";
    }

    /**
     * Converts LangChain4j {@link ToolSpecification}s to {@link ToolDefinition}s so tool
     * calls can be evaluated against the tools the agent was given.
     *
     * @param specifications the tool specifications (may be null)
     * @return the tool definitions, or an empty list
     */
    public static List<ToolDefinition> toToolDefinitions(List<ToolSpecification> specifications) {
        if (specifications == null) {
            return List.of();
        }
        return specifications.stream().map(LangChain4jSupport::toToolDefinition).toList();
    }

    /**
     * Converts a single {@link ToolSpecification} to a {@link ToolDefinition}.
     *
     * @param specification the tool specification
     * @return the tool definition
     */
    public static ToolDefinition toToolDefinition(ToolSpecification specification) {
        return ToolDefinition.builder()
                .name(specification.name())
                .description(specification.description() != null ? specification.description() : "")
                .inputSchema(toSchemaMap(specification.parameters()))
                .build();
    }

    private static Map<String, Object> parseArguments(String argumentsJson) {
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

    private static Map<String, Object> toSchemaMap(JsonObjectSchema schema) {
        return schema == null ? Map.of() : elementToMap(schema);
    }

    private static Map<String, Object> elementToMap(JsonSchemaElement element) {
        Map<String, Object> map = new LinkedHashMap<>();
        String type = jsonType(element);
        if (type != null) {
            map.put("type", type);
        }
        if (element != null && element.description() != null) {
            map.put("description", element.description());
        }
        if (element instanceof JsonEnumSchema enumSchema) {
            // The evaluator checks membership even for null arguments. Unlike List.copyOf,
            // this defensive copy supports contains(null) without throwing.
            map.put("enum", Collections.unmodifiableList(new ArrayList<>(enumSchema.enumValues())));
        } else if (element instanceof JsonArraySchema array && array.items() != null) {
            map.put("items", elementToMap(array.items()));
        } else if (element instanceof JsonObjectSchema object) {
            Map<String, Object> properties = new LinkedHashMap<>();
            if (object.properties() != null) {
                object.properties().forEach((name, child) -> properties.put(name, elementToMap(child)));
            }
            map.put("properties", properties);
            if (object.required() != null && !object.required().isEmpty()) {
                map.put("required", List.copyOf(object.required()));
            }
        }
        return map;
    }

    private static String jsonType(JsonSchemaElement element) {
        if (element instanceof JsonStringSchema || element instanceof JsonEnumSchema) return "string";
        if (element instanceof JsonIntegerSchema) return "integer";
        if (element instanceof JsonNumberSchema) return "number";
        if (element instanceof JsonBooleanSchema) return "boolean";
        if (element instanceof JsonArraySchema) return "array";
        if (element instanceof JsonObjectSchema) return "object";
        return null;
    }
}
