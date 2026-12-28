package dev.dokimos.core.evaluators.agents;

import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.internal.Json;
import java.util.List;
import java.util.stream.Collectors;

/** Writes tool calls for the reason of a failed evaluation, such as {@code [refundOrder(orderId="1001")]}. */
final class ToolCallTexts {

    private static final int MAX_CALLS = 5;
    private static final int MAX_ARGUMENTS = 10;
    private static final int MAX_VALUE_LENGTH = 60;

    private ToolCallTexts() {}

    /** Two lists of calls, and a hint if they only differ in a part that is not shown. */
    static String of(String firstLabel, List<ToolCall> first, String secondLabel, List<ToolCall> second) {
        String firstText = of(first);
        String secondText = of(second);
        String hint = firstText.equals(secondText) ? " (they differ in the part that is not shown)" : "";
        return firstLabel + ": " + firstText + ", " + secondLabel + ": " + secondText + hint;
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
            return Json.writeCompact(value);
        } catch (RuntimeException e) {
            return String.valueOf(value);
        }
    }

    /**
     * The values come from a model. Without line breaks and control characters, and with a space in {@code ##[},
     * they cannot pose as a command of GitHub Actions.
     */
    private static String shorten(Object value) {
        String text = String.valueOf(value);
        if (text.codePointCount(0, text.length()) > MAX_VALUE_LENGTH) {
            text = text.substring(0, text.offsetByCodePoints(0, MAX_VALUE_LENGTH)) + "...";
        }
        return text.replaceAll("[\\p{Cntrl}\\u0085\\u2028\\u2029]+", " ").replace("##[", "## [");
    }
}
