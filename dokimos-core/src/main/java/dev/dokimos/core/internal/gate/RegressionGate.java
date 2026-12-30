package dev.dokimos.core.internal.gate;

import dev.dokimos.core.EvalResult;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.ItemError;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.RunResult;
import dev.dokimos.core.gate.GateConfig;
import dev.dokimos.core.internal.ExampleRunner;
import dev.dokimos.core.internal.comparison.ComparisonStatus;
import dev.dokimos.core.internal.comparison.ItemComparison;
import dev.dokimos.core.internal.comparison.RunComparison;
import dev.dokimos.core.internal.comparison.RunComparisonResult;
import dev.dokimos.core.internal.gate.BaselineFile.BaselineItem;
import dev.dokimos.core.internal.gate.BaselineFile.EvaluatorEntry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Compares a candidate experiment result against a committed baseline and produces a {@link
 * GateVerdict}. This is the comparison step only; reading the baseline file and turning a verdict
 * into a test failure are handled by {@link RegressionGateRunner} and {@link
 * dev.dokimos.core.Assertions}.
 *
 * <p>The gate fails if either of two independent guards fires:
 *
 * <ul>
 *   <li><b>Guard 1 (broad)</b> — the {@link RunComparison} engine reports a significant aggregate
 *       pass-rate drop or any significantly regressed evaluator ({@link
 *       RunComparisonResult#hasRegressions()}). It stays quiet on judge noise but cannot see a
 *       localized break on a small dataset.
 *   <li><b>Guard 2 (localized-severe)</b> — any shared item whose worst raw per-evaluator score drop
 *       falls below {@code -severityMargin}. This catches a single item that breaks hard even when
 *       the aggregate change is not significant. When the gate gets the experiment itself, it first
 *       runs such an item again and compares the new scores with those in the baseline.
 * </ul>
 *
 * <p>Coverage-loss conditions fail the gate independently of {@code failOnRegression}, because guard
 * 1 cannot see them: a removed evaluator (per {@code onRemovedEvaluator}), a removed item (only when
 * {@code failOnRemovedItems}), and — under {@code dataset_item_id} pairing — a candidate item with no
 * id, which pairs against nothing and would hide a regression on it (always a FAIL). A baseline id
 * absent from the candidate warns; whether it also fails is governed by {@code failOnRemovedItems}. A
 * threshold change between sides only warns. A candidate that has no item of the baseline always fails,
 * because nothing was compared.
 *
 * <p>Items where the task or an evaluator threw are left out of the comparison on both sides, because
 * a crash is not a quality drop. A regression on the other items still gives {@code FAIL}. Otherwise
 * the status is {@code ERROR}, unless {@link GateConfig#onErroredItems()} is {@code WARN} and at least
 * one item could be compared.
 *
 * <p>If nothing fails the gate but an evaluator's mean dropped by at least 0.05, the status is {@code
 * INCONCLUSIVE}. This happens with few items, or with scores that vary a lot, where the significance
 * test cannot see such a drop. {@link GateConfig#onInconclusive()} decides whether that fails the gate.
 */
public final class RegressionGate {

    /** Cap on regressed cases shown inline, to keep the PR comment bounded. */
    private static final int MAX_CASES = 50;

    /** Explains a failed gate although the shown pass rate went up. */
    static final String HIDDEN_DROP_WARNING = "The pass rates cover all items, and items were added or removed."
            + " On the items in both runs, the pass rate dropped.";

    /** Explains a failed gate when there was nothing to compare. */
    static final String NOTHING_IN_COMMON_WARNING = "No item of the baseline is in this run, so the gate compared"
            + " nothing. Check the item ids and the dataset, or write the baseline again.";

    /** Most recheck runs when the baseline holds one run per item. All of them must be low. */
    private static final int RECHECKS_WITHOUT_BASELINE_RUNS = 3;

    /** Up to this many recheck runs the gate adds by itself when the test needs more. */
    private static final int MAX_RECHECKS = 20;

    /** The smallest drop of a mean score that is reported as inconclusive. Smaller ones are normal noise. */
    private static final double INCONCLUSIVE_DROP = 0.05;

    private static final double PRECISION_SCALE = 1_000_000.0; // 6 decimals, matching the baseline writer

    private RegressionGate() {}

    /**
     * Compares a candidate against a baseline and returns the gate verdict.
     *
     * @param candidate the candidate experiment result
     * @param baseline the committed baseline to compare against
     * @param config the gate configuration
     * @return the verdict (status {@code PASS}, {@code FAIL}, {@code ERROR} or {@code INCONCLUSIVE}; never {@code NO_BASELINE}, which the
     *     assertion layer produces when no baseline file exists)
     */
    public static GateVerdict evaluate(ExperimentResult candidate, BaselineFile baseline, GateConfig config) {
        return evaluate(candidate, baseline, config, null);
    }

    /**
     * Same as {@link #evaluate(ExperimentResult, BaselineFile, GateConfig)}, but runs an example again
     * before failing on it.
     *
     * <p>This happens only when nothing else fails the gate. See {@link #droppedAgain} for when a drop
     * counts.
     *
     * @param experiment the experiment that produced the candidate, or null to never run again
     */
    static GateVerdict evaluate(
            ExperimentResult candidate, BaselineFile baseline, GateConfig config, Experiment experiment) {
        boolean byId = "dataset_item_id".equals(baseline.pairing());

        // Round candidate scores to 6 decimals up front: the baseline writer rounds, so the live
        // candidate is the only unrounded input. Skipping this reintroduces phantom deltas and can
        // flip the engine's binary/continuous path (it inspects the raw double).
        List<RunResult> allCandidateRuns = roundedCandidateRuns(candidate);
        boolean candidateMissingId = byId && anyCandidateMissingId(allCandidateRuns);
        LinkedHashMap<String, GateVerdict.ErroredItem> errored = erroredItems(allCandidateRuns, byId);

        // Leave errored items out on both sides. Their original keys are kept, because removing an item
        // shifts the positions that positional pairing would otherwise use.
        Map<ItemResult, String> keys = new IdentityHashMap<>();
        List<RunResult> candidateRuns = withoutErrored(allCandidateRuns, errored.keySet(), byId, keys);
        List<RunResult> baselineRuns =
                withoutErrored(BaselineStore.toRunResults(baseline), errored.keySet(), byId, keys);
        BaselineFile comparedBaseline = withoutErrored(baseline, errored.keySet());

        Map<String, Map<String, Double>> candidateMeans = candidateMeans(candidateRuns, keys);
        boolean noItemInCommon =
                comparedBaseline.items().stream().noneMatch(item -> candidateMeans.containsKey(item.key()));
        // Crashes explain an empty comparison only if an item of the baseline crashed. If none did, the ids
        // do not match, and the gate fails for that below.
        if (noItemInCommon && baseline.items().stream().anyMatch(item -> errored.containsKey(item.key()))) {
            return nothingCompared(baseline.pairing(), errored);
        }

        RunComparison.Builder engine = RunComparison.builder()
                .alpha(config.alpha())
                .seed(config.seed())
                .permutationIterations(config.permutationIterations())
                .bootstrapIterations(config.bootstrapIterations());
        if (byId || !errored.isEmpty()) {
            engine.itemKey(keys::get);
        }
        RunComparisonResult result = engine.build().compare(baselineRuns, candidateRuns);

        boolean guard1 = result.hasRegressions();

        List<GateVerdict.RegressedCase> guard2Cases = new ArrayList<>();
        Set<String> lowerIsBetter = RunComparison.lowerIsBetter(baselineRuns, candidateRuns);
        collectGuard2(comparedBaseline, candidateMeans, lowerIsBetter, config.severityMargin(), guard2Cases);

        List<String> warnings = new ArrayList<>();
        boolean removedEvaluatorFail = checkRemovedEvaluators(comparedBaseline, candidateRuns, config, warnings);
        checkThresholdDrift(comparedBaseline, candidateRuns, warnings);
        if (result.passRateRegressed() && result.passRateDelta() >= 0) {
            warnings.add(0, HIDDEN_DROP_WARNING);
        }
        if (result.removedCount() > 0) {
            warnings.add(result.removedCount() + " baseline item(s) removed; excluded from the significance test.");
        }
        boolean removedItemFail = config.failOnRemovedItems() && result.removedCount() > 0;

        // Coverage-loss under id pairing: an item the candidate cannot key by id pairs against
        // nothing, so a real regression on it slips both guards. Fail the gate. A baseline id absent
        // from the candidate is a likely rename or loss; name it, but leave the FAIL-vs-warn decision
        // to the removed-item path (failOnRemovedItems), which already counts it.
        boolean idPairingBrokenFail = false;
        if (byId) {
            if (candidateMissingId) {
                idPairingBrokenFail = true;
                warnings.add("pairing is dataset_item_id but the candidate has item(s) with no datasetItemId;"
                        + " they cannot be paired by id, so a regression on them would slip both guards."
                        + " Give every candidate item a stable id, or re-baseline with positional pairing.");
            }
        }

        // With no item on both sides, neither guard can see anything, so a pass would say nothing about
        // quality. One warning says this, instead of one for each missing id.
        if (noItemInCommon) {
            warnings.add(0, NOTHING_IN_COMMON_WARNING);
        } else if (byId) {
            for (String missing : missingBaselineIds(comparedBaseline, candidateMeans)) {
                warnings.add("Baseline item id '" + missing + "' is not in the candidate (likely a rename or"
                        + " loss); it is excluded from the comparison. Re-baseline to accept, or restore the id.");
            }
        }

        List<GateVerdict.RegressedCase> unconfirmed = new ArrayList<>();
        if (experiment != null
                && config.recheckRuns() > 0
                && config.failOnRegression()
                && !(guard1 || removedEvaluatorFail || removedItemFail || idPairingBrokenFail)) {
            guard2Cases = recheck(
                    guard2Cases,
                    comparedBaseline,
                    examplesByKey(candidateRuns, keys),
                    candidate.runResults().size(),
                    experiment,
                    lowerIsBetter,
                    config,
                    unconfirmed,
                    errored,
                    warnings);
        }

        boolean regressionFail = config.failOnRegression() && (guard1 || !guard2Cases.isEmpty());
        boolean fail =
                regressionFail || removedEvaluatorFail || removedItemFail || idPairingBrokenFail || noItemInCommon;
        boolean error = !fail && !errored.isEmpty() && config.onErroredItems() == GateConfig.ErroredItemPolicy.FAIL;
        List<GateVerdict.InconclusiveDrop> inconclusive = fail || error || guard1 || !guard2Cases.isEmpty()
                ? List.of()
                : inconclusiveDrops(
                        comparedBaseline, candidateMeans, lowerIsBetter, unconfirmed, errored.keySet(), config.alpha());
        String status = fail ? "FAIL" : error ? "ERROR" : inconclusive.isEmpty() ? "PASS" : "INCONCLUSIVE";
        boolean inconclusiveFail =
                !inconclusive.isEmpty() && config.onInconclusive() == GateConfig.InconclusivePolicy.FAIL;
        if (!errored.isEmpty()) {
            warnings.add(errored.size() + " item(s) errored; excluded from the comparison.");
        }

        List<GateVerdict.RegressedEvaluator> regressedEvaluators = result.regressions().stream()
                .map(d -> new GateVerdict.RegressedEvaluator(
                        d.evaluatorName(),
                        d.baselineMean(),
                        d.candidateMean(),
                        // result.regressions() pre-filters to significant deltas, so significance() is non-null.
                        d.delta(),
                        d.significance().pValue()))
                .toList();

        // Union guard-1 cases (significance-gated REGRESSED items) with the guard-2 cases it cannot
        // see, keyed by the comparison key. On a key collision the two guards may have caught
        // DIFFERENT evaluators, so merge their drops rather than dropping one guard's evidence —
        // otherwise guard 2's severe localized break is hidden behind guard 1's milder one.
        LinkedHashMap<String, GateVerdict.RegressedCase> byKey = new LinkedHashMap<>();
        for (GateVerdict.RegressedCase c : guard1Cases(result)) {
            byKey.put(c.index(), c);
        }
        for (GateVerdict.RegressedCase c : guard2Cases) {
            byKey.merge(c.index(), c, RegressionGate::mergeCases);
        }
        int totalCaseCount = byKey.size();
        List<GateVerdict.RegressedCase> shown =
                byKey.values().stream().limit(MAX_CASES).toList();
        // Truncation is measured against the deduped union total, not the engine's significance-gated
        // count, which undercounts once guard 2 contributes cases.
        boolean casesTruncated = totalCaseCount > shown.size();

        boolean significant = result.passRateSignificance().significant();

        // The displayed regressed-case count must cover the union of both guards' cases: the engine's
        // significance-gated count is 0 for a guard-2-only break, which would otherwise show "0
        // regressed cases" above a populated list. totalRegressedCases carries the exact pre-cap total.
        int displayedRegressedCount = Math.max(result.regressedCount(), totalCaseCount);

        return new GateVerdict(
                status,
                !fail && !error && !inconclusiveFail,
                comparedBaseline.pairing(),
                // Without a common item, a change of the pass rate would compare two unrelated sets.
                noItemInCommon ? null : result.baselinePassRate(),
                result.candidatePassRate(),
                noItemInCommon ? null : result.passRateDelta(),
                significant,
                result.improvedCount(),
                displayedRegressedCount,
                totalCaseCount,
                result.unchangedCount(),
                result.addedCount(),
                result.removedCount(),
                regressedEvaluators,
                shown,
                casesTruncated,
                !noItemInCommon,
                List.copyOf(warnings),
                errored.size(),
                errored.values().stream().limit(MAX_CASES).toList(),
                unconfirmed.stream().limit(MAX_CASES).toList(),
                inconclusive);
    }

    /** The verdict when errors left no item that is on both sides, whatever the errored-item policy is. */
    private static GateVerdict nothingCompared(String pairing, LinkedHashMap<String, GateVerdict.ErroredItem> errored) {
        return new GateVerdict(
                "ERROR",
                false,
                pairing,
                null,
                0.0,
                null,
                false,
                0,
                0,
                0,
                0,
                0,
                0,
                List.of(),
                List.of(),
                false,
                false,
                List.of(),
                errored.size(),
                errored.values().stream().limit(MAX_CASES).toList(),
                List.of(),
                List.of());
    }

    /**
     * Merges a guard-2 case into a colliding guard-1 case: keeps every drop from the first, then
     * appends any evaluator the second caught that the first did not. Identity (datasetItemId/index)
     * is the same on both sides because they share a key, so the first wins.
     */
    private static GateVerdict.RegressedCase mergeCases(
            GateVerdict.RegressedCase first, GateVerdict.RegressedCase second) {
        List<GateVerdict.EvaluatorDrop> merged = new ArrayList<>(first.evaluatorDrops());
        Set<String> seen = new HashSet<>();
        for (GateVerdict.EvaluatorDrop d : merged) {
            seen.add(d.evaluator());
        }
        for (GateVerdict.EvaluatorDrop d : second.evaluatorDrops()) {
            if (seen.add(d.evaluator())) {
                merged.add(d);
            }
        }
        return new GateVerdict.RegressedCase(first.datasetItemId(), first.index(), merged);
    }

    // --- internals ---

    /** The errored candidate items by key, with the first error of each. An item counts once across runs. */
    private static LinkedHashMap<String, GateVerdict.ErroredItem> erroredItems(List<RunResult> runs, boolean byId) {
        LinkedHashMap<String, GateVerdict.ErroredItem> errored = new LinkedHashMap<>();
        for (RunResult run : runs) {
            List<ItemResult> items = run.itemResults();
            for (int i = 0; i < items.size(); i++) {
                ItemResult item = items.get(i);
                if (item.errored()) {
                    String key = itemKey(item, i, byId);
                    errored.putIfAbsent(key, erroredItem(key, item.errors().get(0)));
                }
            }
        }
        return errored;
    }

    /** Drops the errored items from every run and records the key of each item that stays. */
    private static List<RunResult> withoutErrored(
            List<RunResult> runs, Set<String> errored, boolean byId, Map<ItemResult, String> keys) {
        List<RunResult> kept = new ArrayList<>(runs.size());
        for (RunResult run : runs) {
            List<ItemResult> items = new ArrayList<>(run.itemResults().size());
            for (int i = 0; i < run.itemResults().size(); i++) {
                ItemResult item = run.itemResults().get(i);
                String key = itemKey(item, i, byId);
                if (!errored.contains(key)) {
                    items.add(item);
                    keys.put(item, key);
                }
            }
            kept.add(new RunResult(run.runIndex(), items));
        }
        return kept;
    }

    private static BaselineFile withoutErrored(BaselineFile baseline, Set<String> errored) {
        if (errored.isEmpty()) {
            return baseline;
        }
        return new BaselineFile(
                baseline.formatVersion(),
                baseline.experiment(),
                baseline.dataset(),
                baseline.pairing(),
                baseline.runsPerItem(),
                baseline.items().stream()
                        .filter(item -> !errored.contains(item.key()))
                        .toList(),
                baseline.provenance());
    }

    /** The key the comparison pairs an item by: its dataset item id, or its position in the run. */
    private static String itemKey(ItemResult item, int index, boolean byId) {
        String id = byId ? item.example().datasetItemId() : null;
        return id != null ? id : "item-" + index;
    }

    private static List<RunResult> roundedCandidateRuns(ExperimentResult candidate) {
        List<RunResult> runs = new ArrayList<>(candidate.runResults().size());
        for (RunResult run : candidate.runResults()) {
            List<ItemResult> items = new ArrayList<>(run.itemResults().size());
            for (ItemResult item : run.itemResults()) {
                List<EvalResult> evals = new ArrayList<>(item.evalResults().size());
                for (EvalResult er : item.evalResults()) {
                    evals.add(new EvalResult(
                            er.name(),
                            round6(er.score()),
                            er.threshold(),
                            er.success(),
                            er.reason(),
                            er.metadata(),
                            er.lowerIsBetter()));
                }
                items.add(new ItemResult(item.example(), item.actualOutputs(), evals, null, item.errors()));
            }
            runs.add(new RunResult(run.runIndex(), items));
        }
        return runs;
    }

    /**
     * Candidate per-item per-evaluator mean across runs, rounded to 6 decimals (matching the
     * baseline writer's projection so an unchanged item yields delta exactly 0.0). Items are keyed
     * the same way the engine pairs them.
     */
    private static Map<String, Map<String, Double>> candidateMeans(List<RunResult> runs, Map<ItemResult, String> keys) {
        Map<String, Map<String, double[]>> sums = new LinkedHashMap<>(); // key -> eval -> {sum, count}
        for (RunResult run : runs) {
            for (ItemResult item : run.itemResults()) {
                String key = keys.get(item);
                Map<String, double[]> evals = sums.computeIfAbsent(key, k -> new LinkedHashMap<>());
                for (EvalResult er : item.evalResults()) {
                    double[] acc = evals.computeIfAbsent(er.name(), n -> new double[2]);
                    acc[0] += er.score();
                    acc[1] += 1;
                }
            }
        }
        Map<String, Map<String, Double>> means = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, double[]>> e : sums.entrySet()) {
            Map<String, Double> evals = new LinkedHashMap<>();
            for (Map.Entry<String, double[]> ev : e.getValue().entrySet()) {
                double[] acc = ev.getValue();
                evals.put(ev.getKey(), round6(acc[0] / acc[1]));
            }
            means.put(e.getKey(), evals);
        }
        return means;
    }

    /**
     * Fires guard 2 and appends a case for each item on which an evaluator got worse by more than {@code
     * severityMargin}. The drops keep the raw scores, so for an evaluator where lower is better, the
     * delta of a drop is positive. Only the breaching evaluators become drops. Deltas are taken from
     * the baseline entries and the candidate means rather than from {@link
     * ItemComparison#evaluatorDeltas()}, which the engine reports as UNCHANGED when an evaluator's
     * overall verdict is not significant — the case this guard exists to catch.
     *
     */
    private static void collectGuard2(
            BaselineFile baseline,
            Map<String, Map<String, Double>> candidateMeans,
            Set<String> lowerIsBetter,
            double severityMargin,
            List<GateVerdict.RegressedCase> out) {
        for (BaselineItem item : baseline.items()) {
            Map<String, Double> candEvals = candidateMeans.get(item.key());
            if (candEvals == null) {
                continue; // removed item — not a guard-2 concern
            }
            List<GateVerdict.EvaluatorDrop> drops = new ArrayList<>();
            for (EvaluatorEntry e : item.evaluators()) {
                Double cm = candEvals.get(e.name());
                if (cm == null) {
                    continue; // missing evaluator — handled by the removed-evaluator check
                }
                double delta = round6(cm - e.score());
                if ((lowerIsBetter.contains(e.name()) ? -delta : delta) < -severityMargin) {
                    drops.add(new GateVerdict.EvaluatorDrop(e.name(), e.score(), cm, delta));
                }
            }
            if (!drops.isEmpty()) {
                drops.sort((a, b) -> a.evaluator().compareTo(b.evaluator()));
                out.add(new GateVerdict.RegressedCase(
                        isDatasetItemKey(item.key()) ? item.key() : null, item.key(), drops));
            }
        }
    }

    /**
     * Finds evaluators whose mean got worse by at least {@link #INCONCLUSIVE_DROP} although no guard fired.
     * A drop that the recheck did not confirm is left out for that evaluator only.
     */
    private static List<GateVerdict.InconclusiveDrop> inconclusiveDrops(
            BaselineFile baseline,
            Map<String, Map<String, Double>> candidateMeans,
            Set<String> lowerIsBetter,
            List<GateVerdict.RegressedCase> unconfirmed,
            Set<String> errored,
            double alpha) {
        Map<String, Set<String>> skipped = new HashMap<>(); // evaluator -> item keys
        for (GateVerdict.RegressedCase c : unconfirmed) {
            for (GateVerdict.EvaluatorDrop drop : c.evaluatorDrops()) {
                skipped.computeIfAbsent(drop.evaluator(), k -> new HashSet<>()).add(c.index());
            }
        }
        List<GateVerdict.InconclusiveDrop> drops = new ArrayList<>();
        Map<String, List<double[]>> pairsByEvaluator = new LinkedHashMap<>(); // {baseline, candidate}
        for (String name : evaluatorNames(baseline)) {
            List<double[]> pairs = pairsByEvaluator.computeIfAbsent(name, k -> new ArrayList<>());
            for (BaselineItem item : baseline.items()) {
                Double candidate =
                        candidateMeans.getOrDefault(item.key(), Map.of()).get(name);
                if (candidate == null
                        || errored.contains(item.key())
                        || skipped.getOrDefault(name, Set.of()).contains(item.key())) {
                    continue;
                }
                for (EvaluatorEntry e : item.evaluators()) {
                    if (e.name().equals(name)) {
                        pairs.add(new double[] {e.score(), candidate});
                    }
                }
            }
        }
        // The comparison tests all evaluators together, so each one that varies raises the bar.
        long varying = pairsByEvaluator.values().stream()
                .filter(pairs -> pairs.stream().filter(p -> p[0] != p[1]).count() >= minItems(alpha))
                .count();
        for (Map.Entry<String, List<double[]>> evaluator : pairsByEvaluator.entrySet()) {
            List<double[]> pairs = evaluator.getValue();
            double baselineMean =
                    pairs.stream().mapToDouble(p -> p[0]).average().orElse(0.0);
            double candidateMean =
                    pairs.stream().mapToDouble(p -> p[1]).average().orElse(0.0);
            int sign = lowerIsBetter.contains(evaluator.getKey()) ? -1 : 1;
            double drop = round6(sign * (baselineMean - candidateMean));
            if (drop >= INCONCLUSIVE_DROP) {
                drops.add(new GateVerdict.InconclusiveDrop(
                        evaluator.getKey(),
                        round6(baselineMean),
                        round6(candidateMean),
                        pairs.size(),
                        itemsNeeded(pairs, sign * drop, alpha, Math.max(1, varying))));
            }
        }
        return drops;
    }

    /**
     * Estimates how many items it takes to show the drop, assuming that the drop is real and the scores
     * keep varying as much as they did here. Drops look larger than they are when they stand out on a few
     * items, so this is a rough guide.
     */
    private static int itemsNeeded(List<double[]> pairs, double drop, double alpha, long evaluators) {
        double sumOfSquares = 0.0;
        for (double[] p : pairs) {
            double deviation = (p[0] - p[1]) - drop;
            sumOfSquares += deviation * deviation;
        }
        double variance = pairs.size() > 1 ? sumOfSquares / (pairs.size() - 1) : 0.0;
        // Standard errors for the significance level, plus 0.84 to find the drop in 80% of the cases.
        double errors = normalQuantile(alpha / evaluators / 2) + 0.84;
        int forDrop = (int) Math.ceil(errors * errors * variance / (drop * drop));
        return Math.max(Math.max(forDrop, minItems(alpha)), pairs.size() + 1);
    }

    /** The fewest items that can be significant. With n items, the smallest possible p-value is 2 / 2^n. */
    private static int minItems(double alpha) {
        int items = 1;
        while (Math.pow(2.0, 1 - items) >= alpha) {
            items++;
        }
        return items;
    }

    /** The value that a standard normal variable exceeds with probability p, for p up to 0.5 (Abramowitz and Stegun 26.2.23). */
    static double normalQuantile(double p) {
        double t = Math.sqrt(-2.0 * Math.log(p));
        return t - (2.515517 + t * (0.802853 + t * 0.010328)) / (1.0 + t * (1.432788 + t * (0.189269 + t * 0.001308)));
    }

    private static Map<String, Example> examplesByKey(List<RunResult> runs, Map<ItemResult, String> keys) {
        Map<String, Example> examples = new HashMap<>();
        for (RunResult run : runs) {
            for (ItemResult item : run.itemResults()) {
                examples.putIfAbsent(keys.get(item), item.example());
            }
        }
        return examples;
    }

    /**
     * Measures each case again and splits its drops: the confirmed ones are returned, the others are added
     * to {@code unconfirmed}. Runs that crash are ignored. If too many of them crash to decide on a drop,
     * the item is added to {@code errored} instead, because a crash says nothing about quality.
     */
    private static List<GateVerdict.RegressedCase> recheck(
            List<GateVerdict.RegressedCase> cases,
            BaselineFile baseline,
            Map<String, Example> examples,
            int candidateRuns,
            Experiment experiment,
            Set<String> lowerIsBetter,
            GateConfig config,
            List<GateVerdict.RegressedCase> unconfirmed,
            Map<String, GateVerdict.ErroredItem> errored,
            List<String> warnings) {
        if (cases.isEmpty()) {
            return cases;
        }
        if (baseline.runsPerItem() == 1) {
            warnings.add("The baseline holds one run per item, so the gate cannot tell which items vary without a"
                    + " change. Write it again from the experiment to avoid false alarms.");
        }
        // Each tested drop is another chance for a false alarm, so the drops share the significance level.
        double alpha = config.alpha()
                / cases.stream().mapToInt(c -> c.evaluatorDrops().size()).sum();
        int runs = Math.max(candidateRuns, recheckRuns(config.recheckRuns(), baseline.runsPerItem(), alpha));
        List<Example> toRun = new ArrayList<>(cases.size() * runs);
        for (GateVerdict.RegressedCase c : cases) {
            toRun.addAll(Collections.nCopies(runs, examples.get(c.index())));
        }
        List<ItemResult> results = ExampleRunner.run(experiment, toRun);
        Map<String, Map<String, List<Double>>> baselineScores = baselineScores(baseline);

        List<GateVerdict.RegressedCase> confirmed = new ArrayList<>();
        for (int i = 0; i < cases.size(); i++) {
            GateVerdict.RegressedCase c = cases.get(i);
            List<ItemResult> again = results.subList(i * runs, (i + 1) * runs);
            List<GateVerdict.EvaluatorDrop> confirmedDrops = new ArrayList<>();
            List<GateVerdict.EvaluatorDrop> unconfirmedDrops = new ArrayList<>();
            for (GateVerdict.EvaluatorDrop drop : c.evaluatorDrops()) {
                List<Double> scores = scores(again, drop.evaluator());
                if (scores.size() * 2 <= runs) {
                    errored.computeIfAbsent(c.index(), key -> erroredItem(key, firstError(again, drop.evaluator())));
                } else if (droppedAgain(
                        higherIsBetter(baselineScores.get(c.index()).get(drop.evaluator()), drop, lowerIsBetter),
                        higherIsBetter(scores, drop, lowerIsBetter),
                        config,
                        alpha)) {
                    confirmedDrops.add(drop);
                } else {
                    unconfirmedDrops.add(drop);
                }
            }
            if (!confirmedDrops.isEmpty()) {
                confirmed.add(new GateVerdict.RegressedCase(c.datasetItemId(), c.index(), confirmedDrops));
            }
            if (!unconfirmedDrops.isEmpty()) {
                unconfirmed.add(new GateVerdict.RegressedCase(c.datasetItemId(), c.index(), unconfirmedDrops));
            }
        }
        return confirmed;
    }

    /** The score of an evaluator in each run where it finished, averaged over evaluators that share the name. */
    private static List<Double> scores(List<ItemResult> runs, String evaluator) {
        List<Double> scores = new ArrayList<>(runs.size());
        for (ItemResult run : runs) {
            run.evalResults().stream()
                    .filter(er -> er.name().equals(evaluator))
                    .mapToDouble(EvalResult::score)
                    .average()
                    .ifPresent(scores::add);
        }
        return scores;
    }

    /** Flips the sign of scores for which lower is better, so that a drop always means worse. */
    private static List<Double> higherIsBetter(
            List<Double> scores, GateVerdict.EvaluatorDrop drop, Set<String> lowerIsBetter) {
        return lowerIsBetter.contains(drop.evaluator())
                ? scores.stream().map(score -> -score).toList()
                : scores;
    }

    private static ItemError firstError(List<ItemResult> runs, String evaluator) {
        return runs.stream()
                .flatMap(run -> run.errors().stream())
                .filter(error -> error.evaluator() == null || error.evaluator().equals(evaluator))
                .findFirst()
                .orElseGet(() -> new ItemError(evaluator, "missing score", ""));
    }

    private static GateVerdict.ErroredItem erroredItem(String key, ItemError error) {
        return new GateVerdict.ErroredItem(
                isDatasetItemKey(key) ? key : null,
                key,
                error.evaluator() != null ? error.evaluator() : "task",
                error.type());
    }

    /**
     * Decides whether a drop is real. The mean of the new runs must again be below the baseline by more
     * than the severity margin, and:
     *
     * <ul>
     *   <li>if the baseline holds several runs, a permutation test must show that the new scores are lower
     *       than those of the baseline. An item that also scored low now and then in the baseline needs
     *       clearly lower scores to count.
     *   <li>if the baseline holds one run, every new run must be that low.
     * </ul>
     */
    private static boolean droppedAgain(List<Double> baseline, List<Double> again, GateConfig config, double alpha) {
        double baselineMean = mean(baseline);
        if (round6(mean(again) - baselineMean) >= -config.severityMargin()) {
            return false;
        }
        if (baseline.size() == 1) {
            return again.stream().allMatch(score -> round6(score - baselineMean) < -config.severityMargin());
        }
        // With few runs or many drops, not even a clean drop reaches the significance level. It still counts.
        double smallest = 1.0 / DropTest.arrangements(baseline.size(), again.size());
        return DropTest.pValue(baseline, again, config.seed()) <= Math.max(alpha, smallest);
    }

    /**
     * How often to run an item again: as often as configured, and more if the test needs that to reach the
     * significance level.
     */
    static int recheckRuns(int configured, int baselineRuns, double alpha) {
        if (baselineRuns == 1) {
            return Math.min(configured, RECHECKS_WITHOUT_BASELINE_RUNS);
        }
        int runs = configured;
        while (1.0 / DropTest.arrangements(baselineRuns, runs) > alpha && runs < MAX_RECHECKS) {
            runs++;
        }
        return runs;
    }

    private static Map<String, Map<String, List<Double>>> baselineScores(BaselineFile baseline) {
        Map<String, Map<String, List<Double>>> scores = new HashMap<>();
        for (BaselineItem item : baseline.items()) {
            Map<String, List<Double>> byEvaluator = scores.computeIfAbsent(item.key(), k -> new HashMap<>());
            for (EvaluatorEntry e : item.evaluators()) {
                byEvaluator.put(e.name(), e.runScores());
            }
        }
        return scores;
    }

    private static double mean(List<Double> values) {
        return values.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
    }

    private static List<GateVerdict.RegressedCase> guard1Cases(RunComparisonResult result) {
        List<GateVerdict.RegressedCase> cases = new ArrayList<>();
        for (ItemComparison item : result.items()) {
            if (item.status() != ComparisonStatus.REGRESSED) {
                continue;
            }
            List<GateVerdict.EvaluatorDrop> drops = item.evaluatorDeltas().stream()
                    .filter(d -> d.status() == ComparisonStatus.REGRESSED)
                    .map(d -> new GateVerdict.EvaluatorDrop(
                            d.evaluatorName(), d.baselineMean(), d.candidateMean(), d.delta()))
                    .toList();
            String key = item.key();
            cases.add(new GateVerdict.RegressedCase(isDatasetItemKey(key) ? key : null, key, drops));
        }
        return cases;
    }

    /** Whether any candidate item lacks a datasetItemId, so it cannot be paired by id. */
    private static boolean anyCandidateMissingId(List<RunResult> runs) {
        for (RunResult run : runs) {
            for (ItemResult item : run.itemResults()) {
                if (item.example().datasetItemId() == null) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Baseline item keys (ids) that no candidate item carries, sorted for a stable warning order. */
    private static TreeSet<String> missingBaselineIds(
            BaselineFile baseline, Map<String, Map<String, Double>> candidateMeans) {
        TreeSet<String> missing = new TreeSet<>();
        for (BaselineItem item : baseline.items()) {
            if (!candidateMeans.containsKey(item.key())) {
                missing.add(item.key());
            }
        }
        return missing;
    }

    /**
     * Fails (or warns) when an evaluator present in the baseline is absent from the candidate. Guard
     * 1 cannot see this: a one-sided evaluator co-occurs on no shared item and is reported UNCHANGED.
     *
     * @return true if the gate must fail because of a removed evaluator
     */
    private static boolean checkRemovedEvaluators(
            BaselineFile baseline, List<RunResult> candidateRuns, GateConfig config, List<String> warnings) {
        TreeSet<String> removed = new TreeSet<>(evaluatorNames(baseline));
        removed.removeAll(candidateEvaluatorNames(candidateRuns));
        for (String name : removed) {
            warnings.add("Evaluator '" + name
                    + "' is in the baseline but missing from the candidate; a dropped evaluator hides any"
                    + " regression it would have caught. Re-baseline to accept, or restore the evaluator.");
        }
        return !removed.isEmpty() && config.onRemovedEvaluator() == GateConfig.RemovedEvaluatorPolicy.FAIL;
    }

    /** Warns once per evaluator whose stored baseline threshold differs from the candidate's. */
    private static void checkThresholdDrift(
            BaselineFile baseline, List<RunResult> candidateRuns, List<String> warnings) {
        Map<String, Double> baselineThresholds = new LinkedHashMap<>();
        for (BaselineItem item : baseline.items()) {
            for (EvaluatorEntry e : item.evaluators()) {
                baselineThresholds.putIfAbsent(e.name(), e.threshold());
            }
        }
        Map<String, Double> candidateThresholds = candidateThresholds(candidateRuns);
        TreeSet<String> shared = new TreeSet<>(baselineThresholds.keySet());
        shared.retainAll(candidateThresholds.keySet());
        for (String name : shared) {
            Double bt = baselineThresholds.get(name);
            Double ct = candidateThresholds.get(name);
            if (!Objects.equals(bt, ct)) {
                warnings.add("Evaluator '" + name + "' threshold changed (baseline " + bt + " vs candidate "
                        + ct + "); pass/fail is compared under each side's own threshold, so the pass-rate"
                        + " comparison may be apples-to-oranges. Re-baseline to realign.");
            }
        }
    }

    private static TreeSet<String> evaluatorNames(BaselineFile baseline) {
        TreeSet<String> names = new TreeSet<>();
        for (BaselineItem item : baseline.items()) {
            for (EvaluatorEntry e : item.evaluators()) {
                names.add(e.name());
            }
        }
        return names;
    }

    private static TreeSet<String> candidateEvaluatorNames(List<RunResult> runs) {
        TreeSet<String> names = new TreeSet<>();
        for (RunResult run : runs) {
            for (ItemResult item : run.itemResults()) {
                for (EvalResult er : item.evalResults()) {
                    names.add(er.name());
                }
            }
        }
        return names;
    }

    /** First non-null candidate threshold per evaluator (consistent across a run for an evaluator). */
    private static Map<String, Double> candidateThresholds(List<RunResult> runs) {
        Map<String, Double> thresholds = new LinkedHashMap<>();
        for (RunResult run : runs) {
            for (ItemResult item : run.itemResults()) {
                for (EvalResult er : item.evalResults()) {
                    if (er.threshold() != null) {
                        thresholds.putIfAbsent(er.name(), er.threshold());
                    }
                }
            }
        }
        return thresholds;
    }

    private static boolean isDatasetItemKey(String key) {
        return key != null && !key.startsWith("item-");
    }

    private static double round6(double value) {
        return Math.round(value * PRECISION_SCALE) / PRECISION_SCALE;
    }
}
