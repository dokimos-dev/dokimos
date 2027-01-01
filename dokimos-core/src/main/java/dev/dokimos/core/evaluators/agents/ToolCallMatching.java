package dev.dokimos.core.evaluators.agents;

import dev.dokimos.core.agents.ToolCall;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiPredicate;

/** Pairs distinct expected and actual calls optimally rather than greedily. */
final class ToolCallMatching {

    private ToolCallMatching() {}

    /**
     * Finds a maximum bipartite matching using augmenting paths (Kuhn's algorithm).
     * The result maps each actual call index to its paired expected index, or -1
     * when unpaired. The comparison receives the actual call first, expected second.
     */
    static int[] maximumPairs(List<ToolCall> expected, List<ToolCall> actual, BiPredicate<ToolCall, ToolCall> matches) {
        int[] matchedActual = new int[actual.size()];
        Arrays.fill(matchedActual, -1);
        for (int i = 0; i < expected.size(); i++) {
            augment(i, expected, actual, matches, matchedActual, new boolean[actual.size()]);
        }
        return matchedActual;
    }

    private static boolean augment(
            int expectedIndex,
            List<ToolCall> expected,
            List<ToolCall> actual,
            BiPredicate<ToolCall, ToolCall> matches,
            int[] matchedActual,
            boolean[] visited) {
        for (int j = 0; j < actual.size(); j++) {
            if (visited[j] || !matches.test(actual.get(j), expected.get(expectedIndex))) {
                continue;
            }
            visited[j] = true;
            if (matchedActual[j] == -1
                    || augment(matchedActual[j], expected, actual, matches, matchedActual, visited)) {
                matchedActual[j] = expectedIndex;
                return true;
            }
        }
        return false;
    }
}
