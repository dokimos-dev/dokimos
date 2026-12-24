package dev.dokimos.core.internal.gate;

import static org.assertj.core.api.Assertions.assertThat;

import dev.dokimos.core.EvalResult;
import dev.dokimos.core.Example;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.RunResult;
import dev.dokimos.core.gate.GateConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Users commit baseline files to git, so a new version must keep reading and writing them. The files in
 * {@code src/test/resources/baselines} were written by Dokimos 0.33.0. Do not regenerate them. If the
 * format changes, add new files next to them.
 */
class BaselineCompatibilityTest {

    /** The result that the files were written from, with the judge's score of the last item replaced. */
    private static ExperimentResult result(boolean byId, double lastJudgeScore) {
        List<ItemResult> items = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Example example = Example.builder()
                    .input("input", "Question " + i)
                    .expectedOutput("output", "a")
                    .datasetItemId(byId ? "qa-00" + (i + 1) : null)
                    .build();
            double judge = i == 2 ? lastJudgeScore : 0.8 + i * 0.05;
            items.add(new ItemResult(
                    example,
                    Map.of("output", "a"),
                    List.of(EvalResult.of("Exact Match", 1.0, 1.0, "ok"), EvalResult.of("Judge", judge, 0.7, "fine"))));
        }
        return new ExperimentResult("compat", "", Map.of("dataset", "qa"), List.of(new RunResult(0, items)));
    }

    private static Path file(String name) {
        return Path.of("src", "test", "resources", "baselines", name);
    }

    @ParameterizedTest
    @CsvSource({"v1-positional.json, false", "v1-by-id.json, true"})
    void aVersion1BaselineStillPassesAndFails(String name, boolean byId) throws Exception {
        BaselineFile baseline = BaselineStore.read(file(name));

        GateVerdict same = RegressionGate.evaluate(result(byId, 0.9), baseline, GateConfig.defaults());
        GateVerdict worse = RegressionGate.evaluate(result(byId, 0.2), baseline, GateConfig.defaults());

        assertThat(same.status()).isEqualTo("PASS");
        assertThat(same.unchangedCount()).isEqualTo(3);
        assertThat(worse.status()).isEqualTo("FAIL");
        assertThat(worse.cases())
                .extracting(GateVerdict.RegressedCase::index)
                .containsExactly(byId ? "qa-003" : "item-2");
    }

    @ParameterizedTest
    @CsvSource({"v1-positional.json, false", "v1-by-id.json, true"})
    void theSameResultStillWritesTheSameFile(String name, boolean byId, @TempDir Path dir) throws Exception {
        Path written = dir.resolve(name);

        BaselineStore.write(written, result(byId, 0.9), GateConfig.defaults());

        assertThat(Files.readString(written))
                .as("a change here shows up in the git diff of every user")
                .isEqualTo(Files.readString(file(name)));
    }
}
