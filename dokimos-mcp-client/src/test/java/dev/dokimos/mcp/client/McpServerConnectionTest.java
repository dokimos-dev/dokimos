package dev.dokimos.mcp.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.JudgeLM;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import dev.dokimos.core.evaluators.agents.ToolDescriptionReliabilityEvaluator;
import dev.dokimos.core.evaluators.agents.ToolErrorEvaluator;
import dev.dokimos.core.evaluators.agents.ToolNameReliabilityEvaluator;
import io.modelcontextprotocol.client.transport.ServerParameters;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Talks to {@link FixtureServer}, which runs as a real process. */
@Timeout(60)
class McpServerConnectionTest {

    private static final Duration LONG = Duration.ofSeconds(30);

    @TempDir
    Path directory;

    @Test
    void loadsTheToolsOfAllPages() {
        try (McpServerConnection server = start("normal")) {
            List<ToolDefinition> tools = server.toolDefinitions();

            assertThat(tools).extracting(ToolDefinition::name).containsExactly("get_weather", "do_it", "fail", "image");
            ToolDefinition weather = tools.get(0);
            assertThat(weather.description()).startsWith("Returns the current weather");
            assertThat(weather.parameterNames()).containsExactly("city");
            assertThat(weather.requiredParameters()).containsExactly("city");
            assertThat(weather.parameterSchema("city"))
                    .containsEntry("type", "string")
                    .containsEntry("description", "The name of the city");
            assertThat(tools.get(1).description()).isEmpty();
        }
    }

    @Test
    void theToolsFitTheReliabilityEvaluators() {
        try (McpServerConnection server = start("normal")) {
            EvalTestCase testCase = EvalTestCase.builder()
                    .input("tools")
                    .metadata("tools", server.toolDefinitions())
                    .build();
            List<String> prompts = new ArrayList<>();
            JudgeLM judge = prompt -> {
                prompts.add(prompt);
                return "{\"score\": 1.0, \"reason\": \"ok\"}";
            };

            ToolNameReliabilityEvaluator.builder().judge(judge).build().evaluate(testCase);
            ToolDescriptionReliabilityEvaluator.builder().judge(judge).build().evaluate(testCase);

            assertThat(prompts).anyMatch(prompt -> prompt.contains("get_weather"));
            assertThat(prompts).anyMatch(prompt -> prompt.contains("The name of the city"));
        }
    }

    @Test
    void stopsWhenTheServerRepeatsAPage() {
        try (McpServerConnection server = start("endless")) {
            assertThatThrownBy(server::toolDefinitions)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("'same' twice");
        }
    }

