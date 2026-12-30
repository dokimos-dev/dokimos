package dev.dokimos.core.internal.gate;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.dokimos.core.internal.Json;
import java.util.List;
import java.util.Locale;

/**
 * The result of a regression-gate comparison: the overall {@code status}, the pass-rate move, the
 * regressed evaluators and cases, and any coverage-loss or threshold-drift {@code warnings}.
 *
 * <p>{@link #toJson()} writes the verdict in the shape the CI report action consumes (one verdict
 * file per baseline under {@code target/dokimos}); {@link #toMarkdown()} renders the same content as
 * a CI-agnostic comment. The JSON field names are a stable contract for that renderer: the per-case
 * key serializes under {@code index}, and {@code candidatePassRate} is always present as a number.
 *
 * <p>Thresholds are advisory: the verdict uses each side's recorded pass/fail, never a recomputed
 * threshold comparison. A threshold change between baseline and candidate produces a warning, not a
 * gate failure.
 *
 * @param status one of {@code PASS}, {@code FAIL}, {@code ERROR}, {@code INCONCLUSIVE}, {@code
 *     NO_BASELINE}. {@code ERROR} means that items crashed and the other items show no regression.
 *     {@code INCONCLUSIVE} means that a score got worse, but there are too few items to tell whether the
 *     drop is real
 * @param passed true when the gate allows the build to proceed ({@code PASS}, {@code NO_BASELINE}, and
 *     {@code INCONCLUSIVE} unless the configuration makes it fail)
 * @param pairing {@code positional}, {@code dataset_item_id}, or {@code none} (NO_BASELINE)
 * @param baselinePassRate baseline overall pass rate, or null when NO_BASELINE or when no item of the
 *     baseline is in the candidate
 * @param candidatePassRate candidate overall pass rate (always a number)
 * @param passRateDelta candidate minus baseline pass rate, or null when NO_BASELINE or when no item of
 *     the baseline is in the candidate
 * @param significant whether the pass-rate change is statistically significant
 * @param improvedCount items significantly improved
 * @param regressedCount the regressed-case count shown in the comment: the larger of the engine's
 *     significance-gated count and the deduped union of guard-1 and guard-2 cases, so a guard-2-only
 *     break never renders as "0 regressed cases" above a populated list
 * @param totalRegressedCases the deduped union total of regressed cases before the display cap, used
 *     by {@link #toMarkdown()} as the truncation denominator so it is exact even for a guard-2-only break
 * @param unchangedCount items with no significant change
 * @param addedCount items present only in the candidate
 * @param removedCount items present only in the baseline
 * @param regressedEvaluators evaluators flagged as significant regressions
 * @param cases regressed items shown in the comment (capped at 50)
 * @param casesTruncated true when the deduped case total exceeded the cap
 * @param comparedPass true when a real comparison ran (false for NO_BASELINE, for ERROR when no item
 *     could be compared, and when no item of the baseline is in the candidate)
 * @param warnings coverage-loss and threshold-drift notices
 * @param erroredCount items left out of the comparison because the task or an evaluator threw
 * @param erroredItems the errored items (capped at 50)
 * @param unconfirmedCases items that scored worse, but not when the gate ran them again, with
 *     the drops of the first run. They do not count as regressed
 * @param inconclusiveDrops the drops behind an {@code INCONCLUSIVE} status
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record GateVerdict(
        String status,
        boolean passed,
        String pairing,
        Double baselinePassRate,
        double candidatePassRate,
        Double passRateDelta,
        boolean significant,
        int improvedCount,
        int regressedCount,
        int totalRegressedCases,
        int unchangedCount,
        int addedCount,
        int removedCount,
        List<RegressedEvaluator> regressedEvaluators,
        List<RegressedCase> cases,
        boolean casesTruncated,
        boolean comparedPass,
        List<String> warnings,
        int erroredCount,
        List<ErroredItem> erroredItems,
        List<RegressedCase> unconfirmedCases,
        List<InconclusiveDrop> inconclusiveDrops) {

    public GateVerdict {
        regressedEvaluators = regressedEvaluators != null ? List.copyOf(regressedEvaluators) : List.of();
        cases = cases != null ? List.copyOf(cases) : List.of();
        warnings = warnings != null ? List.copyOf(warnings) : List.of();
        erroredItems = erroredItems != null ? List.copyOf(erroredItems) : List.of();
        unconfirmedCases = unconfirmedCases != null ? List.copyOf(unconfirmedCases) : List.of();
        inconclusiveDrops = inconclusiveDrops != null ? List.copyOf(inconclusiveDrops) : List.of();
    }

    /**
     * Creates a verdict without errored items, unconfirmed cases and inconclusive drops. The parameters are those of the record.
     */
    public GateVerdict(
            String status,
            boolean passed,
            String pairing,
            Double baselinePassRate,
            double candidatePassRate,
            Double passRateDelta,
            boolean significant,
            int improvedCount,
            int regressedCount,
            int totalRegressedCases,
            int unchangedCount,
            int addedCount,
            int removedCount,
            List<RegressedEvaluator> regressedEvaluators,
            List<RegressedCase> cases,
            boolean casesTruncated,
            boolean comparedPass,
            List<String> warnings) {
        this(
                status,
                passed,
                pairing,
                baselinePassRate,
                candidatePassRate,
                passRateDelta,
                significant,
                improvedCount,
                regressedCount,
                totalRegressedCases,
                unchangedCount,
                addedCount,
                removedCount,
                regressedEvaluators,
                cases,
                casesTruncated,
                comparedPass,
                warnings,
                0,
                List.of(),
                List.of(),
                List.of());
    }

    /**
     * A drop of an evaluator's mean score that the compared items can neither confirm nor rule out.
     *
     * @param evaluator the evaluator name
     * @param baselineMean mean score on the baseline side
     * @param candidateMean mean score on the candidate side
     * @param comparedItems the number of items both sides have a score for
     * @param itemsNeeded a rough minimum of items to show a change of this size. More items make it more
     *     likely that the gate sees it
     */
    public record InconclusiveDrop(
            String evaluator, double baselineMean, double candidateMean, int comparedItems, int itemsNeeded) {}

    /**
     * An item left out of the comparison because the task or an evaluator threw. It names the exception
     * type but not its message, because verdicts are posted as pull request comments and a message can
     * contain request details such as an API key in a URL.
     *
     * @param datasetItemId the dataset item id, or null for positionally paired items
     * @param index the comparison key (dataset item id or {@code "item-<index>"})
     * @param source {@code "task"}, or the name of the evaluator that threw
     * @param errorType the class name of the exception
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ErroredItem(String datasetItemId, String index, String source, String errorType) {}

    /**
     * A single evaluator's significant regression between baseline and candidate.
     *
     * @param evaluator the evaluator name
     * @param baselineMean mean score on the baseline side, or null when absent there
     * @param candidateMean mean score on the candidate side, or null when absent there
     * @param delta candidateMean minus baselineMean
     * @param pValue the significance-test p-value
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RegressedEvaluator(
            String evaluator, Double baselineMean, Double candidateMean, double delta, double pValue) {}

    /**
     * A single regressed item, identified by its dataset item id when paired by id or by its
     * positional index otherwise. The comparison key serializes under {@code index}; {@code
     * datasetItemId} is set only when the key is a dataset id.
     *
     * @param datasetItemId the dataset item id, or null for positionally paired items
     * @param index the comparison key (dataset item id or {@code "item-<index>"})
     * @param evaluatorDrops the per-evaluator score drops on this item
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RegressedCase(
            String datasetItemId, @JsonProperty("index") String index, List<EvaluatorDrop> evaluatorDrops) {

        public RegressedCase {
            evaluatorDrops = evaluatorDrops != null ? List.copyOf(evaluatorDrops) : List.of();
        }
    }

    /**
     * A per-item evaluator score drop.
     *
     * @param evaluator the evaluator name
     * @param baselineMean baseline mean on this item, or null when absent
     * @param candidateMean candidate mean on this item, or null when absent
     * @param delta candidateMean minus baselineMean
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record EvaluatorDrop(String evaluator, Double baselineMean, Double candidateMean, double delta) {}

    /**
     * The verdict when no baseline exists yet: nothing to regress against, so the gate passes. The
     * candidate pass rate is still reported (the renderer always renders it).
     *
     * @param candidatePassRate the candidate overall pass rate (pass {@code ExperimentResult.passRate()})
     * @return a NO_BASELINE verdict
     */
    public static GateVerdict noBaseline(double candidatePassRate) {
        return new GateVerdict(
                "NO_BASELINE",
                true,
                "none",
                null,
                candidatePassRate,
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
                List.of());
    }

    /**
     * Serializes to compact JSON, the shape the CI report action consumes.
     *
     * @return the verdict as a single-line JSON document
     */
    public String toJson() {
        return Json.writeCompact(this);
    }

    /**
     * Renders the verdict as CI-agnostic Markdown so any runner (GitLab, Jenkins, local) can post the
     * same comment. A FAIL with no per-item case (a broad significance failure) renders an explicit
     * aggregate-regression line rather than an empty section, and any {@code warnings} are appended.
     *
     * @return the Markdown summary
     */
    public String toMarkdown() {
        StringBuilder sb = new StringBuilder();
        sb.append("<!-- dokimos-eval-gate -->\n");
        sb.append("## ").append(header()).append("\n\n");
        if ("NO_BASELINE".equals(status)) {
            sb.append("No comparable baseline was found, so there is nothing to regress against.\n\n");
        }
        if ("ERROR".equals(status)) {
            sb.append("Some items crashed, so the gate cannot tell whether quality changed. ")
                    .append(
                            comparedPass
                                    ? "The other items show no regression.\n\n"
                                    : "No item could be compared.\n\n");
        }
        if ("INCONCLUSIVE".equals(status)) {
            sb.append("A score got worse, but there are too few items to tell whether the change is real.\n\n");
            for (InconclusiveDrop d : inconclusiveDrops) {
                sb.append("- ").append(describe(d)).append('\n');
            }
            sb.append('\n');
        }
        boolean nothingCompared = "ERROR".equals(status) && !comparedPass;

        sb.append("| metric | value |\n");
        sb.append("| --- | --- |\n");
        sb.append("| pass rate | ")
                .append(pctOrNa(baselinePassRate))
                .append(" → ")
                .append(nothingCompared ? "n/a" : pct(candidatePassRate))
                .append(" (")
                .append(deltaText())
                .append(") |\n");
        sb.append("| significant | ").append(significant).append(" |\n");
        sb.append("| regressed cases | ").append(regressedCount).append(" |\n");
        sb.append("| improved cases | ").append(improvedCount).append(" |\n");
        sb.append("| added / removed | ")
                .append(addedCount)
                .append(" / ")
                .append(removedCount)
                .append(" |\n");
        if (erroredCount > 0) {
            sb.append("| errored items | ").append(erroredCount).append(" |\n");
        }
        sb.append("| pairing | ").append(pairing).append(" |\n\n");

        if (!erroredItems.isEmpty()) {
            sb.append("### Errored items\n\n");
            for (ErroredItem e : erroredItems) {
                sb.append("- ")
                        .append(e.datasetItemId() != null ? "item " + e.datasetItemId() : "row " + e.index())
                        .append(": ")
                        .append(e.source())
                        .append(" (")
                        .append(e.errorType())
                        .append(")\n");
            }
            if (erroredCount > erroredItems.size()) {
                sb.append("\n_Showing ")
                        .append(erroredItems.size())
                        .append(" of ")
                        .append(erroredCount)
                        .append(" errored items._\n");
            }
            sb.append('\n');
        }

        if (!regressedEvaluators.isEmpty()) {
            sb.append("### Regressed evaluators\n\n");
            sb.append("| evaluator | baseline | candidate | delta | p |\n");
            sb.append("| --- | --- | --- | --- | --- |\n");
            for (RegressedEvaluator e : regressedEvaluators) {
                sb.append("| ")
                        .append(e.evaluator())
                        .append(" | ")
                        .append(meanOrNa(e.baselineMean()))
                        .append(" | ")
                        .append(meanOrNa(e.candidateMean()))
                        .append(" | ")
                        .append(num(e.delta()))
                        .append(" | ")
                        .append(num(e.pValue()))
                        .append(" |\n");
            }
            sb.append('\n');
        }

        if (!cases.isEmpty()) {
            sb.append("### Regressed cases\n\n");
            for (RegressedCase c : cases) {
                sb.append("- ")
                        .append(caseLabel(c))
                        .append(": ")
                        .append(dropList(c))
                        .append('\n');
            }
            if (casesTruncated) {
                // The denominator is the deduped union total, not regressedCount — guard 2 contributes
                // cases the engine's significance-gated count never sees.
                sb.append("\n_Showing ")
                        .append(cases.size())
                        .append(" of ")
                        .append(totalRegressedCases)
                        .append(" regressed cases._\n");
            }
            sb.append('\n');
        } else if ("FAIL".equals(status) && (!regressedEvaluators.isEmpty() || significant)) {
            // A red gate with no per-item case but a broad-significance trigger: explain the aggregate
            // regression rather than render an empty cases section that reads as a renderer bug. A
            // FAIL with neither a regressed evaluator nor a significant pass-rate drop is a
            // coverage-loss fail (removed evaluator/item); its reason is in the Warnings section, so
            // do not fabricate a pass-rate line that did not happen.
            sb.append("### Regression\n\n").append(aggregateLine()).append("\n\n");
        }

        if (!unconfirmedCases.isEmpty()) {
            sb.append("### Not confirmed\n\n");
            sb.append("These items scored worse, but not when the gate ran them again.\n\n");
            for (RegressedCase c : unconfirmedCases) {
                sb.append("- ")
                        .append(caseLabel(c))
                        .append(": ")
                        .append(dropList(c))
                        .append('\n');
            }
            sb.append('\n');
        }

        if (!warnings.isEmpty()) {
            sb.append("### Warnings\n\n");
            for (String w : warnings) {
                sb.append("- ").append(w).append('\n');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private String header() {
        return switch (status) {
            case "PASS" -> "Eval gate passed";
            case "FAIL" -> "Eval gate failed";
            case "ERROR" -> "Eval gate error";
            case "INCONCLUSIVE" -> "Eval gate inconclusive";
            case "NO_BASELINE" -> "Eval gate: no baseline";
            default -> "Eval gate: " + status;
        };
    }

    static String describe(InconclusiveDrop d) {
        return d.evaluator() + " " + num(d.baselineMean()) + "→" + num(d.candidateMean()) + " on "
                + d.comparedItems() + " item(s). It takes at least about " + d.itemsNeeded()
                + " items to show a change of this size.";
    }

    private String aggregateLine() {
        if (!regressedEvaluators.isEmpty()) {
            StringBuilder sb = new StringBuilder("Broad regression: ");
            for (int i = 0; i < regressedEvaluators.size(); i++) {
                RegressedEvaluator e = regressedEvaluators.get(i);
                if (i > 0) {
                    sb.append("; ");
                }
                sb.append("mean ")
                        .append(e.evaluator())
                        .append(" got worse by ")
                        .append(pct(Math.abs(e.delta())))
                        .append(" pts (p=")
                        .append(num(e.pValue()))
                        .append(')');
            }
            return sb.toString();
        }
        // The pass rates cover all items, so their difference is the drop on the shared items only if no
        // item was added or removed.
        String drop =
                passRateDelta != null && addedCount + removedCount == 0 ? " " + pctRound(-passRateDelta) + " pts" : "";
        String p = significant ? "<alpha" : "n/a";
        return "Broad pass-rate regression: pass rate dropped" + drop + " across the shared items (p=" + p + ").";
    }

    private static String caseLabel(RegressedCase c) {
        return c.datasetItemId() != null ? "item " + c.datasetItemId() : "row " + c.index();
    }

    private static String dropList(RegressedCase c) {
        StringBuilder sb = new StringBuilder();
        List<EvaluatorDrop> drops = c.evaluatorDrops();
        for (int i = 0; i < drops.size(); i++) {
            EvaluatorDrop d = drops.get(i);
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(d.evaluator())
                    .append(' ')
                    .append(meanOrNa(d.baselineMean()))
                    .append("→")
                    .append(meanOrNa(d.candidateMean()));
        }
        return sb.toString();
    }

    private String deltaText() {
        return passRateDelta != null ? pctRound(passRateDelta) + " pts" : "n/a";
    }

    private static String pctOrNa(Double rate) {
        return rate != null ? pct(rate) : "n/a";
    }

    private static String pct(double rate) {
        return pctRound(rate) + "%";
    }

    private static long pctRound(double rate) {
        return Math.round(rate * 100.0);
    }

    private static String meanOrNa(Double mean) {
        return mean != null ? num(mean) : "n/a";
    }

    /**
     * Formats a score, delta, or p-value for the comment: fixed decimals (no scientific notation),
     * trailing zeros stripped so a clean {@code 1.0→0.0} drop reads that way rather than {@code
     * 1.000→0.000}.
     */
    private static String num(double value) {
        if (value == 0.0) {
            return "0";
        }
        String s = String.format(Locale.ROOT, "%.6f", value);
        s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s;
    }
}
