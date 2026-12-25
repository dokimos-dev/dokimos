package dev.dokimos.embabel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.embabel.agent.api.event.AgentProcessCompletedEvent;
import com.embabel.agent.api.event.AgentProcessEvent;
import com.embabel.agent.api.event.AgentProcessFailedEvent;
import com.embabel.agent.api.event.ToolCallRequestEvent;
import com.embabel.agent.api.event.ToolCallResponseEvent;
import com.embabel.agent.core.AgentProcess;
import com.embabel.agent.core.ReplanRequestedException;
import com.embabel.agent.core.hitl.Awaitable;
import com.embabel.agent.core.hitl.AwaitableResponseException;
import com.embabel.common.ai.model.LlmOptions;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.OutputType;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import dev.dokimos.core.evaluators.agents.ToolCallValidityEvaluator;
import dev.dokimos.core.evaluators.agents.ToolErrorEvaluator;
import dev.dokimos.core.evaluators.agents.ToolTrajectoryEvaluator;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link EmbabelTraceCollector}. The tool events are real, because a mock can return a
 * result in another form than Embabel does. The events of the whole process are mocked.
 */
class EmbabelTraceCollectorTest {

    @Test
    void happyPathCapturesToolCallsInOrder() {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();

        collector.onProcessEvent(
                responseEvent("searchHotels", "{\"area\":\"EU\",\"nights\":3}", "found 5 hotels", 12L, "book"));
        collector.onProcessEvent(responseEvent("bookHotel", "{\"id\":42}", "booked", 8L, "book"));

        List<ToolCall> calls = collector.toolCalls();
        assertThat(calls).hasSize(2);

        ToolCall first = calls.get(0);
        assertThat(first.name()).isEqualTo("searchHotels");
        assertThat(first.arguments()).containsEntry("area", "EU").containsEntry("nights", 3);
        assertThat(first.result()).isEqualTo("found 5 hotels");
        assertThat(first.metadata()).containsEntry("runningTimeMillis", 12L);

        ToolCall second = calls.get(1);
        assertThat(second.name()).isEqualTo("bookHotel");
        assertThat(second.arguments()).containsEntry("id", 42);
        assertThat(second.result()).isEqualTo("booked");
    }

    @Test
    void structuredArgumentsAndJsonResultReadBackTyped() {
        // Embabel hands tool arguments over as a JSON string and the tool result as a String. The
        // collector parses the arguments into a Map and stores the result verbatim, so the typed-read
        // API added by the structured-output work works on a captured trace: argumentsAs(...) over the
        // parsed Map and resultAs(...) over the JSON result string.
        EmbabelTraceCollector collector = new EmbabelTraceCollector();
        collector.onProcessEvent(responseEvent(
                "searchHotels",
                "{\"area\":\"EU\",\"nights\":3}",
                "{\"id\":\"H1\",\"name\":\"Grand\",\"price\":120}",
                4L,
                "search"));

        ToolCall call = collector.toolCalls().get(0);

        SearchArgs args = call.argumentsAs(SearchArgs.class);
        assertThat(args).isEqualTo(new SearchArgs("EU", 3));

        // 120 in the JSON result parses structurally to the record's double field (120.0).
        Hotel hotel = call.resultAs(Hotel.class);
        assertThat(hotel).isEqualTo(new Hotel("H1", "Grand", 120.0));
    }

    @Test
    void jsonArrayResultReadsBackAsTypedListViaOutputType() {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();
        collector.onProcessEvent(responseEvent("listHotels", "{}", "[{\"id\":\"H1\"},{\"id\":\"H2\"}]", 2L, "search"));

        ToolCall call = collector.toolCalls().get(0);
        List<HotelRef> hotels = call.resultAs(new OutputType<List<HotelRef>>() {});
        assertThat(hotels).containsExactly(new HotelRef("H1"), new HotelRef("H2"));
    }

    @Test
    void failureResultSetsErrorMetadataAndNoThrow() {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();

        assertThatCode(() -> collector.onProcessEvent(
                        responseEvent("searchHotels", "{}", new IllegalStateException("upstream down"), 5L, "search")))
                .doesNotThrowAnyException();

        ToolCall call = collector.toolCalls().get(0);
        assertThat(call.result()).isEqualTo("{\"error\":\"upstream down\"}");
        assertThat(call.metadata()).containsEntry("error", true);
    }

