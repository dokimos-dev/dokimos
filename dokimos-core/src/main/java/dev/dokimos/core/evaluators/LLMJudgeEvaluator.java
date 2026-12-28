package dev.dokimos.core.evaluators;

import com.fasterxml.jackson.databind.JsonNode;
import dev.dokimos.core.BaseEvaluator;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.EvalTestCaseParam;
import dev.dokimos.core.JudgeLM;
import dev.dokimos.core.internal.Json;
import dev.dokimos.core.internal.LlmResponseUtils;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Evaluator that uses an LLM to evaluate outputs based on the specified
 * criteria.
 */
public class LLMJudgeEvaluator extends BaseEvaluator {
    private static final Logger LOGGER = LoggerFactory.getLogger(LLMJudgeEvaluator.class);
    private final String criteria;
    private final double minScore;
    private final double maxScore;
    private final JudgeLM judge;

    private LLMJudgeEvaluator(Builder builder) {
        super(builder.name, builder.threshold, builder.evaluationParams);
        this.criteria = builder.criteria;
        this.minScore = builder.minScore;
        this.maxScore = builder.maxScore;
        this.judge = builder.judge;
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    protected EvalResult runEvaluation(EvalTestCase testCase) {
        String prompt = buildPrompt(testCase);
        String response = judge.generate(prompt);
        return parseResponse(response);
    }

    private String buildPrompt(EvalTestCase testCase) {
        var sb = new StringBuilder();
        sb.append("Evaluate the following based on this criteria: ")
                .append(criteria)
                .append("\n\n");

        for (var param : evaluationParams) {
            switch (param) {
                case INPUT -> sb.append("Input: ").append(testCase.input()).append("\n");
                case ACTUAL_OUTPUT ->
                    sb.append("Actual Output: ")
                            .append(renderOutput(testCase.actualOutputs().get("output")))
                            .append("\n");
                case EXPECTED_OUTPUT ->
                    sb.append("Expected Output: ")
                            .append(renderOutput(testCase.expectedOutputs().get("output")))
                            .append("\n");
            }
        }

        sb.append("Provide a score between ")
                .append(minScore)
                .append(" and ")
                .append(maxScore)
                .append(", and a brief reasoning.");
        // TODO: Structured outputs?
        sb.append("Respond in JSON format: {\"score\": <number>, \"reason\": \"<explanation>\"}");
        return sb.toString();
    }

    /**
     * Renders a raw output value for inclusion in the judge prompt.
     *
     * <p>Strings and primitive/boxed-primitive values (numbers, booleans, characters) are rendered
     * verbatim via {@link String#valueOf(Object)}. Any other value (a POJO, {@link java.util.Map},
     * {@link java.util.List}, etc.) is rendered as pretty-printed JSON via
     * {@link Json#writePretty(Object)}, giving the judge a parseable view of the structured value.
     *
     * @param value the raw output value (may be {@code null})
     * @return the rendered representation; {@code "null"} when {@code value} is {@code null}
     */
    private static String renderOutput(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof String
                || value instanceof Number
                || value instanceof Boolean
                || value instanceof Character) {
            return String.valueOf(value);
        }
        return Json.writePretty(value);
    }

    private EvalResult parseResponse(String response) {
        try {
            JsonNode node = LlmResponseUtils.parseTree(response);
            double score = normalizeScore(readScore(node.get("score")));
            String reason = node.has("reason") ? node.get("reason").asText() : "No reason provided.";

            return EvalResult.builder()
                    .name(name)
                    .score(score)
                    .threshold(threshold)
                    .reason(reason)
                    .build();
        } catch (Exception e) {
            LOGGER.error("Error parsing LLM judge response: {}", response, e);
            return EvalResult.failure(name, 0.0, "Failed to parse LLM response: " + e.getMessage());
        }
    }

