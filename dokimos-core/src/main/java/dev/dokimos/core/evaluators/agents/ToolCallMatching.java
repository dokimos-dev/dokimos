package dev.dokimos.core.evaluators.agents;

import dev.dokimos.core.agents.ToolCall;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiPredicate;

final class ToolCallMatching {
    private ToolCallMatching() {}

    /**
     * Returns the expected index paired with each actual call, or -1 for an unpaired call.
     * Augmenting paths allow an earlier pair to move when only one call fits a stricter
     * expectation. The predicate receives (actual, expected), just as in both evaluators.
     */
    static int[] match(List<ToolCall> expected, List<ToolCall> actual, BiPredicate<ToolCall, ToolCall> callsMatch) {
        int[] matchedActual = new int[actual.size()];
        Arrays.fill(matchedActual, -1);
        for (int i = 0; i < expected.size(); i++) {
            augment(i, expected, actual, matchedActual, new boolean[actual.size()], callsMatch);
        }
        return matchedActual;
    }

    private static boolean augment(
            int expectedIndex,
            List<ToolCall> expected,
            List<ToolCall> actual,
            int[] matchedActual,
            boolean[] visited,
            BiPredicate<ToolCall, ToolCall> callsMatch) {
        for (int j = 0; j < actual.size(); j++) {
            if (visited[j] || !callsMatch.test(actual.get(j), expected.get(expectedIndex))) {
                continue;
            }
            visited[j] = true;
            if (matchedActual[j] == -1
                    || augment(matchedActual[j], expected, actual, matchedActual, visited, callsMatch)) {
                matchedActual[j] = expectedIndex;
                return true;
            }
        }
        return false;
    }
}