    @Test
    void failureWithoutMessageNamesTheException() {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();
        collector.onProcessEvent(responseEvent("searchHotels", "{}", new IllegalStateException(" "), 5L, "search"));

        ToolCall call = collector.toolCalls().get(0);
        assertThat(call.result()).isEqualTo("{\"error\":\"java.lang.IllegalStateException\"}");
        assertThat(call.metadata()).containsEntry("error", true);
    }

    @Test
    void controlFlowSignalsAreNotFailures() {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();
        collector.onProcessEvent(
                responseEvent("searchHotels", "{}", new ReplanRequestedException("need dates"), 5L, "search"));
        collector.onProcessEvent(
                responseEvent("bookHotel", "{}", new AwaitableResponseException(mock(Awaitable.class)), 5L, "book"));

        ToolCall replan = collector.toolCalls().get(0);
        assertThat(replan.result()).isEqualTo("need dates");
        assertThat(replan.metadata()).doesNotContainKeys("error", "pending");
        ToolCall waiting = collector.toolCalls().get(1);
        assertThat(waiting.metadata()).containsEntry("pending", true).doesNotContainKey("error");
        EvalTestCase testCase = collector.trace().toTestCase("book me a hotel", List.of());
        assertThat(ToolErrorEvaluator.builder().build().evaluate(testCase).score())
                .isEqualTo(1.0);
    }

