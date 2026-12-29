package dev.dokimos.core.internal.gate;

import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.RunResult;
import dev.dokimos.core.gate.GateConfig;
import dev.dokimos.core.internal.ExampleRunner;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The run lifecycle around {@link RegressionGate}: resolves whether to update, bootstrap, or compare
 * a baseline, performs the file I/O, and turns a FAIL verdict into an {@link AssertionError}.
 *
 * <p>{@link RegressionGate#evaluate} produces the verdict; this layer adds the side effects that
 * {@link dev.dokimos.core.Assertions#assertNoRegression} delegates to. Everything that reads the
 * outside world — CI detection, the update-requested flag, the verdict-output directory, the log sink
 * — is injected through {@link Environment}, so callers and tests can supply their own without
 * touching real environment variables or the source tree.
 *
 * <p>The throw decision is identical in CI and locally: a FAIL verdict throws on every runner, so a
 * failing {@code mvn test} (or Gradle, GitLab, Jenkins) is the gate without any CI-specific wiring.
 * {@link Environment#ci()} is consulted in exactly one place — suppressing the bootstrap write when
 * no baseline exists, because a CI checkout is ephemeral and the write would be lost.
 */
public final class RegressionGateRunner {

    private static final Logger LOGGER = LoggerFactory.getLogger(RegressionGateRunner.class);
    /** How often a crashed item runs again while a baseline is written. */
    private static final int BASELINE_RETRIES = 2;

    private static final String VERDICT_SUFFIX = ".json";
    private static final String VERDICT_FALLBACK = "gate-verdict"; // when a baseline stem sanitizes to empty

    private RegressionGateRunner() {}

    /**
     * Reads the outside world the lifecycle depends on. The production implementation comes from
     * {@link #systemEnvironment()}; tests construct their own so no real environment is touched.
     */
    public interface Environment {
        /** @return true on a CI runner (suppresses the no-baseline bootstrap write) */
        boolean ci();

        /** @return true when an out-of-band baseline update was requested (env var or system property) */
        boolean updateRequested();

        /** @return the directory the per-baseline verdict JSON (named for the baseline stem) is written to */
        Path verdictDir();

        /** @return the sink for the one-time bootstrap / no-baseline banners and warnings */
        Consumer<String> log();
    }

    /**
     * Runs the gate lifecycle for one candidate against one baseline path.
     *
     * <p>Branch order (first match wins):
     *
     * <ol>
     *   <li><b>Update</b> — {@code config.updateBaseline()} or {@code env.updateRequested()}: overwrite
     *       the baseline from the candidate and pass. No comparison ran, so no verdict JSON is written.
     *   <li><b>No baseline, CI</b>: do not write a baseline (the checkout is ephemeral); emit a
     *       NO_BASELINE verdict and the loud banner, write the verdict JSON, and pass.
     *   <li><b>No baseline, local</b>: write the baseline from the candidate. Pass when {@code
     *       config.bootstrapPasses()} (the default, so the new file lands in the PR diff for review);
     *       otherwise throw once so the new file is reviewed and committed before it counts.
     *   <li><b>Compare</b>: read the baseline, evaluate, always write the verdict JSON, then throw on a
     *       FAIL or ERROR verdict, and on an INCONCLUSIVE one if the configuration says so.
     * </ol>
     *
     * @param candidate the candidate experiment result
     * @param baseline the baseline file path (already resolved; this layer applies no path convention)
     * @param config the gate configuration
     * @param env the injected environment
     * @return the verdict; the update and bootstrap paths return a {@code NO_BASELINE} verdict (no
     *     comparison ran), which the void assertion API discards
     * @throws IllegalStateException if a baseline would be written from a result with errored items
     * @throws AssertionError on a FAIL or ERROR verdict, and on a local missing baseline unless {@code
     *     config.bootstrapPasses()}
     * @throws UncheckedIOException if the baseline itself cannot be written or read (a real gate error,
     *     unlike the best-effort verdict-JSON write)
     */
    public static GateVerdict run(ExperimentResult candidate, Path baseline, GateConfig config, Environment env) {
        return run(candidate, null, baseline, config, env);
    }

    /**
     * Runs the experiment, then the gate lifecycle of {@link #run(ExperimentResult, Path, GateConfig,
     * Environment)}. Because the gate has the experiment, it can run a single suspicious example again
     * before it fails.
     *
     * @param experiment the experiment to run
     * @param baseline the baseline file path
     * @param config the gate configuration
     * @param env the injected environment
     * @return the result of the experiment. It holds the scores of the first run, not those of a recheck
     * @throws AssertionError as in the overload that takes a result
     */
    public static ExperimentResult run(Experiment experiment, Path baseline, GateConfig config, Environment env) {
        ExperimentResult candidate = experiment.run();
        run(candidate, experiment, baseline, config, env);
        return candidate;
    }

    private static GateVerdict run(
            ExperimentResult candidate, Experiment experiment, Path baseline, GateConfig config, Environment env) {
        if (config.updateBaseline() || env.updateRequested()) {
            writeBaseline(baseline, withBaselineRuns(candidate, experiment, config), config, env);
            env.log().accept("baseline updated at " + baseline.toAbsolutePath());
            // No comparison ran, so comparedPass stays false; the void assertion API discards the
            // returned verdict.
            return GateVerdict.noBaseline(candidate.passRate());
        }

        if (Files.notExists(baseline)) {
            if (env.ci()) {
                GateVerdict verdict = GateVerdict.noBaseline(candidate.passRate());
                writeVerdictJson(env, baseline, verdict);
                env.log()
                        .accept("No committed baseline; run locally with DOKIMOS_UPDATE_BASELINE=true and"
                                + " commit the file. The gate measured nothing.");
                return verdict;
            }
            writeBaseline(baseline, withBaselineRuns(candidate, experiment, config), config, env);
            // Absolute path so the user can locate the file just written.
            if (config.bootstrapPasses()) {
                env.log()
                        .accept("Baseline created at " + baseline.toAbsolutePath()
                                + ". Commit it so the gate compares against it from now on.");
                return GateVerdict.noBaseline(candidate.passRate());
            }
            throw new AssertionError(
                    "Baseline created at " + baseline.toAbsolutePath() + ". Review and commit it, then re-run.");
        }

        BaselineFile baselineFile = readBaseline(baseline);
        GateVerdict verdict = RegressionGate.evaluate(candidate, baselineFile, config, experiment);
        writeVerdictJson(env, baseline, verdict); // always, before any throw, so a CI action can post the comment
        // RegressionGate already folded failOnRegression and the coverage-loss guards into the status;
        // re-checking failOnRegression here would double-gate and suppress the coverage-loss failures
        // that fire independently of it.
        if (!verdict.passed()) {
            throw new AssertionError(
                    switch (verdict.status()) {
                        case "ERROR" -> errorMessage(verdict, candidate);
                        case "INCONCLUSIVE" -> inconclusiveMessage(verdict);
                        default -> failMessage(verdict, baseline, baselineFile);
                    });
        }
        for (GateVerdict.RegressedCase c : verdict.unconfirmedCases()) {
            env.log()
                    .accept("Item '" + c.index()
                            + "' scored worse, but not when the gate ran it again; not a regression.");
        }
        verdict.warnings().forEach(env.log());
        if ("INCONCLUSIVE".equals(verdict.status())) {
            env.log().accept(inconclusiveMessage(verdict));
        }
        return verdict;
    }

    /**
     * Returns the production environment: CI from {@code CI}/{@code GITHUB_ACTIONS}, the update flag
     * from {@code DOKIMOS_UPDATE_BASELINE} or the
     * {@code dokimos.updateBaseline} system property (Gradle and IntelliJ do not pass {@code -D} to the
     * test JVM), the verdict directory at {@code
     * target/dokimos}, and the log sink routed to this class's logger.
     *
     * @return the system-backed environment
     */
    public static Environment systemEnvironment() {
        boolean ci = truthy(System.getenv("CI")) || truthy(System.getenv("GITHUB_ACTIONS"));
        boolean update = truthy(System.getenv("DOKIMOS_UPDATE_BASELINE"))
                || truthy(System.getProperty("dokimos.updateBaseline"));
        return new Environment() {
            @Override
            public boolean ci() {
                return ci;
            }

            @Override
            public boolean updateRequested() {
                return update;
            }

            @Override
            public Path verdictDir() {
                return Path.of("target", "dokimos");
            }

            @Override
            public Consumer<String> log() {
                return LOGGER::info;
            }
        };
    }

    // --- internals ---

    /**
     * Adds runs to the first ones until there are as many as a baseline should hold, and runs single
     * crashed items again. If most items crashed at first, it returns them as they are, because the task
     * or the judge is down.
     */
    private static ExperimentResult withBaselineRuns(
            ExperimentResult candidate, Experiment experiment, GateConfig config) {
        List<ItemResult> first = candidate.itemResults();
        if (experiment == null || first.stream().filter(ItemResult::errored).count() * 2 > first.size()) {
            return candidate;
        }
        List<Example> examples = candidate.runResults().get(0).itemResults().stream()
                .map(ItemResult::example)
                .toList();
        List<ItemResult> results = new ArrayList<>();
        candidate.runResults().forEach(run -> results.addAll(run.itemResults()));
        List<Example> toRun = new ArrayList<>();
        for (int run = candidate.runResults().size(); run < config.baselineRuns(); run++) {
            toRun.addAll(examples);
        }
        results.addAll(ExampleRunner.run(experiment, toRun));

        for (int attempt = 0; attempt < BASELINE_RETRIES; attempt++) {
            List<Integer> crashed = IntStream.range(0, results.size())
                    .filter(i -> results.get(i).errored())
                    .boxed()
                    .toList();
            List<ItemResult> again = ExampleRunner.run(
                    experiment,
                    crashed.stream().map(i -> results.get(i).example()).toList());
            for (int i = 0; i < crashed.size(); i++) {
                results.set(crashed.get(i), again.get(i));
            }
        }

        List<RunResult> runs = new ArrayList<>();
        for (int start = 0; start < results.size(); start += examples.size()) {
            runs.add(new RunResult(runs.size(), results.subList(start, start + examples.size())));
        }
        return new ExperimentResult(candidate.name(), candidate.description(), candidate.metadata(), runs);
    }

    private static void writeBaseline(Path baseline, ExperimentResult candidate, GateConfig config, Environment env) {
        try {
            BaselineStore.write(baseline, candidate, config);
            logUnstableItems(BaselineStore.read(baseline), env);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write baseline at " + baseline.toAbsolutePath(), e);
        }
    }

    /** Names the items whose verdict changed between the runs of a new baseline. */
    private static void logUnstableItems(BaselineFile baseline, Environment env) {
        for (BaselineFile.BaselineItem item : baseline.items()) {
            for (BaselineFile.EvaluatorEntry e : item.evaluators()) {
                if (e.passes() == null) {
                    continue;
                }
                long passed = e.passes().stream().filter(p -> p).count();
                if (passed > 0 && passed < e.passes().size()) {
                    env.log()
                            .accept("Unstable item '" + item.key() + "' (" + item.input() + "): " + e.name()
                                    + " passed " + passed + " of " + e.passes().size() + " runs without a change.");
                }
            }
        }
    }

    private static BaselineFile readBaseline(Path baseline) {
        try {
            return BaselineStore.read(baseline);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read baseline at " + baseline.toAbsolutePath(), e);
        }
    }

    /**
     * Writes the verdict JSON best-effort, to a per-baseline file named for the baseline stem (so two
     * gates in one {@code verdictDir} do not clobber each other). The write is atomic — a temp file in
     * the same directory then an {@code ATOMIC_MOVE} (with a {@code REPLACE_EXISTING} fallback) — and
     * fully swallowed on failure (logged, never rethrown) so it can never mask the gate result (the
     * throw-on-FAIL or the pass-return proceeds regardless).
     */
    private static void writeVerdictJson(Environment env, Path baseline, GateVerdict verdict) {
        Path dir = env.verdictDir();
        Path target = dir.resolve(verdictFileName(baseline));
        try {
            Files.createDirectories(dir);
            Path tmp = Files.createTempFile(dir, ".gate-verdict-", ".tmp");
            try {
                Files.writeString(tmp, verdict.toJson(), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            env.log().accept("could not write verdict JSON at " + target + ": " + e.getMessage());
        }
    }

    /**
     * Derives the verdict filename from the baseline filename stem (trailing {@code .json} stripped),
     * sanitized to a single safe segment: any character outside {@code [A-Za-z0-9._-]} becomes
     * {@code -}. Falls back to {@code gate-verdict} when the stem is empty or {@code .}/{@code ..}.
     */
    private static String verdictFileName(Path baseline) {
        String name = baseline.getFileName() != null ? baseline.getFileName().toString() : "";
        String stem = name.regionMatches(
                        true, name.length() - VERDICT_SUFFIX.length(), VERDICT_SUFFIX, 0, VERDICT_SUFFIX.length())
                ? name.substring(0, name.length() - VERDICT_SUFFIX.length())
                : name;
        String slug = stem.replaceAll("[^A-Za-z0-9._-]", "-");
        if (slug.isEmpty() || ".".equals(slug) || "..".equals(slug)) {
            slug = VERDICT_FALLBACK;
        }
        return slug + VERDICT_SUFFIX;
    }

    /**
     * Builds the FAIL message: the pass-rate move, the top regressed evaluator(s) or case(s), and the
     * exact command plus path to accept the change. The path is rendered as passed in (relative for a
     * logical-name call) so the printed {@code commit <path>} is what the user actually commits.
     */
    private static String failMessage(GateVerdict verdict, Path baseline, BaselineFile baselineFile) {
        StringBuilder sb = new StringBuilder();
        if (verdict.baselinePassRate() != null && verdict.passRateDelta() != null) {
            sb.append("Eval gate FAILED: pass rate ")
                    .append(pct(verdict.baselinePassRate()))
                    .append(" -> ")
                    .append(pct(verdict.candidatePassRate()))
                    .append(" (")
                    .append(deltaPts(verdict.passRateDelta()))
                    .append(" pts).");
        } else {
            sb.append("Eval gate FAILED.");
        }

        List<GateVerdict.RegressedEvaluator> evaluators = verdict.regressedEvaluators();
        if (!evaluators.isEmpty()) {
            sb.append('\n').append(topEvaluators(evaluators));
            if (verdict.warnings().contains(RegressionGate.HIDDEN_DROP_WARNING)) {
                sb.append('\n').append(RegressionGate.HIDDEN_DROP_WARNING);
            }
        } else if (!verdict.cases().isEmpty()) {
            sb.append('\n').append(topCases(verdict, baselineFile));
            verdict.warnings().stream().limit(3).forEach(w -> sb.append('\n').append(w));
        } else {
            // A coverage-loss FAIL (removed evaluator/item) has no regressed evaluator or case; its
            // only explanation is the warning string, which would otherwise live solely in the JSON.
            for (String w : verdict.warnings()) {
                sb.append('\n').append(w);
            }
        }

        if (verdict.erroredCount() > 0) {
            sb.append('\n').append(topErrors(verdict));
        }
        sb.append("\nTo accept this change: re-run with DOKIMOS_UPDATE_BASELINE=true"
                + " (or -Ddokimos.updateBaseline) and commit ");
        sb.append(baseline);
        return sb.toString();
    }

    /**
     * Builds the ERROR message. It does not offer to accept the change, because a baseline from a run
     * with errors would record the outage.
     */
    private static String errorMessage(GateVerdict verdict, ExperimentResult candidate) {
        return "Eval gate ERROR: " + verdict.erroredCount()
                + " item(s) crashed, so the gate cannot tell whether quality changed. "
                + (verdict.comparedPass() ? "The other items show no regression." : "No item could be compared.")
                + "\n" + topErrors(verdict)
                + BaselineStore.errorDetails(candidate.runResults());
    }

    private static String inconclusiveMessage(GateVerdict verdict) {
        StringBuilder sb = new StringBuilder("Eval gate INCONCLUSIVE: a score got worse, but there are too few items"
                + " to tell whether the change is real.");
        for (GateVerdict.InconclusiveDrop d : verdict.inconclusiveDrops()) {
            sb.append('\n').append(GateVerdict.describe(d));
        }
        return sb.append("\nAdd examples to the dataset to find out.").toString();
    }

    private static String topErrors(GateVerdict verdict) {
        List<GateVerdict.ErroredItem> errors = verdict.erroredItems();
        StringBuilder sb = new StringBuilder("Errored items: ");
        int shown = Math.min(3, errors.size());
        for (int i = 0; i < shown; i++) {
            GateVerdict.ErroredItem e = errors.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(e.index())
                    .append(' ')
                    .append(e.source())
                    .append(" (")
                    .append(e.errorType())
                    .append(')');
        }
        int more = verdict.erroredCount() - shown;
        if (more > 0) {
            sb.append(" (+").append(more).append(" more)");
        }
        return sb.toString();
    }

    private static String topEvaluators(List<GateVerdict.RegressedEvaluator> evaluators) {
        StringBuilder sb = new StringBuilder("Regressed evaluators: ");
        int shown = Math.min(2, evaluators.size());
        for (int i = 0; i < shown; i++) {
            GateVerdict.RegressedEvaluator e = evaluators.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(e.evaluator())
                    .append(' ')
                    .append(mean(e.baselineMean()))
                    .append("->")
                    .append(mean(e.candidateMean()))
                    .append(" (p=")
                    .append(num(e.pValue()))
                    .append(')');
        }
        return sb.toString();
    }

    private static String topCases(GateVerdict verdict, BaselineFile baselineFile) {
        Map<String, String> inputs = new HashMap<>();
        baselineFile.items().forEach(item -> inputs.put(item.key(), item.input()));
        List<GateVerdict.RegressedCase> cases = verdict.cases();
        StringBuilder sb = new StringBuilder("Regressed cases: ");
        int shown = Math.min(3, cases.size());
        for (int i = 0; i < shown; i++) {
            GateVerdict.RegressedCase c = cases.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(c.index());
            List<GateVerdict.EvaluatorDrop> drops = c.evaluatorDrops();
            if (!drops.isEmpty()) {
                GateVerdict.EvaluatorDrop d = drops.get(0);
                sb.append(' ')
                        .append(d.evaluator())
                        .append(' ')
                        .append(mean(d.baselineMean()))
                        .append("->")
                        .append(mean(d.candidateMean()));
            }
            String input = inputs.get(c.index());
            if (input != null && !input.isEmpty()) {
                sb.append(" (").append(input).append(')');
            }
        }
        int more = verdict.totalRegressedCases() - shown;
        if (more > 0) {
            sb.append(" (+").append(more).append(" more)");
        }
        return sb.toString();
    }

    private static String pct(double rate) {
        return Math.round(rate * 100.0) + "%";
    }

    private static String deltaPts(double delta) {
        long pts = Math.round(delta * 100.0);
        return (pts > 0 ? "+" : "") + pts;
    }

    private static String mean(Double value) {
        return value != null ? num(value) : "n/a";
    }

    private static String num(double value) {
        // Compact number formatting for the FAIL message, matching the comment renderer.
        if (value == 0.0) {
            return "0";
        }
        String s = String.format(java.util.Locale.ROOT, "%.6f", value);
        return s.replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    private static boolean truthy(String v) {
        return v != null && (v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("yes"));
    }
}
