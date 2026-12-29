package dev.dokimos.core.evaluators.agents;

import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.internal.Json;
import dev.dokimos.core.internal.JsonValues;
import java.util.List;
import java.util.stream.Collectors;

/** Writes tool calls for the reason of a failed evaluation, such as {@code [refundOrder(orderId="1001")]}. */
final class ToolCallTexts {

    private static final int MAX_CALLS = 5;
    private static final int MAX_ARGUMENTS = 10;
    private static final int MAX_VALUE_LENGTH = 60;
    private static final int MAX_ERROR_LENGTH = 200;
    private static final int MAX_ERRORS = 10;

    private ToolCallTexts() {}

    /** Two lists of calls, and a hint if they look the same. */
    static String of(String firstLabel, List<ToolCall> first, String secondLabel, List<ToolCall> second) {
        String firstText = of(first);
        String secondText = of(second);
        String hint = firstText.equals(secondText)
                ? " (they look the same here, but differ in a part that is cut or in their Java type)"
                : "";
        return firstLabel + ": " + firstText + ", " + secondLabel + ": " + secondText + hint;
    }

    /** Writes the name and validation errors of one invalid tool call. */
    static String validationError(String toolName, List<String> errors) {
        return shorten(toolName) + ": "
                + errors.stream()
                        .limit(MAX_ERRORS)
                        .map(error -> shorten(error, MAX_ERROR_LENGTH))
                        .collect(Collectors.joining(", "))
                + more(errors.size() - MAX_ERRORS);
    }

    private static String of(List<ToolCall> calls) {
        return "[" + calls.stream().limit(MAX_CALLS).map(ToolCallTexts::of).collect(Collectors.joining(", "))
                + more(calls.size() - MAX_CALLS) + "]";
    }

    private static String of(ToolCall call) {
        // Sorted, so that the same arguments look the same in both lists
        return shorten(call.name()) + "("
                + call.arguments().entrySet().stream()
                        .map(argument -> shorten(argument.getKey()) + "=" + shorten(json(argument.getValue())))
                        .sorted()
                        .limit(MAX_ARGUMENTS)
                        .collect(Collectors.joining(", "))
                + more(call.arguments().size() - MAX_ARGUMENTS) + ")";
    }

    private static String more(int count) {
        return count > 0 ? ", and " + count + " more" : "";
    }

    /** As JSON, because the text "1001" and the number 1001 do not match and have to look different. */
    private static String json(Object value) {
        try {
            return Json.writeCompact(JsonValues.of(value));
        } catch (RuntimeException | StackOverflowError e) {
            // For example a list that contains itself. A value must not fail the evaluation.
            return "<" + value.getClass().getSimpleName() + ">";
        }
    }

    /**
     * The values come from a model. Without line breaks and control characters, and without {@code ##}, they cannot
     * pose as a command of GitHub Actions or Azure Pipelines.
     */
    private static String shorten(Object value) {
        return shorten(value, MAX_VALUE_LENGTH);
    }

    private static String shorten(Object value, int maxLength) {
        String text = String.valueOf(value);
        if (text.codePointCount(0, text.length()) > maxLength) {
            text = text.substring(0, text.offsetByCodePoints(0, maxLength)) + "...";
        }
        return text.replaceAll("[\\p{Cc}\\p{Cf}\\u2028\\u2029]+", " ").replaceAll("#(?=#)", "# ");
    }
}