    private double readScore(JsonNode node) {
        if (node == null) {
            throw new IllegalArgumentException("Judge response has no score");
        }
        // asDouble() would turn null or "N/A" into 0, so accept only numbers and numeric strings.
        double score;
        if (node.isNumber()) {
            score = node.doubleValue();
        } else if (node.isTextual()) {
            score = Double.parseDouble(node.asText());
        } else {
            throw new IllegalArgumentException("Judge score must be a number, got " + node);
        }
        if (!Double.isFinite(score)) {
            throw new IllegalArgumentException("Judge score must be a finite number, got " + node);
        }
        // Custom ranges are clamped by normalizeScore; the default range has no clamp.
        if (minScore == 0.0 && maxScore == 1.0 && (score < 0.0 || score > 1.0)) {
            throw new IllegalArgumentException("Judge score must be between 0 and 1, got " + node);
        }
        return score;
    }

    private double normalizeScore(double raw) {
        // A default 0..1 range leaves scores untouched; a custom range maps onto [0,1].
        if (minScore == 0.0 && maxScore == 1.0) {
            return raw;
        }
        double normalized = (raw - minScore) / (maxScore - minScore);
        return Math.max(0.0, Math.min(1.0, normalized));
    }

    public static class Builder {
        private String name;
        private String criteria;
        private List<EvalTestCaseParam> evaluationParams = List.of();
        private double threshold = 0.5;
        private double minScore = 0.0;
        private double maxScore = 1.0;
        private JudgeLM judge;

        /**
         * Sets the evaluator name.
         *
         * @param name the evaluator name
         * @return this builder
         */
        public Builder name(String name) {
            this.name = name;
            return this;
        }

        /**
         * Sets the evaluation criteria.
         *
         * @param criteria the criteria description
         * @return this builder
         */
        public Builder criteria(String criteria) {
            this.criteria = criteria;
            return this;
        }

        /**
         * Sets which test case parameters to include in the prompt.
         *
         * @param params the parameters to evaluate
         * @return this builder
         */
        public Builder evaluationParams(List<EvalTestCaseParam> params) {
            this.evaluationParams = List.copyOf(params);
            return this;
        }

        /**
         * Sets the minimum score for success. It is always between 0 and 1, also with a custom
         * {@link #scoreRange}, because the score is mapped to that range before the comparison.
         *
         * @param threshold the threshold, from 0 to 1
         * @return this builder
         */
        public Builder threshold(double threshold) {
            this.threshold = threshold;
            return this;
        }

        /**
         * Sets the expected score range for the LLM response. The reported score is mapped from this range
         * to 0 to 1.
         *
         * @param min the minimum score value
         * @param max the maximum score value (must be greater than {@code min})
         * @return this builder
         * @throws IllegalArgumentException if {@code max} is not greater than {@code min}
         */
        public Builder scoreRange(double min, double max) {
            if (max <= min) {
                throw new IllegalArgumentException(
                        "scoreRange max (" + max + ") must be greater than min (" + min + ")");
            }
            this.minScore = min;
            this.maxScore = max;
            return this;
        }

        /**
         * Sets the model to use for the evaluation.
         *
         * @param judge the model
         * @return this builder
         */
        public Builder judge(JudgeLM judge) {
            this.judge = judge;
            return this;
        }

        /**
         * Builds the evaluator.
         *
         * @return a new LLM judge evaluator
         * @throws IllegalStateException if required fields are not set
         * @throws IllegalArgumentException if the threshold is not between 0 and 1
         */
        public LLMJudgeEvaluator build() {
            if (evaluationParams.isEmpty()) {
                throw new IllegalStateException("LLM Judge requires at least one evaluation param");
            }
            if (judge == null) throw new IllegalStateException("JudgeLM is required");
            if (!(threshold >= 0.0 && threshold <= 1.0)) {
                throw new IllegalArgumentException("threshold must be between 0 and 1, got " + threshold
                        + ". Scores are mapped to 0 to 1, also with a custom scoreRange.");
            }
            return new LLMJudgeEvaluator(this);
        }
    }
}
