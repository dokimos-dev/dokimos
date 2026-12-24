package dev.dokimos.core.internal.gate;

import static org.assertj.core.api.Assertions.assertThat;

import dev.dokimos.core.EvalResult;
import dev.dokimos.core.Example;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.RunResult;
import dev.dokimos.core.gate.GateConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.IntToDoubleFunction;
import org.junit.jupiter.api.Test;

class RegressionGateInconclusiveTest {

    private static ExperimentResult scores(int items, IntToDoubleFunction score) {
        List<ItemResult> results = new ArrayList<>();
        for (int i = 0; i < items; i++) {
            results.add(new ItemResult(
                    Example.of("q" + i, "a"),
                    Map.of("output", "a"),
                    List.of(EvalResult.of("Judge", score.applyAsDouble(i), 0.5, ""))));
        }
        return new ExperimentResult("d", "", Map.of(), List.of(new RunResult(0, results)));
    }

    private static GateVerdict compare(int items, IntToDoubleFunction candidate, GateConfig config) {
        BaselineFile baseline = BaselineStore.project(scores(items, i -> 0.9), config);
        return RegressionGate.evaluate(scores(items, candidate), baseline, config);
    }

    @Test
    void aDropOnTooFewItemsIsInconclusiveAndSaysHowManyAreNeeded() {
        GateVerdict verdict = compare(5, i -> 0.76, GateConfig.defaults());

        assertThat(verdict.status()).isEqualTo("INCONCLUSIVE");
        assertThat(verdict.passed()).isTrue();
        assertThat(verdict.inconclusiveDrops())
                .containsExactly(new GateVerdict.InconclusiveDrop("Judge", 0.9, 0.76, 5, 6));
    }

    @Test
    void theSuggestedNumberOfItemsIsEnough() {
        assertThat(compare(6, i -> 0.76, GateConfig.defaults()).status()).isEqualTo("FAIL");
    }

    @Test
    void scoresThatVaryALotNeedMoreItems() {
        // Two thirds drop by 0.14, the rest rise, so the mean drops by 0.07 with a lot of variation.
        IntToDoubleFunction mixed = i -> i % 3 == 0 ? 0.97 : 0.76;

        GateVerdict verdict = compare(6, mixed, GateConfig.defaults());

        assertThat(verdict.status()).isEqualTo("INCONCLUSIVE");
        assertThat(verdict.inconclusiveDrops().get(0).itemsNeeded()).isBetween(15, 40);
    }

    @Test
    void theGateCanFailOnIt() {
        GateConfig strict = GateConfig.builder()
                .onInconclusive(GateConfig.InconclusivePolicy.FAIL)
                .build();

        GateVerdict verdict = compare(5, i -> 0.76, strict);

        assertThat(verdict.status()).isEqualTo("INCONCLUSIVE");
        assertThat(verdict.passed()).isFalse();
    }

    @Test
    void aSmallDropAndAnImprovementPass() {
        assertThat(compare(5, i -> 0.87, GateConfig.defaults()).status()).isEqualTo("PASS");
        assertThat(compare(5, i -> 1.0, GateConfig.defaults()).status()).isEqualTo("PASS");
    }

    @Test
    void aRegressionIsNotAlsoInconclusive() {
        GateVerdict verdict = compare(5, i -> i == 0 ? 0.0 : 0.9, GateConfig.defaults());

        assertThat(verdict.status()).isEqualTo("FAIL");
        assertThat(verdict.inconclusiveDrops()).isEmpty();
    }
}
