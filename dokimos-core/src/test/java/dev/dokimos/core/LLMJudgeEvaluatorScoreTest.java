package dev.dokimos.core;

import static org.assertj.core.api.Assertions.*;

import dev.dokimos.core.evaluators.LLMJudgeEvaluator;
import java.util.List;
import org.junit.jupiter.api.Test;

class LLMJudgeEvaluatorScoreTest {

    @Test
    void shouldFailWhenScoreIsNull() {
        assertRejected("null");
    }

    @Test
    void shouldFailWhenScoreIsNotANumber() {
        assertRejected("\"N/A\"");
    }

    @Test
    void shouldFailWhenScoreIsOutsideDefaultRange() {
        assertRejected("8");
    }

    private static void assertRejected(String score) {
        var evaluator = LLMJudgeEvaluator.builder()
                .name("score")
                .criteria("Check correctness")
                .evaluationParams(List.of(EvalTestCaseParam.ACTUAL_OUTPUT))
                .judge(prompt -> "{\"score\": " + score + ", \"reason\": \"r\"}")
                .build();

        var result = evaluator.evaluate(
                EvalTestCase.builder().input("q").actualOutput("a").build());

        assertThat(result.success()).isFalse();
        assertThat(result.reason()).contains("Failed to parse", score);
    }
}
