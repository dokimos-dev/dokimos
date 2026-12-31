package dev.dokimos.server.dto.v1;

import java.util.UUID;

/**
 * Whole-run summary of a per-case run diff. Mirrors the headline numbers of the gate verdict but
 * is framed for a view rather than a CI branch: it always compares the two specific runs the user
 * picked. Counts are significance-gated by the core comparison engine.
 *
 * @param pairing           how items were paired: {@code dataset_item_id} or {@code positional}
 * @param baselineRunId     the baseline run being compared
 * @param candidateRunId    the candidate run being compared
 * @param baselinePassRate  baseline overall pass rate
 * @param candidatePassRate candidate overall pass rate
 * @param passRateDelta     candidate minus baseline pass rate over all items; added or removed items can
 *     give it the opposite sign of the change on the shared ones
 * @param significant       whether the pass-rate change on the shared items is statistically significant
 * @param passRateRegressed whether the pass rate of the shared items dropped significantly, by more than 0.001
 * @param passRateImproved  whether the pass rate of the shared items rose significantly, by more than 0.001
 * @param improvedCount     count of items significantly improved
 * @param regressedCount    count of items significantly regressed
 * @param unchangedCount    count of items with no significant change
 * @param addedCount        count of items present only in the candidate
 * @param removedCount      count of items present only in the baseline
 */
public record DiffSummary(
        String pairing,
        UUID baselineRunId,
        UUID candidateRunId,
        Double baselinePassRate,
        Double candidatePassRate,
        Double passRateDelta,
        boolean significant,
        boolean passRateRegressed,
        boolean passRateImproved,
        int improvedCount,
        int regressedCount,
        int unchangedCount,
        int addedCount,
        int removedCount) {}
