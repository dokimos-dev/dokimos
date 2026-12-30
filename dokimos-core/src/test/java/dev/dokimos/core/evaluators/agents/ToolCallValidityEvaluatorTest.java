package dev.dokimos.core.evaluators.agents;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import dev.dokimos.core.evaluators.EvaluationException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ToolCallValidityEvaluatorTest {

    private static final ToolDefinition SEARCH_TOOL = ToolDefinition.of(
            "search_flights",
            "Search for flights",
            Map.of(
                    "type", "object",
                    "properties",
                            Map.of(
                                    "origin", Map.of("type", "string"),
                                    "destination", Map.of("type", "string"),
                                    "date", Map.of("type", "string")),
                    "required", List.of("origin", "destination")));

    private static final ToolDefinition BOOK_TOOL = ToolDefinition.of(
            "book_hotel",
            "Book a hotel",
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of(
                            "city", Map.of("type", "string"),
                            "nights", Map.of("type", "integer"),
                            "rating", Map.of("type", "number", "enum", List.of(3, 4, 5))),
                    "required",
                    List.of("city"),
                    "additionalProperties",
                    false));

    private static final ToolDefinition INTEGER_TOOL = ToolDefinition.of(
            "set_count",
            "Set a count",
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of("count", Map.of("type", "integer")),
                    "required",
                    List.of("count")));

    private static final ToolDefinition NUMERIC_ENUM_TOOL = ToolDefinition.of(
            "set_rating",
            "Set a rating",
            Map.of(
                    "type",
                    "object",
                    "properties",
                    Map.of("rating", Map.of("type", "integer", "enum", List.of(1, 2, 3))),
                    "required",
                    List.of("rating")));

    @Test
    void shouldReturnFullScoreWhenAllCallsValid() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput(
                        "toolCalls",
                        List.of(ToolCall.of("search_flights", Map.of("origin", "NYC", "destination", "LAX"))))
                .metadata("tools", List.of(SEARCH_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(1.0);
        assertThat(result.success()).isTrue();
        assertThat(result.reason()).isEqualTo("1/1 tool calls are valid.");
    }

    @Test
    void shouldDetectUnknownTool() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(ToolCall.of("unknown_tool", Map.of("param", "value"))))
                .metadata("tools", List.of(SEARCH_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(0.0);
        assertThat(result.success()).isFalse();
        assertThat(result.reason()).isEqualTo("0/1 tool calls are valid. unknown_tool: Unknown tool: 'unknown_tool'");
    }

    @Test
    void shouldDetectMissingRequiredParameter() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(ToolCall.of("search_flights", Map.of("origin", "NYC"))))
                .metadata("tools", List.of(SEARCH_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(0.0);
        assertThat(result.reason())
                .isEqualTo("0/1 tool calls are valid. search_flights: Missing required parameter: 'destination'");
        assertThat(result.metadata().get("validationResults"))
                .isEqualTo(List.of(Map.of(
                        "toolName",
                        "search_flights",
                        "valid",
                        false,
                        "errors",
                        List.of("Missing required parameter: 'destination'"))));
    }

    @Test
    void shouldDetectTypeViolation() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput(
                        "toolCalls", List.of(ToolCall.of("book_hotel", Map.of("city", "Paris", "nights", "three"))))
                .metadata("tools", List.of(BOOK_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(0.0);
    }

    @Test
    void shouldDetectEnumViolation() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(ToolCall.of("book_hotel", Map.of("city", "Paris", "rating", 2))))
                .metadata("tools", List.of(BOOK_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(0.0);
    }

    @Test
    void shouldDetectUnexpectedParameterInStrictMode() {
        var evaluator = ToolCallValidityEvaluator.builder().strictMode(true).build();

        var testCase = EvalTestCase.builder()
                .actualOutput(
                        "toolCalls",
                        List.of(ToolCall.of(
                                "search_flights",
                                Map.of("origin", "NYC", "destination", "LAX", "extraParam", "value"))))
                .metadata("tools", List.of(SEARCH_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(0.0);
    }

    @Test
    void shouldDetectUnexpectedParameterWithAdditionalPropertiesFalse() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput(
                        "toolCalls", List.of(ToolCall.of("book_hotel", Map.of("city", "Paris", "extraParam", "value"))))
                .metadata("tools", List.of(BOOK_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(0.0);
    }

    @Test
    void shouldReturnFullScoreForEmptyToolCalls() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of())
                .metadata("tools", List.of(SEARCH_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(1.0);
        assertThat(result.reason()).isEqualTo("No tool calls to validate.");
    }

    @Test
    void shouldReturnPartialScoreForMixedValidity() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput(
                        "toolCalls",
                        List.of(
                                ToolCall.of("search_flights", Map.of("origin", "NYC", "destination", "LAX")),
                                ToolCall.of("unknown_tool", Map.of("param", "value"))))
                .metadata("tools", List.of(SEARCH_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(0.5);
        assertThat(result.reason()).isEqualTo("1/2 tool calls are valid. unknown_tool: Unknown tool: 'unknown_tool'");
    }

    @Test
    void shouldDescribeMultipleErrorsAcrossInvalidCalls() {
        var evaluator = ToolCallValidityEvaluator.builder().build();
        var testCase = EvalTestCase.builder()
                .actualOutput(
                        "toolCalls",
                        List.of(
                                ToolCall.of("search_flights", Map.of()),
                                ToolCall.of("book_hotel", Map.of("city", "Paris", "nights", "three")),
                                ToolCall.of("search_flights", Map.of("origin", "NYC", "destination", "LAX"))))
                .metadata("tools", List.of(SEARCH_TOOL, BOOK_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.reason())
                .isEqualTo(
                        "1/3 tool calls are valid. search_flights: Missing required parameter: 'origin', "
                                + "Missing required parameter: 'destination'; book_hotel: Parameter 'nights' expected type 'integer' but got 'String'");
        assertThat(result.score()).isEqualTo(1.0 / 3);
    }

    @Test
    void shouldShowOnlyFirstFiveInvalidCallsInReason() {
        var evaluator = ToolCallValidityEvaluator.builder().build();
        var testCase = EvalTestCase.builder()
                .actualOutput(
                        "toolCalls",
                        List.of(
                                ToolCall.of("bad_1", Map.of()),
                                ToolCall.of("search_flights", Map.of("origin", "NYC", "destination", "LAX")),
                                ToolCall.of("bad_2", Map.of()),
                                ToolCall.of("bad_3", Map.of()),
                                ToolCall.of("bad_4", Map.of()),
                                ToolCall.of("bad_5", Map.of()),
                                ToolCall.of("bad_6", Map.of()),
                                ToolCall.of("bad_7", Map.of())))
                .metadata("tools", List.of(SEARCH_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.reason())
                .isEqualTo("1/8 tool calls are valid. bad_1: Unknown tool: 'bad_1'; "
                        + "bad_2: Unknown tool: 'bad_2'; bad_3: Unknown tool: 'bad_3'; bad_4: Unknown tool: 'bad_4'; "
                        + "bad_5: Unknown tool: 'bad_5'; and 2 more");
        assertThat((List<?>) result.metadata().get("validationResults")).hasSize(8);
    }

    @Test
    void shouldSanitizeReasonButPreserveRawValidationMetadata() {
        String name = "dangerous\n##vso[task]\u001b\u2028name";
        String argument = "arg\r##[command]\u2029\u202Ename";
        var tool = ToolDefinition.of(name, "Synthetic tool", Map.of("required", List.of(argument)));
        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(ToolCall.of(name, Map.of())))
                .metadata("tools", List.of(tool))
                .build();

        var result = ToolCallValidityEvaluator.builder().build().evaluate(testCase);

        assertThat(result.reason())
                .contains("dangerous", "Missing required parameter", "arg")
                .doesNotContain("\n", "\r", "##", "\u001b", "\u2028", "\u2029", "\u202E");
        assertThat(result.metadata().get("validationResults"))
                .isEqualTo(List.of(Map.of(
                        "toolName",
                        name,
                        "valid",
                        false,
                        "errors",
                        List.of("Missing required parameter: '" + argument + "'"))));
    }

    @Test
    void shouldTruncateLongUnicodeNamesAndErrorsAtCodePointBoundaries() {
        String symbol = "\uD83D\uDE42";
        String name = symbol.repeat(250);
        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(ToolCall.of(name, Map.of())))
                .metadata("tools", List.of(SEARCH_TOOL))
                .build();

        var result = ToolCallValidityEvaluator.builder().build().evaluate(testCase);

        String error = "Unknown tool: '" + name + "'";
        String shortenedError = error.substring(0, error.offsetByCodePoints(0, 200)) + "...";
        assertThat(result.reason())
                .isEqualTo("0/1 tool calls are valid. " + symbol.repeat(60) + "...: " + shortenedError);
        assertThat(result.metadata().get("validationResults"))
                .isEqualTo(List.of(Map.of("toolName", name, "valid", false, "errors", List.of(error))));
    }

    @Test
    void shouldThrowWhenToolCallsMissing() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput("output", "some output")
                .metadata("tools", List.of(SEARCH_TOOL))
                .build();

        assertThatThrownBy(() -> evaluator.evaluate(testCase))
                .isInstanceOf(EvaluationException.class)
                .hasMessageContaining("toolCalls");
    }

    @Test
    void shouldThrowWhenToolDefinitionsMissing() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(ToolCall.of("search", Map.of())))
                .metadata("other", "value")
                .build();

        assertThatThrownBy(() -> evaluator.evaluate(testCase))
                .isInstanceOf(EvaluationException.class)
                .hasMessageContaining("tools");
    }

    @Test
    void shouldDetectNullArgumentValueViaMapDeserialization() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        // Simulates how tool calls arrive from JSON deserialization with null values
        var args = new HashMap<String, Object>();
        args.put("origin", null);
        args.put("destination", "LAX");
        var callMap = new HashMap<String, Object>();
        callMap.put("name", "search_flights");
        callMap.put("arguments", args);

        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(callMap))
                .metadata("tools", List.of(SEARCH_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        // origin is null but typed as "string" — should be flagged
        assertThat(result.score()).isEqualTo(0.0);
    }

    @Test
    void shouldValidateNestedObjectArguments() {
        var toolWithObject = ToolDefinition.of(
                "search_flights",
                "Search flights with filters",
                Map.of(
                        "type", "object",
                        "properties",
                                Map.of(
                                        "origin", Map.of("type", "string"),
                                        "filter", Map.of("type", "object")),
                        "required", List.of("origin")));

        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput(
                        "toolCalls",
                        List.of(ToolCall.of(
                                "search_flights",
                                Map.of("origin", "NYC", "filter", Map.of("maxPrice", 500, "class", "economy")))))
                .metadata("tools", List.of(toolWithObject))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(1.0);
    }

    @Test
    void shouldValidateArrayArguments() {
        var toolWithArray = ToolDefinition.of(
                "book_flights",
                "Book multiple flights",
                Map.of(
                        "type", "object",
                        "properties", Map.of("flight_ids", Map.of("type", "array")),
                        "required", List.of("flight_ids")));

        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput(
                        "toolCalls",
                        List.of(ToolCall.of("book_flights", Map.of("flight_ids", List.of("FL001", "FL002")))))
                .metadata("tools", List.of(toolWithArray))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(1.0);
    }

    @Test
    void shouldAcceptToolCallsAsListOfMaps() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        // Simulates how tool calls might arrive from JSON deserialization
        var toolCallMap = Map.<String, Object>of(
                "name", "search_flights", "arguments", Map.of("origin", "NYC", "destination", "LAX"));

        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(toolCallMap))
                .metadata("tools", List.of(SEARCH_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(1.0);
    }

    @Test
    void integerParamAcceptsWholeNumberDouble() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(ToolCall.of("set_count", Map.of("count", 42.0))))
                .metadata("tools", List.of(INTEGER_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(1.0);
        assertThat(result.success()).isTrue();
    }

    @Test
    void integerParamRejectsFractionalNumber() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(ToolCall.of("set_count", Map.of("count", 1.5))))
                .metadata("tools", List.of(INTEGER_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(0.0);
    }

    @ParameterizedTest
    @MethodSource("arbitraryPrecisionCounts")
    void integerParamChecksTheExactValue(Number count, boolean valid) {
        var evaluator = ToolCallValidityEvaluator.builder().build();
        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(ToolCall.of("set_count", Map.of("count", count))))
                .metadata("tools", List.of(INTEGER_TOOL))
                .build();

        assertThat(evaluator.evaluate(testCase).success()).isEqualTo(valid);
    }

    static Stream<Arguments> arbitraryPrecisionCounts() {
        return Stream.of(
                Arguments.of(new BigDecimal("1.0000000000000001"), false),
                Arguments.of(new BigDecimal("1E-400"), false),
                Arguments.of(new BigDecimal("42.00"), true),
                Arguments.of(BigInteger.TEN.pow(400), true));
    }

    @Test
    void numericEnumAcceptsEquivalentDouble() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(ToolCall.of("set_rating", Map.of("rating", 1.0))))
                .metadata("tools", List.of(NUMERIC_ENUM_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(1.0);
        assertThat(result.success()).isTrue();
    }

    @Test
    void numericEnumRejectsOutOfSetWholeValue() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(ToolCall.of("set_rating", Map.of("rating", 5.0))))
                .metadata("tools", List.of(NUMERIC_ENUM_TOOL))
                .build();

        assertThat(evaluator.evaluate(testCase).score()).isEqualTo(0.0);
    }

    @Test
    void nonFiniteNumericArgScoresInvalidWithoutThrowing() {
        var evaluator = ToolCallValidityEvaluator.builder().build();

        for (Object value : List.of(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            var testCase = EvalTestCase.builder()
                    .actualOutput("toolCalls", List.of(ToolCall.of("set_rating", Map.of("rating", value))))
                    .metadata("tools", List.of(NUMERIC_ENUM_TOOL))
                    .build();

            // Must not throw (a non-finite value previously made the enum check throw NumberFormatException).
            assertThat(evaluator.evaluate(testCase).score()).isEqualTo(0.0);
        }
    }

    @Test
    void shouldUseCustomKeys() {
        var evaluator = ToolCallValidityEvaluator.builder()
                .toolCallsKey("agentCalls")
                .toolsKey("availableTools")
                .build();

        var testCase = EvalTestCase.builder()
                .actualOutput(
                        "agentCalls",
                        List.of(ToolCall.of("search_flights", Map.of("origin", "NYC", "destination", "LAX"))))
                .metadata("availableTools", List.of(SEARCH_TOOL))
                .build();

        var result = evaluator.evaluate(testCase);

        assertThat(result.score()).isEqualTo(1.0);
    }

    @Test
    void limitsTheErrorsOfOneCallInTheReason() {
        Map<String, Object> arguments = new HashMap<>();
        for (int i = 0; i < 1_000; i++) {
            arguments.put("argument" + i, i);
        }
        var tool = ToolDefinition.of("search", "Searches", Map.of("properties", Map.of("query", Map.of())));

        var result = ToolCallValidityEvaluator.builder()
                .strictMode(true)
                .build()
                .evaluate(EvalTestCase.builder()
                        .actualOutput("toolCalls", List.of(ToolCall.of("search", arguments)))
                        .metadata("tools", List.of(tool))
                        .build());

        assertThat(result.reason()).hasSizeLessThan(1_000).endsWith("and 990 more");
    }

    @Test
    void checksAnIntegerWithManyDigitsQuickly() {
        var tool = ToolDefinition.of("pay", "Pays", Map.of("properties", Map.of("amount", Map.of("type", "integer"))));
        var evaluator = ToolCallValidityEvaluator.builder().build();
        String zeros = "0".repeat(200_000);

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertThat(evaluator
                            .evaluate(payment(tool, new BigDecimal("1." + zeros)))
                            .score())
                    .isEqualTo(1.0);
            assertThat(evaluator
                            .evaluate(payment(tool, new BigDecimal("1." + zeros + "1")))
                            .score())
                    .isEqualTo(0.0);
            assertThat(evaluator
                            .evaluate(payment(tool, new BigDecimal("1E-1000000000")))
                            .score())
                    .isEqualTo(0.0);
        });
    }

    private static EvalTestCase payment(ToolDefinition tool, BigDecimal amount) {
        return EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(ToolCall.of("pay", Map.of("amount", amount))))
                .metadata("tools", List.of(tool))
                .build();
    }

    /** The shape that the OpenAI SDK generates for a tool defined as a Java class. */
    private static final ToolDefinition CLASS_TOOL = ToolDefinition.of(
            "weather",
            "Returns the weather",
            Map.of(
                    "type",
                    "object",
                    "$defs",
                    Map.of(
                            "Unit",
                            Map.of("type", "string", "enum", List.of("CELSIUS", "FAHRENHEIT")),
                            "Place",
                            Map.of("type", "object")),
                    "properties",
                    Map.of(
                            "country",
                            Map.of("type", List.of("string", "null")),
                            "days",
                            Map.of("type", List.of("integer", "null")),
                            "unit",
                            Map.of("$ref", "#/$defs/Unit"),
                            "from",
                            Map.of("$ref", "#/$defs/Place"))));

    private static String reasonFor(ToolDefinition tool, Map<String, Object> arguments) {
        var testCase = EvalTestCase.builder()
                .actualOutput("toolCalls", List.of(ToolCall.of(tool.name(), arguments)))
                .metadata("tools", List.of(tool))
                .build();
        return ToolCallValidityEvaluator.builder().build().evaluate(testCase).reason();
    }

    @Test
    void acceptsNullAndTheOtherTypeOfATypeList() {
        Map<String, Object> nulls = new HashMap<>();
        nulls.put("country", null);
        nulls.put("days", null);

        assertThat(reasonFor(CLASS_TOOL, nulls)).startsWith("1/1");
        assertThat(reasonFor(CLASS_TOOL, Map.of("country", "UK", "days", 3))).startsWith("1/1");
    }

    @Test
    void rejectsAValueOfNoTypeInTheList() {
        assertThat(reasonFor(CLASS_TOOL, Map.of("days", 1.5)))
                .contains("Parameter 'days' expected type 'integer or null' but got 'Double'");
    }

    @Test
    void checksTheSchemaThatARefPointsTo() {
        assertThat(reasonFor(CLASS_TOOL, Map.of("unit", "CELSIUS", "from", Map.of("city", "Paris"))))
                .startsWith("1/1");
        assertThat(reasonFor(CLASS_TOOL, Map.of("unit", "KELVIN")))
                .contains("Parameter 'unit' value 'KELVIN' is not in allowed values");
        assertThat(reasonFor(CLASS_TOOL, Map.of("from", "Paris")))
                .contains("Parameter 'from' expected type 'object' but got 'String'");
    }

    @Test
    void leavesARefThatCannotBeResolvedUnchecked() {
        var tool = ToolDefinition.of(
                "loop",
                "Refers to itself",
                Map.of(
                        "$defs",
                        Map.of("A", Map.of("$ref", "#/$defs/B"), "B", Map.of("$ref", "#/$defs/A")),
                        "properties",
                        Map.of(
                                "cycle", Map.of("$ref", "#/$defs/A"),
                                "missing", Map.of("$ref", "#/$defs/None"),
                                "remote", Map.of("$ref", "https://example.com/schema"))));

        assertThat(reasonFor(tool, Map.of("cycle", 1, "missing", 2, "remote", 3)))
                .startsWith("1/1");
    }

    @Test
    void reportsNullThatIsNotAnAllowedValue() {
        var tool =
                ToolDefinition.of("t", "d", Map.of("properties", Map.of("unit", Map.of("enum", List.of("CELSIUS")))));
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("unit", null);

        assertThat(reasonFor(tool, arguments)).contains("Parameter 'unit' value 'null' is not in allowed values");
    }

    /** How the OpenAI SDK writes an optional enum, and Pydantic writes an optional value. */
    @Test
    void checksTheOtherSchemaOfAnOptionalAnyOf() {
        var unit = Map.of("type", "string", "enum", List.of("CELSIUS"));
        var optionalRef = Map.of("anyOf", List.of(Map.of("type", "null"), Map.of("$ref", "#/$defs/Unit")));
        var tool = ToolDefinition.of(
                "t",
                "d",
                Map.of(
                        "$defs", Map.of("Unit", unit),
                        "properties",
                                Map.of(
                                        "a", optionalRef,
                                        "b", Map.of("anyOf", List.of(unit, Map.of("type", "null"))),
                                        "either",
                                                Map.of(
                                                        "anyOf",
                                                        List.of(
                                                                Map.of("type", "string"),
                                                                Map.of("type", "integer"))))));
        Map<String, Object> nulls = new HashMap<>();
        nulls.put("a", null);
        nulls.put("b", null);

        assertThat(reasonFor(tool, nulls)).startsWith("1/1");
        assertThat(reasonFor(tool, Map.of("a", "CELSIUS", "b", "CELSIUS", "either", true)))
                .startsWith("1/1");
        assertThat(reasonFor(tool, Map.of("a", "KELVIN"))).contains("Parameter 'a' value 'KELVIN'");
        assertThat(reasonFor(tool, Map.of("b", 5))).contains("Parameter 'b' expected type 'string'");
    }

    @Test
    void acceptsNullForANullableSchema() {
        var tool = ToolDefinition.of(
                "t", "d", Map.of("properties", Map.of("city", Map.of("type", "string", "nullable", true))));
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("city", null);

        assertThat(reasonFor(tool, arguments)).startsWith("1/1");
    }
}
