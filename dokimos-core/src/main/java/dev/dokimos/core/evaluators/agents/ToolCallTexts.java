package dev.dokimos.core.evaluators.agents;

import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.internal.Json;
import dev.dokimos.core.internal.JsonValues;
import dev.dokimos.core.internal.LogTexts;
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

    /**
     * Distinct tool names as one line, at most five, then {@code and N more}.
     * <p>
     * Only the names are put in the reason, never results or arguments. The names come from a model,
     * so each is shortened and kept on one line like the other texts here.
     */
    static String names(List<String> names) {
        List<String> distinct = names.stream()
                .filter(name -> name != null)
                .distinct()
                .toList();
        return distinct.stream().limit(MAX_CALLS).map(ToolCallTexts::shorten).collect(Collectors.joining(", "))
                + more(distinct.size() - MAX_CALLS);
    }

    /** Writes the name and validation errors of one invalid tool call. */
    static String validationError(String toolName, List<String> errors) {
        return shorten(toolName) + ": "
                + errors.stream()
                        .limit(MAX_ERRORS)
                        .map(error -> LogTexts.oneLine(error, MAX_ERROR_LENGTH))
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

    /** The values come from a model. */
    private static String shorten(Object value) {
        return LogTexts.oneLine(value, MAX_VALUE_LENGTH);
    }
}
