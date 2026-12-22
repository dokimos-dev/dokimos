package dev.dokimos.springai;

import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

/**
 * Records one {@link ChatClient} call as an {@link AgentTrace}: every tool call with its arguments
 * and result, and the final answer.
 *
 * <p>Add it to a request as an advisor, run the request, then read the trace:
 *
 * <pre>{@code
 * SpringAiTraceCollector collector = new SpringAiTraceCollector();
 * chatClient.prompt().user(question).advisors(collector).call().content();
 *
 * AgentTrace trace = collector.trace();
 * EvalTestCase testCase = trace.toTestCase(question, collector.toolDefinitions());
 * }</pre>
 *
 * <p>For a plain question, {@link SpringAiSupport#toAgentTrace(ChatClient, String)} and
 * {@link SpringAiSupport#agentTask(ChatClient)} do this for you.
 *
 * <p>A collector records exactly one call, so calls that run in parallel can never share a trace.
 * Add it to the request, not to the client's default advisors. Both {@code call()} and {@code
 * stream()} are supported. In a stream, the final answer leaves out text the model sent before a tool
 * call. If the model provider sends no response ids and a tool returns almost instantly, some of that
 * text can still end up in the answer.
 *
 * <p>When a tool throws, its call is recorded with the result {@code {"error": "<message>"}} and the
 * metadata entry {@code error=true}, so {@code ToolErrorEvaluator} counts it as failed. The exception
 * itself still reaches Spring AI unchanged.
 *
 * <p>Only tools that are part of the request are recorded, which covers tools set on the request and
 * the client's default tools. These calls are not recorded:
 *
 * <ul>
 *   <li>a call to a tool that does not exist, because Spring AI fails the request before running it
 *   <li>tools that Spring AI 1.x resolves only by name ({@code toolNames})
 *   <li>tool calls that Spring AI 2.x rejects without running the tool
 * </ul>
 */
public final class SpringAiTraceCollector implements CallAdvisor, StreamAdvisor {

    private final AtomicBoolean started = new AtomicBoolean();
    private final Object lock = new Object();

    // Guarded by lock: streamed calls run tools and emit text on different threads.
    private final List<ToolCall> toolCalls = new ArrayList<>();
    private final StringBuilder textSinceToolCall = new StringBuilder();
    private final StringBuilder textOfLastResponse = new StringBuilder();
    private String lastResponseId;
    private int responseCount;
    private List<ToolDefinition> toolDefinitions = List.of();
    private String finalResponse;

    /** Creates a collector for one {@link ChatClient} call. */
    public SpringAiTraceCollector() {}

    /**
     * Returns what the call did.
     *
     * <p>If the call failed, the trace holds the tool calls made before the failure and no final
     * response. For a streamed call, read the trace after the stream completed.
     *
     * @return the recorded trace, never null
     * @throws IllegalStateException if no call ran with this collector, so that a collector that was
     *     never added to the request does not look like an agent that called no tools
     */
    public AgentTrace trace() {
        if (!started.get()) {
            throw new IllegalStateException(
                    "No call was recorded. Add the collector to the request with .advisors(collector) and run it first.");
        }
        synchronized (lock) {
            return AgentTrace.builder()
                    .finalResponse(finalResponse)
                    .toolCalls(toolCalls)
                    .build();
        }
    }

    /**
     * Returns the tools the model could use in the recorded call, for evaluators that check tool calls
     * against their definitions.
     *
     * @return the tool definitions, or an empty list if the request had no tools
     */
    public List<ToolDefinition> toolDefinitions() {
        synchronized (lock) {
            return toolDefinitions;
        }
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalStateException if this collector already recorded a call
     */
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        start();
        ChatClientResponse response = chain.nextCall(recordTools(request));
        String text = response != null ? SpringAiSupport.textOf(response.chatResponse()) : null;
        synchronized (lock) {
            finalResponse = text;
        }
        return response;
    }