    @Test
    void callsThatFinishAtTheSameTimeAreAllRecorded() throws InterruptedException {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();
        ToolCallResponseEvent event = responseEvent("searchHotels", "{}", "ok", 1L, "search");
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(8);
        for (int i = 0; i < 8; i++) {
            threads.execute(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    return;
                }
                for (int call = 0; call < 5_000; call++) {
                    collector.onProcessEvent(event);
                }
            });
        }
        start.countDown();
        threads.shutdown();
        while (!threads.awaitTermination(1, TimeUnit.MILLISECONDS)) {
            collector.trace();
        }

        assertThat(collector.toolCalls()).hasSize(40_000);
    }

    @Test
    void blankAndMalformedInputYieldEmptyArguments() {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();

        collector.onProcessEvent(responseEvent("a", "   ", "ok", 1L, "x"));
        collector.onProcessEvent(responseEvent("b", "not json", "ok", 1L, "x"));

        assertThat(collector.toolCalls()).hasSize(2);
        assertThat(collector.toolCalls())
                .allSatisfy(c -> assertThat(c.arguments()).isEmpty());
    }

    @Test
    void completionEventSetsFinalResponse() {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();

        AgentProcessCompletedEvent completed = mock(AgentProcessCompletedEvent.class);
        when(completed.getResult()).thenReturn("final answer");
        collector.onProcessEvent(completed);

        assertThat(collector.trace().finalResponse()).isEqualTo("final answer");
    }

    @Test
    void noEventsYieldsEmptyTraceAndNoThrow() {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();

        AgentTrace trace = collector.trace();
        assertThat(trace.toolCalls()).isEmpty();
        assertThat(trace.finalResponse()).isNull();
    }

    @Test
    void requestWithNoResponseIsSilentlyDropped() {
        // A ToolCallRequestEvent without a matching response event maps to no ToolCall: only
        // response events are recorded. This is the documented silent-drop contract.
        EmbabelTraceCollector collector = new EmbabelTraceCollector();

        ToolCallRequestEvent request = mock(ToolCallRequestEvent.class);
        lenient().when(request.getTool()).thenReturn("searchHotels");
        AgentProcessEvent requestAsProcessEvent = mock(AgentProcessEvent.class);

        collector.onProcessEvent(requestAsProcessEvent);

        assertThat(collector.toolCalls()).isEmpty();
    }

    @Test
    void unrelatedEventsAreIgnored() {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();

        AgentProcessFailedEvent failed = mock(AgentProcessFailedEvent.class);
        AgentProcessEvent plain = mock(AgentProcessEvent.class);

        assertThatCode(() -> {
                    collector.onProcessEvent(failed);
                    collector.onProcessEvent(plain);
                })
                .doesNotThrowAnyException();

        assertThat(collector.toolCalls()).isEmpty();
        assertThat(collector.trace().finalResponse()).isNull();
    }

    @Test
    void toToolDefinitionsSynthesizesEmptySchemaDefinitions() {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();
        collector.onProcessEvent(responseEvent("searchHotels", "{}", "ok", 1L, "x"));
        collector.onProcessEvent(responseEvent("bookHotel", "{}", "ok", 1L, "x"));
        collector.onProcessEvent(responseEvent("searchHotels", "{}", "ok", 1L, "x"));

        List<ToolDefinition> defs = EmbabelSupport.toToolDefinitions(collector);
        assertThat(defs).hasSize(2);
        assertThat(defs).extracting(ToolDefinition::name).containsExactly("searchHotels", "bookHotel");
        assertThat(defs).allSatisfy(d -> {
            assertThat(d.name()).isNotBlank();
            assertThat(d.inputSchema()).isEmpty();
        });
    }

    @Test
    void roundTripThroughRealEvaluators() {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();
        collector.onProcessEvent(responseEvent("searchHotels", "{\"area\":\"EU\"}", "found", 3L, "search"));
        collector.onProcessEvent(responseEvent("bookHotel", "{\"id\":42}", "booked", 2L, "book"));

        AgentTrace trace = collector.trace();
        List<ToolDefinition> tools = EmbabelSupport.toToolDefinitions(collector);

        EvalTestCase validityCase = trace.toTestCase("book me a hotel", tools);
        assertThatCode(() -> ToolCallValidityEvaluator.builder().build().evaluate(validityCase))
                .doesNotThrowAnyException();

        // The trajectory evaluator needs an expected trajectory in expectedOutputs; supply one that
        // matches the captured calls and assert a perfect score.
        EvalTestCase trajectoryCase = EvalTestCase.builder()
                .input("book me a hotel")
                .actualOutputs(trace.toOutputMap())
                .expectedOutput("toolCalls", trace.toolCalls())
                .build();
        assertThat(ToolTrajectoryEvaluator.builder()
                        .matchMode(ToolTrajectoryEvaluator.MatchMode.STRICT)
                        .build()
                        .evaluate(trajectoryCase)
                        .score())
                .isEqualTo(1.0);
    }

    @Test
    void reusedCollectorDoesNotLeakAcrossRunsAfterReset() {
        EmbabelTraceCollector collector = new EmbabelTraceCollector();

        collector.onProcessEvent(responseEvent("searchHotels", "{}", "a", 1L, "x"));
        AgentProcessCompletedEvent firstDone = mock(AgentProcessCompletedEvent.class);
        when(firstDone.getResult()).thenReturn("run one");
        collector.onProcessEvent(firstDone);
        assertThat(collector.toolCalls()).hasSize(1);
        assertThat(collector.trace().finalResponse()).isEqualTo("run one");

        collector.reset();
        assertThat(collector.toolCalls()).isEmpty();
        assertThat(collector.observedToolNames()).isEmpty();
        assertThat(collector.trace().finalResponse()).isNull();

        collector.onProcessEvent(responseEvent("bookHotel", "{}", "b", 1L, "x"));
        assertThat(collector.toolCalls()).hasSize(1);
        assertThat(collector.toolCalls().get(0).name()).isEqualTo("bookHotel");
        assertThat(collector.observedToolNames()).containsExactly("bookHotel");
    }

    // --- helpers ---------------------------------------------------------------------------------

    /**
     * Builds the event that Embabel publishes after a tool ran. The result is the text that the tool
     * returned, or the exception that it threw. Kotlin mangles the name of {@code responseEvent}, so Java
     * can only call it by reflection.
     */
    static ToolCallResponseEvent responseEvent(
            String toolName, String toolInput, Object result, long runningTimeMillis, String actionName) {
        ToolCallRequestEvent request = new ToolCallRequestEvent(
                mock(AgentProcess.class), null, toolName, null, toolInput, new LlmOptions(), "corr-" + toolName);
        try {
            Object kotlinResult = result instanceof Throwable failure
                    ? Class.forName("kotlin.ResultKt")
                            .getMethod("createFailure", Throwable.class)
                            .invoke(null, failure)
                    : result;
            Method responseEvent = Arrays.stream(ToolCallRequestEvent.class.getMethods())
                    .filter(method -> method.getName().startsWith("responseEvent"))
                    .findFirst()
                    .orElseThrow();
            return (ToolCallResponseEvent)
                    responseEvent.invoke(request, kotlinResult, Duration.ofMillis(runningTimeMillis));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    // --- typed-read fixtures ---------------------------------------------------------------------

    record SearchArgs(String area, int nights) {}

    record Hotel(String id, String name, double price) {}

    record HotelRef(String id) {}
}