    @Test
    void reportsAServerWithoutTools() {
        try (McpServerConnection server = start("no-tools")) {
            assertThatThrownBy(server::toolDefinitions)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("tools capability");
            assertThatThrownBy(() -> server.callTool("get_weather", Map.of()))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void recordsASuccessfulCall() {
        try (McpServerConnection server = start("normal")) {
            ToolCall call = server.callTool("get_weather", Map.of("city", "Zürich"));

            assertThat(call.name()).isEqualTo("get_weather");
            assertThat(call.arguments()).containsEntry("city", "Zürich");
            assertThat(call.result()).isEqualTo("Sunny in Zürich");
            assertThat(call.metadata()).isEmpty();
            assertThat(errorScore(call)).isEqualTo(1.0);
        }
    }

    @Test
    void tellsAToolErrorFromAProtocolError() {
        try (McpServerConnection server = start("normal")) {
            ToolCall toolError = server.callTool("fail", null);
            ToolCall protocolError = server.callTool("missing", Map.of());

            assertThat(toolError.result()).isEqualTo("The database is down");
            assertThat(toolError.metadata()).containsOnly(Map.entry("error", true), Map.entry("errorType", "tool"));
            assertThat(errorScore(toolError)).isZero();
            assertThat(protocolError.result()).isEqualTo("{\"error\":\"Unknown tool: missing\"}");
            assertThat(protocolError.metadata())
                    .containsOnly(
                            Map.entry("error", true),
                            Map.entry("errorType", "protocol"),
                            Map.entry("errorCode", -32602));
            assertThat(errorScore(protocolError)).isZero();
        }
    }

    @Test
    void describesContentThatIsNotText() {
        try (McpServerConnection server = start("normal")) {
            ToolCall call = server.callTool("image", Map.of());

            assertThat(call.result().lines())
                    .containsExactly(
                            "The chart:",
                            "[image]",
                            "[audio]",
                            "[resource_link: file:///a.pdf]",
                            "Text of b",
                            "[resource: file:///c.bin]");
            assertThat(errorScore(call)).isEqualTo(1.0);
        }
    }

    @Test
    void aSuccessWithoutTextIsNotAFailure() {
        try (McpServerConnection server = start("normal")) {
            ToolCall nothing = server.callTool("nothing", Map.of());
            ToolCall structured = server.callTool("structured", Map.of());
            ToolCall both = server.callTool("both", Map.of());

            assertThat(nothing.result()).isEqualTo("[no content]");
            assertThat(structured.result()).isEqualTo("{\"degrees\":21}");
            assertThat(structured.metadata()).isEmpty();
            assertThat(both.result()).isEqualTo("21 degrees");
            assertThat(both.metadata()).containsOnlyKeys("structuredContent");
            assertThat(errorScore(nothing, structured, both)).isEqualTo(1.0);
        }
    }

    @Test
    void aSuccessWithBlankTextIsNotAFailure() {
        try (McpServerConnection server = start("normal")) {
            ToolCall blank = server.callTool("blank", Map.of());
            ToolCall structured = server.callTool("blank_structured", Map.of());

            assertThat(blank.result()).isEqualTo("[no content]");
            assertThat(structured.result()).isEqualTo("{\"degrees\":21}");
            assertThat(errorScore(blank, structured)).isEqualTo(1.0);
        }
    }

    @Test
    void describesAProtocolErrorWithoutAMessage() {
        try (McpServerConnection server = start("normal")) {
            ToolCall call = server.callTool("blank_error", Map.of());

            assertThat(call.result()).isEqualTo("{\"error\":\"unknown\"}");
            assertThat(call.metadata()).containsEntry("errorType", "protocol").containsEntry("errorCode", -32603);
        }
    }

    /** An outage says nothing about the tool, so it must not become a failed call. */
    @ParameterizedTest
    @CsvSource({
        "stray_line, 'printed a line that is not a protocol message to standard output: DEBUG: handling the call'",
        "stray_json, 'printed a line that is not a protocol message to standard output: {\"level\": \"debug\"}'",
        "too_large, which is too large",
        "close_output, closed its standard output"
    })
    @Timeout(15)
    void throwsAtOnceWhenTheServerBreaksTheConnection(String tool, String reason) throws Exception {
        try (McpServerConnection server = start("normal")) {
            assertThatThrownBy(() -> server.callTool(tool, Map.of()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(reason);
            assertThatThrownBy(() -> server.callTool("get_weather", Map.of("city", "Bern")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(reason);
            assertThatThrownBy(server::toolDefinitions)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(reason);
            assertThatThrownBy(() -> McpSupport.callTool(server.client(), "get_weather", Map.of()))
                    .isInstanceOf(RuntimeException.class);
            assertGone(processes());
        }
    }

    @Test
    @Timeout(30)
    void harmlessOutputDoesNotBreakTheConnection() {
        try (McpServerConnection server = start("normal")) {
            assertThat(server.callTool("empty_line", Map.of()).result()).isEqualTo("ok");
            assertThat(server.callTool("large", Map.of()).result()).hasSize(18_000_000);
            assertThat(server.callTool("close_errors", Map.of()).result()).isEqualTo("ok");
            assertThat(server.callTool("get_weather", Map.of("city", "Bern")).result())
                    .isEqualTo("Sunny in Bern");
        }
    }

    /** The arguments do not fit into the pipe, so writing them blocks. */
    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void timesOutAndStopsWhenTheServerNoLongerReads() throws Exception {
        try (McpServerConnection server = start("stubborn", Duration.ofSeconds(3))) {
            server.callTool("stop_reading", Map.of());

            ToolCall call = server.callTool("get_weather", Map.of("city", "x".repeat(1_000_000)));

            assertThat(call.metadata()).containsEntry("errorType", "timeout");
        }
        assertGone(processes());
    }

    @Test
    @Timeout(15)
    void aCallThatIsClosedIsNotACrash() throws Exception {
        McpServerConnection server = start("normal");
        CompletableFuture<ToolCall> call = CompletableFuture.supplyAsync(() -> server.callTool("hang", Map.of()));
        Thread.sleep(500);
        server.close();

        assertThatThrownBy(call::join)
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
    }

    @Test
    void recordsATimeoutAndKeepsTheConnection() {
        try (McpServerConnection server = start("normal", Duration.ofSeconds(3))) {
            ToolCall call = server.callTool("hang", Map.of());

            assertThat(call.metadata()).containsEntry("error", true).containsEntry("errorType", "timeout");
            assertThat(errorScore(call)).isZero();
            assertThat(server.callTool("get_weather", Map.of("city", "Bern")).result())
                    .isEqualTo("Sunny in Bern");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"crash", "crash_while_answering", "delayed_crash_while_answering"})
    @Timeout(15)
    void recordsACrashWithoutWaitingForTheTimeout(String tool) {
        try (McpServerConnection server = start("normal")) {
            ToolCall call = server.callTool(tool, Map.of());

            assertThat(call.metadata()).containsEntry("error", true).containsEntry("errorType", "crash");
            assertThat(call.result()).contains("exit code 9");
            assertThatThrownBy(() -> server.callTool("get_weather", Map.of()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("ended with exit code 9");
        }
    }

    /** The output does not end with the server in this case. */
    @Test
    @Timeout(15)
    void noticesACrashWhileAChildKeepsTheOutputOpen() throws Exception {
        try (McpServerConnection server = start("with-child-output")) {
            ToolCall call = server.callTool("crash", Map.of());

            assertThat(call.metadata()).containsEntry("errorType", "crash");
        } finally {
            processes().forEach(ProcessHandle::destroyForcibly);
        }
    }

    @Test
    @Timeout(15)
    void throwsWhenTheServerClosesItsInput() {
        try (McpServerConnection server = start("normal")) {
            assertThat(server.callTool("close_input", Map.of()).result()).isEqualTo("ok");

            assertThatThrownBy(() -> server.callTool("get_weather", Map.of("city", "Bern")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("stopped reading its standard input");
        }
    }

    @Test
    void doesNotBlameTheServerForArgumentsThatAreNotJson() {
        try (McpServerConnection server = start("normal")) {
            assertThatThrownBy(() -> server.callTool("get_weather", Map.of("city", new Object())))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("as JSON");
            assertThat(server.callTool("get_weather", Map.of("city", "Bern")).result())
                    .isEqualTo("Sunny in Bern");
        }
    }

    @Test
    void keepsAnAnswerThatWasSentBeforeTheServerEnded() {
        try (McpServerConnection server = start("normal")) {
            ToolCall call = server.callTool("answer_and_exit", Map.of());

            assertThat(call.result()).hasSize(6_000_000);
            assertThat(call.metadata()).isEmpty();
        }
    }

    @Test
    void passesOnlyBasicEnvironmentVariables() {
        try (McpServerConnection server = start("normal")) {
            List<String> names =
                    List.of(server.callTool("environment", Map.of()).result().split(","));

            assertThat(names).contains("PATH", "FIXTURE_TOKEN");
            assertThat(System.getenv()).containsKey("DOKIMOS_TEST_SECRET");
            assertThat(names).doesNotContain("DOKIMOS_TEST_SECRET");
        }
    }

    @Test
    void parallelCallsGetTheirOwnAnswers() {
        try (McpServerConnection server = start("normal")) {
            List<String> results = IntStream.range(0, 200)
                    .parallel()
                    .mapToObj(i -> server.callTool("get_weather", Map.of("city", "city" + i)))
                    .map(ToolCall::result)
                    .toList();

            assertThat(results)
                    .isEqualTo(IntStream.range(0, 200)
                            .mapToObj(i -> "Sunny in city" + i)
                            .toList());
        }
    }

    @Test
    void stopsTheServerOnClose() throws Exception {
        long threads = blockingThreads();
        McpServerConnection server = start("normal");
        List<ProcessHandle> processes = processes();
        assertThat(processes).hasSize(1).allMatch(ProcessHandle::isAlive);

        server.close();
        server.close();

        assertGone(processes);
        assertThat(blockingThreads()).isLessThanOrEqualTo(threads);
        assertThatThrownBy(server::toolDefinitions)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
    }

    @Test
    void stopsTheProcessesOfTheServer() throws Exception {
        McpServerConnection server = start("with-child");
        List<ProcessHandle> processes = processes();
        assertThat(processes).hasSize(2).allMatch(ProcessHandle::isAlive);

        server.close();

        assertGone(processes);
    }

    @Test
    void killsAServerThatIgnoresTheSignal() throws Exception {
        long threads = blockingThreads();
        McpServerConnection server = start("stubborn");
        List<ProcessHandle> processes = processes();

        server.close();

        assertGone(processes);
        assertThat(blockingThreads()).isLessThanOrEqualTo(threads);
    }

    /** Such as a server in Docker, which does not get the signal. */
    @Test
    void closesTheInputOfAServerThatIgnoresTheSignal() throws Exception {
        McpServerConnection server = start("ends-with-input");
        List<ProcessHandle> processes = processes();

        server.close();

        assertGone(processes);
        assertThat(directory.resolve("pids.end")).exists();
    }

    @Test
    void stopsTheServerWhenTheThreadIsInterrupted() throws Exception {
        long threads = blockingThreads();
        McpServerConnection server = start("normal");
        List<ProcessHandle> processes = processes();

        Thread.currentThread().interrupt();
        server.close();

        assertThat(Thread.interrupted()).isTrue();
        assertGone(processes);
        assertThat(blockingThreads()).isLessThanOrEqualTo(threads);
    }

    @Test
    void stopsAServerThatNeverAnswers() throws Exception {
        assertThatThrownBy(() -> start("silent", Duration.ofSeconds(3)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("did not answer within 3000 ms");

        assertGone(processes());
    }

    @Test
    @Timeout(15)
    void reportsAServerThatEndsAtOnce() {
        assertThatThrownBy(() -> start("exits"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ended with exit code 3")
                .hasMessageContaining("Missing WEATHER_API_KEY")
                .hasMessageContaining("line 100")
                .hasMessageNotContaining("line 50 ")
                .satisfies(e -> assertThat(e.getMessage()).hasSizeLessThan(4_000));
    }

    @Test
    @Timeout(15)
    void reportsAServerThatPrintsBeforeItStarts() throws Exception {
        assertThatThrownBy(() -> start("banner"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("to standard output: Server listening on stdio");

        assertGone(processes());
    }

    @Test
    @Timeout(15)
    void reportsACommandThatDoesNotExist() {
        assertThatThrownBy(() -> McpServerConnection.stdio("no-such-command-here"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'no-such-command-here': the command could not be started")
                .hasStackTraceContaining("Cannot run program");
    }

    @Test
    void rejectsATimeoutThatIsNotPositive() {
        ServerParameters parameters = ServerParameters.builder("java").build();

        assertThatThrownBy(() -> McpServerConnection.stdio(parameters, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> McpServerConnection.stdio(parameters, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private McpServerConnection start(String mode) {
        return start(mode, LONG);
    }

    private McpServerConnection start(String mode, Duration timeout) {
        return McpServerConnection.stdio(FixtureServer.parameters(pidFile(), mode), timeout);
    }

    private Path pidFile() {
        return directory.resolve("pids");
    }

    private List<ProcessHandle> processes() throws Exception {
        return Files.readAllLines(pidFile()).stream()
                .flatMap(pid -> ProcessHandle.of(Long.parseLong(pid)).stream())
                .toList();
    }

    private static void assertGone(List<ProcessHandle> processes) throws Exception {
        for (int i = 0; i < 50 && processes.stream().anyMatch(ProcessHandle::isAlive); i++) {
            Thread.sleep(100);
        }
        assertThat(processes).noneMatch(ProcessHandle::isAlive);
    }

    /** Counts the threads that would keep a program running. The SDK ends its threads a moment after a close. */
    private static long blockingThreads() throws Exception {
        long count = Long.MAX_VALUE;
        for (int i = 0; i < 20; i++) {
            count = Math.min(
                    count,
                    Thread.getAllStackTraces().keySet().stream()
                            .filter(thread -> thread.isAlive() && !thread.isDaemon())
                            .count());
            Thread.sleep(50);
        }
        return count;
    }

    private static double errorScore(ToolCall... calls) {
        AgentTrace trace = AgentTrace.builder().toolCalls(List.of(calls)).build();
        return ToolErrorEvaluator.builder()
                .build()
                .evaluate(EvalTestCase.builder()
                        .input("run")
                        .actualOutputs(trace.toOutputMap())
                        .build())
                .score();
    }
}
