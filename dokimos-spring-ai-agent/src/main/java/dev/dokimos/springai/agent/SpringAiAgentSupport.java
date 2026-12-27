package dev.dokimos.springai.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.dokimos.core.CallMetrics;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experimental;
import dev.dokimos.core.MeasuredTask;
import dev.dokimos.core.PriceTable;
import dev.dokimos.core.Task;
import dev.dokimos.core.TaskResult;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import io.spring.streamsource.Source;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.AgentEvent;
import org.springframework.ai.agent.AgentRun;
import org.springframework.ai.agent.AgentRunResult;
import org.springframework.ai.agent.RunEvent.RunCompletedEvent;
import org.springframework.ai.agent.RunEvent.RunInterruptedEvent;
import org.springframework.ai.agent.RunIdentification;
import org.springframework.ai.agent.tools.ToolEvent.ToolCallCompletedEvent;
import org.springframework.ai.agent.tools.ToolEvent.ToolCallFailedEvent;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.tool.execution.ToolExecutionException;

/**
 * Evaluates agents built with Spring AI Agent.
 *
 * <p><strong>Experimental.</strong> Spring AI Agent is still incubating and its API may change, so this
 * class may change with it in a minor release.
 *
 * <pre>{@code
 * Experiment.builder()
 *     .dataset(dataset)
 *     .task(SpringAiAgentSupport.agentTask(agent))
 *     .evaluators(List.of(ToolCorrectnessEvaluator.builder().build()))
 *     .build()
 *     .run();
 * }</pre>
 *
 * <p>The tool calls come from the event stream of each run, so the agent needs no listener and one agent
 * can run many examples in parallel. They are recorded in the order they finish. Tool calls made by a
 * subagent are included, and their metadata entry {@code path} names the subagent.
 *
 * <p>When a tool throws, its call is recorded with the result {@code {"error": "<message>"}} and the
 * metadata entry {@code error=true}, so {@code ToolErrorEvaluator} counts it as failed.
 *
 * <p>Every run starts a new session and asks the model for complete responses instead of streamed ones.
 */
@Experimental
public final class SpringAiAgentSupport {

    private static final String INPUT_KEY = "input";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private SpringAiAgentSupport() {}

    /**
     * Runs an agent once and records what it did: every tool call with its arguments and result, and
     * the final answer. An answer that is not a string is recorded as JSON.
     *
     * @param agent the agent to run, never null
     * @param input the agent input, never null
     * @param <I>   the agent input type
     * @return the recorded trace, never null
     * @throws IllegalArgumentException if any argument is null
     * @throws IllegalStateException if the run stops to wait for human input, or if the calling thread
     *     is interrupted
     * @throws org.springframework.ai.agent.RunException if the agent fails
     */
    public static <I> AgentTrace toAgentTrace(Agent<I, ?> agent, I input) {
        return run(agent, input).trace();
    }

    /**
     * Creates a {@link Task} that sends each example's input to the agent and returns
     * {@link AgentTrace#toOutputMap()}, which contains {@code output}, {@code toolCalls} and {@code
     * reasoningSteps}.
     *
     * @param agent the agent to evaluate, never null
     * @return a Task suitable for {@code Experiment.builder().task(...)}
     * @throws IllegalArgumentException if {@code agent} is null
     */
    public static Task agentTask(Agent<String, ?> agent) {
        requireAgent(agent);
        return example -> toAgentTrace(agent, userText(example)).toOutputMap();
    }

    /**
     * Creates a {@link MeasuredTask} that behaves like {@link #agentTask(Agent)} and also captures token
     * usage, latency, and (when a {@link PriceTable} is supplied) cost.
     *
     * <p>Tokens cover all model calls of the run, including those of subagents. The cost applies the
     * price of one model to all of them.
     *
     * @param agent   the agent to evaluate, never null
     * @param modelId the model id used as the {@link PriceTable} lookup key, or null to skip pricing
     * @param prices  the price lookup, or null to capture tokens and latency only
     * @return a MeasuredTask suitable for {@code Experiment.builder().measuredTask(...)}
     * @throws IllegalArgumentException if {@code agent} is null
     */
    public static MeasuredTask measuredAgentTask(Agent<String, ?> agent, String modelId, PriceTable prices) {
        requireAgent(agent);
        return example -> {
            long start = System.nanoTime();
            RecordedRun run = run(agent, userText(example));
            long latencyMs = (System.nanoTime() - start) / 1_000_000L;
            return new TaskResult(run.trace().toOutputMap(), toCallMetrics(run.usage(), latencyMs, modelId, prices));
        };
    }

