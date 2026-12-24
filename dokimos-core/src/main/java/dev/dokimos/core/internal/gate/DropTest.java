package dev.dokimos.core.internal.gate;

import java.util.List;
import java.util.Random;

/**
 * A one-sided permutation test for "the second group of scores is lower than the first". It makes no
 * assumption about how the scores are distributed, which matters because most judges score 0 or 1.
 */
final class DropTest {

    /** Up to this many arrangements the test tries all of them. Above it, it draws this many. */
    private static final int MAX_ARRANGEMENTS = 100_000;

    private static final double EPSILON = 1e-9;

    private DropTest() {}

    /**
     * Returns the share of arrangements of all scores in which the second group scores as low as it did.
     *
     * @param before the scores of the first group
     * @param after the scores of the second group
     * @param seed the seed for large groups, where the test draws random arrangements
     * @return the p-value, between 0 and 1
     */
    static double pValue(List<Double> before, List<Double> after, long seed) {
        double[] scores = new double[before.size() + after.size()];
        double sumAfter = 0.0;
        for (int i = 0; i < before.size(); i++) {
            scores[i] = before.get(i);
        }
        for (int i = 0; i < after.size(); i++) {
            scores[before.size() + i] = after.get(i);
            sumAfter += after.get(i);
        }
        double limit = sumAfter + EPSILON;
        double arrangements = arrangements(before.size(), after.size());
        if (arrangements <= MAX_ARRANGEMENTS) {
            return countAsLow(scores, 0, after.size(), 0.0, limit) / arrangements;
        }
        Random random = new Random(seed);
        int asLow = 0;
        for (int draw = 0; draw < MAX_ARRANGEMENTS; draw++) {
            double sum = 0.0;
            for (int i = 0; i < after.size(); i++) {
                int j = i + random.nextInt(scores.length - i);
                double swap = scores[i];
                scores[i] = scores[j];
                scores[j] = swap;
                sum += scores[i];
            }
            if (sum <= limit) {
                asLow++;
            }
        }
        return (asLow + 1.0) / (MAX_ARRANGEMENTS + 1.0);
    }

    /** The number of ways to split the scores into groups of these sizes. */
    static double arrangements(int before, int after) {
        double result = 1.0;
        for (int i = 1; i <= after; i++) {
            result = result * (before + i) / i;
        }
        return Math.rint(result);
    }

    /** Counts the ways to pick {@code toPick} scores from {@code start} on whose sum stays in the limit. */
    private static int countAsLow(double[] scores, int start, int toPick, double sum, double limit) {
        if (toPick == 0) {
            return sum <= limit ? 1 : 0;
        }
        int count = 0;
        for (int i = start; i <= scores.length - toPick; i++) {
            count += countAsLow(scores, i + 1, toPick - 1, sum + scores[i], limit);
        }
        return count;
    }
}
