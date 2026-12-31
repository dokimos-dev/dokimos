package dev.dokimos.core.evaluators.agents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.evaluators.EvaluationException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ToolErrorEvaluatorTest {

    private static EvalTestCase of(List<ToolCall> calls) {
        return EvalTestCase.builder().actualOutput("toolCalls", calls).build();
    }

    private static ToolCall withResult(String name, String result) {
        return ToolCall.builder().name(name).result(result).build();
    }

    @Test
    @DisplayName("all successful results score 1.0")
    void allSucceed() {
        var result = ToolErrorEvaluator.builder()
                .build()
                .evaluate(of(List.of(withResult("a", "{\"ok\":true}"), withResult("b", "done"))));
        assertThat(result.score()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("null or blank result counts as error by default")
    void blankIsError() {
        var result = ToolErrorEvaluator.builder()
                .build()
                .evaluate(of(List.of(withResult("a", "done"), ToolCall.of("b", Map.of()))));
        assertThat(result.score()).isEqualTo(0.5);
    }

    @Test
    @DisplayName("blank tolerated when treatBlankAsError is false")
    void blankTolerated() {
        var result = ToolErrorEvaluator.builder()
                .treatBlankAsError(false)
                .build()
                .evaluate(of(List.of(ToolCall.of("b", Map.of()))));
        assertThat(result.score()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("JSON top-level error field is detected")
    void jsonErrorField() {
        var result = ToolErrorEvaluator.builder()
                .build()
                .evaluate(of(List.of(withResult("a", "{\"error\":\"not found\"}"), withResult("b", "ok"))));
        assertThat(result.score()).isEqualTo(0.5);
    }

    @Test
    @DisplayName("the word error inside a value is not a false positive")
    void noSubstringFalsePositive() {
        var result = ToolErrorEvaluator.builder()
                .build()
                .evaluate(of(List.of(withResult("a", "{\"message\":\"no error occurred\"}"))));
        assertThat(result.score()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("custom error detector fires")
    void customDetector() {
        var result = ToolErrorEvaluator.builder()
                .errorDetector(r -> r.contains("HTTP 500"))
                .build()
                .evaluate(of(List.of(withResult("a", "HTTP 500 internal"), withResult("b", "HTTP 200"))));
        assertThat(result.score()).isEqualTo(0.5);
    }

    @Test
    @DisplayName("empty tool calls score 1.0")
    void empty() {
        EvalResult result = ToolErrorEvaluator.builder().build().evaluate(of(List.of()));
        assertThat(result.score()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a JSON error field set to null is not treated as an error")
    void jsonErrorFieldNull() {
        var result = ToolErrorEvaluator.builder()
                .build()
                .evaluate(of(List.of(withResult("a", "{\"error\":null,\"data\":1}"))));
        assertThat(result.score()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a JSON array result is not treated as an error")
    void jsonArrayResult() {
        var result = ToolErrorEvaluator.builder().build().evaluate(of(List.of(withResult("a", "[{\"error\":\"x\"}]"))));
        assertThat(result.score()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("all calls failing scores 0.0")
    void allFail() {
        var result = ToolErrorEvaluator.builder()
                .build()
                .evaluate(of(List.of(withResult("a", "{\"error\":\"boom\"}"), ToolCall.of("b", Map.of()))));
        assertThat(result.score()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("JSON error detection can be disabled")
    void jsonDetectionDisabled() {
        var result = ToolErrorEvaluator.builder()
                .detectJsonErrorField(false)
                .build()
                .evaluate(of(List.of(withResult("a", "{\"error\":\"ignored\"}"))));
        assertThat(result.score()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a custom tool calls key is honored")
    void customKey() {
        var testCase = EvalTestCase.builder()
                .actualOutput("calls", List.of(withResult("a", "done"), ToolCall.of("b", Map.of())))
                .build();
        var result = ToolErrorEvaluator.builder().toolCallsKey("calls").build().evaluate(testCase);
        assertThat(result.score()).isEqualTo(0.5);
    }

    @Test
    @DisplayName("per-call metadata records the failing tool and reason")
    void perCallMetadata() {
        var result = ToolErrorEvaluator.builder()
                .build()
                .evaluate(of(List.of(withResult("ok_tool", "fine"), withResult("bad_tool", "{\"error\":\"nope\"}"))));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> perCall =
                (List<Map<String, Object>>) result.metadata().get("results");
        assertThat(perCall).hasSize(2);
        assertThat(perCall.get(0)).containsEntry("toolName", "ok_tool").containsEntry("errored", false);
        assertThat(perCall.get(1)).containsEntry("toolName", "bad_tool").containsEntry("errored", true);
        assertThat(perCall.get(1).get("reason").toString()).isNotBlank();
    }

    @Test
    @DisplayName("tool calls supplied as maps are accepted")
    void mapInput() {
        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(Map.of("name", "a", "result", "done")))
                .build();
        var result = ToolErrorEvaluator.builder().build().evaluate(testCase);
        assertThat(result.score()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a structured map result with a top-level error field is detected through the fromMap path")
    void mapInputWithStructuredErrorResult() {
        // A dataset-sourced tool call whose result is a structured Map (not a String) flows through
        // AgentEvalCasts -> ToolCall.fromMap, which serializes the Map to compact JSON ({"error":"boom"}).
        // errorReason then parses that valid JSON and flags the top-level "error" field. This is exactly
        // the regression surface: fromMap previously rendered the Map as a non-JSON toString() that
        // readTree could not parse, silently scoring the call as a success. Pin the structured-result
        // detection so that flip stays intentional.
        var testCase = EvalTestCase.builder()
                .actualOutput(
                        "toolCalls",
                        List.of(
                                Map.of("name", "a", "result", Map.of("error", "boom")),
                                Map.of("name", "b", "result", "ok")))
                .build();
        var result = ToolErrorEvaluator.builder().build().evaluate(testCase);
        assertThat(result.score()).isEqualTo(0.5);
    }

    @Test
    @DisplayName("missing toolCalls throws EvaluationException")
    void missingKey() {
        var testCase = EvalTestCase.builder().actualOutput("output", "x").build();
        assertThatThrownBy(() -> ToolErrorEvaluator.builder().build().evaluate(testCase))
                .isInstanceOf(EvaluationException.class)
                .hasMessageContaining("toolCalls");
    }

    @Test
    @DisplayName("a call that is marked as failed in its metadata counts as error")
    void errorMetadata() {
        var throwing = ToolCall.builder()
                .name("a")
                .result("connection refused")
                .metadata("error", true)
                .build();
        var withMessage =
                ToolCall.builder().name("b").metadata("error", "timed out").build();
        var fine = ToolCall.builder()
                .name("c")
                .result("done")
                .metadata("error", false)
                .build();

        var result = ToolErrorEvaluator.builder()
                .treatBlankAsError(false)
                .detectJsonErrorField(false)
                .build()
                .evaluate(of(List.of(throwing, withMessage, fine, withResult("d", "done"))));

        assertThat(result.score()).isEqualTo(0.5);
        @SuppressWarnings("unchecked")
        var perCall = (List<Map<String, Object>>) result.metadata().get("results");
        assertThat(perCall.stream().map(r -> r.get("reason")).toList())
                .isEqualTo(List.of("The call was marked as failed.", "The call failed: timed out", "", ""));
    }

    @Test
    @DisplayName("the mark also works for tool calls read from a dataset")
    void errorMetadataFromMaps() {
        var testCase = EvalTestCase.builder()
                .actualOutput(
                        "toolCalls", List.of(Map.of("name", "a", "result", "boom", "metadata", Map.of("error", true))))
                .build();

        assertThat(ToolErrorEvaluator.builder().build().evaluate(testCase).score())
                .isEqualTo(0.0);
    }

    @Test
    @DisplayName("the text false in the metadata is not an error")
    void errorMetadataFalseAsText() {
        var call = ToolCall.builder()
                .name("a")
                .result("done")
                .metadata("error", "false")
                .build();

        assertThat(ToolErrorEvaluator.builder()
                        .build()
                        .evaluate(of(List.of(call)))
                        .score())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("a JSON error field set to false is not treated as an error")
    void jsonErrorFieldFalse() {
        var result = ToolErrorEvaluator.builder()
                .build()
                .evaluate(of(
                        List.of(withResult("a", "{\"error\":false,\"data\":1}"), withResult("b", "{\"error\":true}"))));
        assertThat(result.score()).isEqualTo(0.5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\" \"", "[]", "{}", "0", "false", "\"false\"", "null"})
    @DisplayName("an empty JSON error field is not an error")
    void emptyJsonErrorField(String value) {
        var call = withResult("a", "{\"error\":" + value + ",\"data\":1}");
        assertThat(score(call)).isEqualTo(1.0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"boom\"", "[\"boom\"]", "{\"code\":1}", "500", "true"})
    @DisplayName("any other JSON error field is an error")
    void filledJsonErrorField(String value) {
        assertThat(score(withResult("a", "{\"error\":" + value + "}"))).isEqualTo(0.0);
    }

    @Test
    @DisplayName("an MCP result with isError is an error")
    void mcpIsError() {
        assertThat(score(
                        withResult("a", "{\"content\":[],\"isError\":true}"),
                        withResult("b", "{\"content\":[],\"isError\":false}")))
                .isEqualTo(0.5);
    }

    @Test
    @DisplayName("an error in the metadata can have any type except a number")
    void errorMetadataOfAnyType() {
        var exception = ToolCall.builder()
                .name("a")
                .result("x")
                .metadata("error", new IllegalStateException("boom"))
                .build();
        var details = ToolCall.builder()
                .name("b")
                .result("x")
                .metadata("error", Map.of("code", 1))
                .build();
        var none = ToolCall.builder()
                .name("c")
                .result("x")
                .metadata("error", List.of())
                .build();
        var rate =
                ToolCall.builder().name("d").result("x").metadata("error", 0.02).build();
        assertThat(score(exception, details, none, rate)).isEqualTo(0.5);
    }

    @Test
    @DisplayName("a pending call is left out of the score")
    void pendingCall() {
        var pending =
                ToolCall.builder().name("refund").metadata("pending", true).build();
        var result = ToolErrorEvaluator.builder()
                .build()
                .evaluate(of(List.of(pending, withResult("a", "done"), withResult("b", "{\"error\":\"boom\"}"))));

        assertThat(result.score()).isEqualTo(0.5);
        assertThat(result.reason()).isEqualTo("1/2 tool calls succeeded. Failed: b. Left out 1 waiting for an answer.");
        assertThat(score(pending)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a dataset can contain an error entry that is null")
    void nullErrorMetadataFromMaps() {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("error", null);
        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(Map.of("name", "a", "result", "done", "metadata", metadata)))
                .build();
        assertThat(ToolErrorEvaluator.builder().build().evaluate(testCase).score())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("the reason names the failed tools, once each")
    void reasonNamesFailedTools() {
        var result = ToolErrorEvaluator.builder()
                .build()
                .evaluate(of(List.of(
                        withResult("getWeather", "{\"error\":\"boom\"}"),
                        withResult("getWeather", "{\"error\":\"boom\"}"),
                        withResult("good", "done"),
                        withResult("getTime", "{\"error\":\"nope\"}"))));

        assertThat(result.reason()).isEqualTo("1/4 tool calls succeeded. Failed: getWeather, getTime.");
    }

    @Test
    @DisplayName("the reason shows at most five failed tool names, then and N more")
    void reasonLimitsFailedNames() {
        List<ToolCall> calls = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            calls.add(withResult("tool" + i, "{\"error\":\"x\"}"));
        }

        var result = ToolErrorEvaluator.builder().build().evaluate(of(calls));

        assertThat(result.reason())
                .isEqualTo("0/7 tool calls succeeded. Failed: tool0, tool1, tool2, tool3, tool4, and 2 more.");
    }

    @Test
    @DisplayName("a long tool name with line breaks is shortened and kept on one line")
    void reasonShortensFailedNames() {
        var result = ToolErrorEvaluator.builder()
                .build()
                .evaluate(of(List.of(withResult("x\n::error::" + "a".repeat(100), "{\"error\":\"boom\"}"))));

        assertThat(result.reason())
                .startsWith("0/1 tool calls succeeded. Failed: x ::error::")
                .doesNotContain("\n")
                .hasSizeLessThan(120);
    }

    @Test
    @DisplayName("a run without a failure keeps the plain reason")
    void reasonUnchangedWithoutFailure() {
        var result = ToolErrorEvaluator.builder()
                .build()
                .evaluate(of(List.of(withResult("a", "done"), withResult("b", "ok"))));

        assertThat(result.reason()).isEqualTo("2/2 tool calls succeeded.");
    }

    private static double score(ToolCall... calls) {
        return ToolErrorEvaluator.builder().build().evaluate(of(List.of(calls))).score();
    }
}