    private record RecordedRun(AgentTrace trace, Usage usage) {}

    private static <I> RecordedRun run(Agent<I, ?> agent, I input) {
        requireAgent(agent);
        if (input == null) {
            throw new IllegalArgumentException("input cannot be null");
        }
        AgentTrace.Builder trace = AgentTrace.builder();
        AgentRunResult<?> result = null;
        try (AgentRun<?> run = agent.run(input, RunIdentification.random(), false)) {
            Source<AgentEvent> events = run.events();
            while (events.receiveNext()) {
                AgentEvent event = events.next();
                if (event instanceof ToolCallCompletedEvent call) {
                    trace.addToolCall(toolCall(call.path(), call.name(), call.arguments())
                            .result(call.result())
                            .build());
                } else if (event instanceof ToolCallFailedEvent call) {
                    trace.addToolCall(toolCall(call.path(), call.name(), call.arguments())
                            .result(errorResult(call.error()))
                            .metadata("error", true)
                            .build());
                } else if (event instanceof RunInterruptedEvent) {
                    throw new IllegalStateException(
                            "The agent stopped to wait for human input, so the run has no answer to evaluate.");
                } else if (event instanceof RunCompletedEvent completed) {
                    result = completed.result();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while the agent was running", e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (result == null) {
            throw new IllegalStateException("The agent run ended without a result");
        }
        return new RecordedRun(trace.finalResponse(toText(result.output())).build(), result.usage());
    }

    private static ToolCall.Builder toolCall(String path, String name, String arguments) {
        ToolCall.Builder call = ToolCall.builder().name(name).arguments(parseArguments(arguments));
        return path == null || path.isEmpty() ? call : call.metadata("path", path);
    }

    private static Map<String, Object> parseArguments(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, Object> arguments = MAPPER.readValue(json, new TypeReference<>() {});
            return arguments != null ? arguments : Map.of();
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }

    /** Renders a tool failure the way {@code ToolErrorEvaluator} detects it. */
    private static String errorResult(Exception error) {
        Throwable cause =
                error instanceof ToolExecutionException && error.getCause() != null ? error.getCause() : error;
        String message = cause.getMessage() != null ? cause.getMessage() : cause.toString();
        return MAPPER.createObjectNode().put("error", message).toString();
    }

    private static String toText(Object output) {
        if (output == null || output instanceof String) {
            return (String) output;
        }
        try {
            return MAPPER.writeValueAsString(output);
        } catch (JsonProcessingException e) {
            return output.toString();
        }
    }

    private static CallMetrics toCallMetrics(Usage usage, long latencyMs, String modelId, PriceTable prices) {
        Integer tokensIn = usage != null ? usage.getPromptTokens() : null;
        Integer tokensOut = usage != null ? usage.getCompletionTokens() : null;
        // Spring AI reports 0/0 when the provider sent no usage, which means "not measured".
        if ((tokensIn == null || tokensIn == 0) && (tokensOut == null || tokensOut == 0)) {
            tokensIn = null;
            tokensOut = null;
        }
        Double costUsd = prices != null && modelId != null ? prices.costUsd(modelId, tokensIn, tokensOut) : null;
        return new CallMetrics(tokensIn, tokensOut, costUsd, latencyMs);
    }

    private static void requireAgent(Agent<?, ?> agent) {
        if (agent == null) {
            throw new IllegalArgumentException("agent cannot be null");
        }
    }

    private static String userText(Example example) {
        return String.valueOf(example.inputs().get(INPUT_KEY));
    }
}
