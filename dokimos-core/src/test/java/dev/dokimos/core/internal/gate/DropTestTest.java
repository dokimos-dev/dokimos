package dev.dokimos.core.internal.gate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class DropTestTest {

    private static List<Double> times(int count, double score) {
        return Collections.nCopies(count, score);
    }

    @Test
    void aCleanDropIsTheRarestArrangement() {
        assertThat(DropTest.pValue(times(5, 1.0), times(5, 0.0), 1)).isEqualTo(1.0 / 252);
    }

    @Test
    void equalOrBetterScoresAreNoEvidence() {
        assertThat(DropTest.pValue(times(5, 1.0), times(5, 1.0), 1)).isEqualTo(1.0);
        assertThat(DropTest.pValue(times(3, 0.0), times(3, 1.0), 1)).isEqualTo(1.0);
    }

    @Test
    void anUnstableBaselineNeedsMoreEvidence() {
        // Three of five passed before and none now: 1 pass per 10 choose 3 arrangements in the last five.
        double p = DropTest.pValue(List.of(1.0, 0.0, 1.0, 0.0, 1.0), times(5, 0.0), 1);

        assertThat(p).isCloseTo(10.0 / 120, within(1e-9));
    }

    @Test
    void largeGroupsUseRandomArrangementsAndAreReproducible() {
        List<Double> before = Collections.nCopies(20, 1.0);
        List<Double> after = Collections.nCopies(20, 0.0);

        double p = DropTest.pValue(before, after, 42);

        assertThat(p).isLessThan(0.001).isEqualTo(DropTest.pValue(before, after, 42));
    }

    @Test
    void theGateRunsAnItemOftenEnoughToReachTheSignificanceLevel() {
        assertThat(RegressionGate.recheckRuns(10, 5, 0.05)).isEqualTo(10);
        assertThat(RegressionGate.recheckRuns(3, 5, 0.05)).isEqualTo(3);
        assertThat(RegressionGate.recheckRuns(3, 5, 0.05 / 6)).isEqualTo(4);
        assertThat(RegressionGate.recheckRuns(30, 5, 0.05)).isEqualTo(30);
        assertThat(RegressionGate.recheckRuns(10, 1, 0.05)).isEqualTo(3);
        assertThat(RegressionGate.recheckRuns(1, 1, 0.05)).isEqualTo(1);
    }
}