    /**
     * {@inheritDoc}
     *
     * <p>Subscribing a second time fails with an {@link IllegalStateException}.
     */
    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        return Flux.defer(() -> {
            start();
            return chain.nextStream(recordTools(request))
                    .doOnNext(this::appendText)
                    .doOnComplete(this::completeStream);
        });
    }

    /** {@inheritDoc} */
    @Override
    public String getName() {
        return "dokimosTraceCollector";
    }

    /**
     * Runs before every other advisor, so the collector sees the call once, whatever the advisors after
     * it repeat.
     */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    private void start() {
        if (!started.compareAndSet(false, true)) {
            throw new IllegalStateException(
                    "This collector already recorded a call. Create a new SpringAiTraceCollector for each call.");
        }
    }

    private void appendText(ChatClientResponse response) {
        String text = SpringAiSupport.textOf(response.chatResponse());
        if (text == null || text.isEmpty()) {
            return;
        }
        String id = response.chatResponse().getMetadata().getId();
        synchronized (lock) {
            if (responseCount == 0 || !Objects.equals(id, lastResponseId)) {
                responseCount++;
                lastResponseId = id;
                textOfLastResponse.setLength(0);
            }
            textOfLastResponse.append(text);
            textSinceToolCall.append(text);
        }
    }

    /**
     * Picks the final answer. Text streamed before a tool call is commentary, not the answer, but Spring
     * AI hands text over on another thread, so it can arrive after a fast tool finished. The response
     * ids tell the model responses apart in that case. They are ignored when there are more of them than
     * the tool calls explain, because then the provider sends a new id with every chunk.
     */
    private void completeStream() {
        synchronized (lock) {
            boolean idsSeparateResponses = responseCount > 1 && responseCount <= toolCalls.size() + 1;
            finalResponse = (idsSeparateResponses ? textOfLastResponse : textSinceToolCall).toString();
        }
    }

    private void record(ToolCall call) {
        synchronized (lock) {
            toolCalls.add(call);
            textSinceToolCall.setLength(0);
        }
    }

    private ChatClientRequest recordTools(ChatClientRequest request) {
        if (!(request.prompt().getOptions() instanceof ToolCallingChatOptions options)
                || options.getToolCallbacks() == null
                || options.getToolCallbacks().isEmpty()) {
            return request;
        }
        List<ToolCallback> tools = options.getToolCallbacks();
        List<ToolDefinition> definitions = SpringAiSupport.toToolDefinitions(
                tools.stream().map(ToolCallback::getToolDefinition).toList());
        synchronized (lock) {
            toolDefinitions = definitions;
        }
        List<ToolCallback> recording =
                tools.stream().<ToolCallback>map(RecordingToolCallback::new).toList();
        return request.mutate()
                .prompt(request.prompt()
                        .mutate()
                        .chatOptions(withToolCallbacks(options, recording))
                        .build())
                .build();
    }

    /**
     * Copies the options with other tools. Spring AI 1.x does this with {@code copy()} and a setter,
     * and 2.x replaced the setter with {@code mutate()}. Neither compiles on both, hence reflection.
     */
    private static ChatOptions withToolCallbacks(ToolCallingChatOptions options, List<ToolCallback> tools) {
        try {
            if (hasSetter()) {
                Object copy = ChatOptions.class.getMethod("copy").invoke(options);
                ToolCallingChatOptions.class
                        .getMethod("setToolCallbacks", List.class)
                        .invoke(copy, tools);
                return (ChatOptions) copy;
            }
            Object builder = ToolCallingChatOptions.class.getMethod("mutate").invoke(options);
            ToolCallingChatOptions.Builder.class
                    .getMethod("toolCallbacks", List.class)
                    .invoke(builder, tools);
            return (ChatOptions)
                    ToolCallingChatOptions.Builder.class.getMethod("build").invoke(builder);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("This Spring AI version is not supported by SpringAiTraceCollector", e);
        }
    }

    private static boolean hasSetter() {
        try {
            ToolCallingChatOptions.class.getMethod("setToolCallbacks", List.class);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    /** Runs the real tool and records the call. */
    private final class RecordingToolCallback implements ToolCallback {

        private final ToolCallback delegate;

        private RecordingToolCallback(ToolCallback delegate) {
            this.delegate = delegate;
        }

        @Override
        public org.springframework.ai.tool.definition.ToolDefinition getToolDefinition() {
            return delegate.getToolDefinition();
        }

        @Override
        public ToolMetadata getToolMetadata() {
            return delegate.getToolMetadata();
        }

        @Override
        public String call(String toolInput) {
            return call(toolInput, null);
        }

        @Override
        public String call(String toolInput, ToolContext toolContext) {
            ToolCall.Builder call = ToolCall.builder()
                    .name(getToolDefinition().name())
                    .arguments(SpringAiSupport.parseArguments(toolInput));
            String result;
            try {
                result = toolContext == null ? delegate.call(toolInput) : delegate.call(toolInput, toolContext);
            } catch (RuntimeException | Error e) {
                record(call.result(SpringAiSupport.toolErrorResult(e))
                        .metadata("error", true)
                        .build());
                throw e;
            }
            record(call.result(result).build());
            return result;
        }
    }
}
