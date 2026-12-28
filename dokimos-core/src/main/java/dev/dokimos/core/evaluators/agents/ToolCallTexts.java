package dev.dokimos.core.evaluators.agents;

import dev.dokimos.core.agents.ToolCall;
import java.util.List;
import java.util.stream.Collectors;

/** Writes tool calls for the reason of a failed evaluation, such as {@code [refundOrder(orderId=1001)]}. */
final class ToolCallTexts {

    private static final int MAX_CALLS = 5;
    private static final int MAX_VALUE_LENGTH = 60;

    private ToolCallTexts() {}

    static String of(List<ToolCall> calls) {
        String text = calls.stream().limit(MAX_CALLS).map(ToolCallTexts::of).collect(Collectors.joining(", "));
        int more = calls.size() - MAX_CALLS;
        return "[" + text + (more > 0 ? ", and " + more + " more" : "") + "]";
    }

    private static String of(ToolCall call) {
        return shorten(call.name())
                + call.arguments().entrySet().stream()
                        .map(argument -> shorten(argument.getKey()) + "=" + shorten(argument.getValue()))
                        .collect(Collectors.joining(", ", "(", ")"));
    }

    /** The values come from a model, so they stay on one line and cannot pose as a command to the CI system. */
    private static String shorten(Object value) {
        String text = String.valueOf(value).replaceAll("\\R", " ");
        return text.codePointCount(0, text.length()) <= MAX_VALUE_LENGTH
                ? text
                : text.substring(0, text.offsetByCodePoints(0, MAX_VALUE_LENGTH)) + "...";
    }
}
