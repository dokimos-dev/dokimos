package dev.dokimos.embabel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.embabel.agent.api.channel.DevNullOutputChannel;
import com.embabel.agent.api.common.PlatformServices;
import com.embabel.agent.api.event.AgenticEventListener;
import com.embabel.agent.api.tool.Tool;
import com.embabel.agent.api.tool.ToolCallContext;
import com.embabel.agent.core.AgentProcess;
import com.embabel.agent.core.ProcessContext;
import com.embabel.agent.core.ProcessOptions;
import com.embabel.agent.spi.OperationScheduler;
import com.embabel.agent.spi.support.DefaultToolDecorator;
import com.embabel.common.ai.model.LlmOptions;
import com.embabel.common.util.StringTransformer;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.evaluators.agents.ToolErrorEvaluator;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/** Calls tools the way an Embabel agent does, so that Embabel itself publishes the events. */
class EmbabelTraceWiringTest {

    @Test
    void recordsWhatAToolReturnsAndThatItFails() {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();
        AgentProcess process = processWith(collector);

        call(process, tool("weather", () -> "sunny"));
        call(process, tool("forecast", () -> {
            throw new IllegalStateException("no forecast");
        }));

        AgentTrace trace = collector.trace();
        assertThat(trace.toolCalls())
                .extracting(ToolCall::name, ToolCall::result, call -> call.metadata()
                        .get("error"))
                .containsExactly(
                        tuple("weather", "sunny", null), tuple("forecast", "{\"error\":\"no forecast\"}", true));
        var result = ToolErrorEvaluator.builder().build().evaluate(trace.toTestCase("Will it rain?", List.of()));
        assertThat(result.score()).isEqualTo(0.5);
    }

    private static AgentProcess processWith(EmbabelTraceCollector collector) {
        PlatformServices services = mock(PlatformServices.class, RETURNS_DEEP_STUBS);
        when(services.getOperationScheduler()).thenReturn(OperationScheduler.Companion.getPRONTO());
        when(services.getEventListener()).thenReturn(new AgenticEventListener() {});
        AgentProcess process = mock(AgentProcess.class);
        ProcessOptions options = EmbabelSupport.attach(new ProcessOptions(), collector);
        ProcessContext context = new ProcessContext(options, services, DevNullOutputChannel.INSTANCE, process);
        when(process.getProcessContext()).thenReturn(context);
        return process;
    }

    private static void call(AgentProcess process, Tool tool) {
        new DefaultToolDecorator(null, null, StringTransformer.Companion.getIDENTITY())
                .decorate(tool, process, null, new LlmOptions())
                .call("{}", ToolCallContext.EMPTY);
    }

    private static Tool tool(String name, Supplier<String> action) {
        return new Tool() {
            @Override
            public Definition getDefinition() {
                return Definition.Companion.create(name, name, InputSchema.Companion.empty());
            }

            @Override
            public Metadata getMetadata() {
                return Metadata.DEFAULT;
            }

            @Override
            public Result call(String input) {
                return Result.Companion.text(action.get());
            }

            @Override
            public Result call(String input, ToolCallContext context) {
                return call(input);
            }
        };
    }
}
