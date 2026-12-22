package dev.dokimos.core;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The outcome of executing a single example: the example itself, the actual outputs the task
 * produced, the evaluator results, and optional metrics describing the underlying LLM call.
 *
 * @param example the example that was executed
 * @param actualOutputs the outputs the task produced, never null (empty map if absent)
 * @param evalResults the evaluator results, never null (empty list if absent)
 * @param metrics optional metrics for the underlying LLM call, or null if not measured
 * @param errors what stopped the task or an evaluator, never null (empty list if nothing did). The
 *     scores of the evaluators that did finish are still in {@code evalResults}
 */
public record ItemResult(
        Example example,
        Map<String, Object> actualOutputs,
        List<EvalResult> evalResults,
        CallMetrics metrics,
        List<ItemError> errors) {
    public ItemResult {
        // Tolerate null values in the task outputs (Map.copyOf rejects them).
        actualOutputs = actualOutputs != null ? Collections.unmodifiableMap(new HashMap<>(actualOutputs)) : Map.of();
        evalResults = evalResults != null ? List.copyOf(evalResults) : List.of();
        errors = errors != null ? List.copyOf(errors) : List.of();
    }

    /**
     * Creates a result without errors.
     *
     * @param example the example that was executed
     * @param actualOutputs the outputs the task produced
     * @param evalResults the evaluator results
     * @param metrics optional metrics for the underlying LLM call, or null if not measured
     */
    public ItemResult(
            Example example, Map<String, Object> actualOutputs, List<EvalResult> evalResults, CallMetrics metrics) {
        this(example, actualOutputs, evalResults, metrics, List.of());
    }

    /**
     * Creates a result without call metrics.
     *
     * @param example the example that was executed
     * @param actualOutputs the outputs the task produced
     * @param evalResults the evaluator results
     */
    public ItemResult(Example example, Map<String, Object> actualOutputs, List<EvalResult> evalResults) {
        this(example, actualOutputs, evalResults, null);
    }

    /**
     * Returns whether the task or an evaluator threw, so the result is incomplete.
     *
     * @return true if there is at least one error
     */
    public boolean errored() {
        return !errors.isEmpty();
    }

    /**
     * Returns whether every evaluator passed. An item without scores or with errors does not pass.
     *
     * @return true if the item passed
     */
    public boolean success() {
        return !errored() && !evalResults.isEmpty() && evalResults.stream().allMatch(EvalResult::success);
    }

    public EvalTestCase toTestCase() {
        return example.toTestCase(actualOutputs);
    }
}
