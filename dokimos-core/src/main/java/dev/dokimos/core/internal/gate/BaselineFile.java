package dev.dokimos.core.internal.gate;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * The committed regression-gate baseline.
 *
 * <p>Version 1 holds one score per item and evaluator. Version 2 also holds the scores of the single
 * runs, which show how much an item varies without any change. A result with one run is still written
 * as version 1.
 *
 * <p>This is a <em>stable projection</em> of a run, not a serialized {@code RunResult}. It excludes
 * the model's actual outputs, each evaluator's prose reason, and call metrics — the comparison
 * engine reads none of them — which keeps git diffs
 * small. Scores that vary from run to run still change the file each time it is written. It carries exactly what the comparison needs: a stable item key plus per-evaluator
 * score and verdict.
 *
 * <p>Determinism contract (enforced by {@link BaselineStore}): scores are rounded to 6 decimals
 * (matching the engine), evaluators are a list sorted by name, and items are sorted by key, so two
 * writes of the same run are byte-identical.
 *
 * @param formatVersion the format version; readers reject a version newer than they support
 * @param experiment the experiment name
 * @param dataset dataset summary (advisory)
 * @param pairing {@code "positional"} or {@code "dataset_item_id"}
 * @param runsPerItem the number of runs this file holds per item (version 1: always 1)
 * @param items the per-item projections, sorted by key
 * @param provenance build/judge context, kept separate and excluded from the byte-stability guarantee
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BaselineFile(
        int formatVersion,
        String experiment,
        DatasetInfo dataset,
        String pairing,
        int runsPerItem,
        List<BaselineItem> items,
        Provenance provenance) {

    /** The current supported format version. */
    public static final int CURRENT_VERSION = 2;

    /**
     * Dataset summary metadata (advisory; never used for pairing).
     *
     * @param name the dataset name, or null if unknown
     * @param itemCount the number of items in the baseline
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DatasetInfo(String name, int itemCount) {}

    /**
     * One item's projection.
     *
     * @param key the engine pairing key: {@code "item-<index>"} (positional) or a {@code datasetItemId}
     * @param input a truncated human anchor for readable diffs; advisory, never paired on
     * @param evaluators the per-evaluator entries, sorted by name
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record BaselineItem(String key, String input, List<EvaluatorEntry> evaluators) {}

    /**
     * One evaluator's recorded outcome for an item.
     *
     * @param name the evaluator name
     * @param score the mean score over all runs, rounded to 6 decimals
     * @param threshold the evaluator threshold; <em>advisory</em> — the verdict uses {@code pass},
     *     never a recomputed threshold comparison. May be null.
     * @param pass the recorded pass/fail verdict of the majority of the runs
     * @param scores the score of each run, or null in version 1
     * @param passes the pass/fail verdict of each run, or null in version 1
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EvaluatorEntry(
            String name, double score, Double threshold, boolean pass, List<Double> scores, List<Boolean> passes) {

        public EvaluatorEntry {
            scores = scores != null ? List.copyOf(scores) : null;
            passes = passes != null ? List.copyOf(passes) : null;
        }

        /**
         * Creates an entry for a single run.
         *
         * @param name the evaluator name
         * @param score the score
         * @param threshold the evaluator threshold, may be null
         * @param pass the recorded pass/fail verdict
         */
        public EvaluatorEntry(String name, double score, Double threshold, boolean pass) {
            this(name, score, threshold, pass, null, null);
        }

        /** Returns the score of each run, or the only score in version 1. */
        List<Double> runScores() {
            return scores != null ? scores : List.of(score);
        }
    }

    /**
     * Build/judge context, kept separate from the measured signal and excluded from the byte-stability
     * guarantee. It carries no {@code createdAt}; git already records when the file changed.
     *
     * @param dokimosVersion the Dokimos version that wrote the file, or null in dev builds
     * @param judge the judge provenance, or null
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Provenance(String dokimosVersion, JudgeInfo judge) {}

    /**
     * Judge provenance (advisory).
     *
     * @param model the judge model id (pin a dated snapshot, never a floating alias)
     * @param temperature the judge temperature, or null
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record JudgeInfo(String model, Double temperature) {}
}
