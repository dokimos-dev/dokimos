package dev.dokimos.core;

import static org.assertj.core.api.Assertions.*;

import dev.dokimos.core.evaluators.EvaluationException;
import dev.dokimos.core.evaluators.NumericMatchEvaluator;
import java.util.List;
import org.junit.jupiter.api.Test;

class NumericMatchEvaluatorTest {

    private static EvalTestCase testCase(String actual, String expected) {
        return EvalTestCase.builder()
                .actualOutput(actual)
                .expectedOutput(expected)
                .build();
    }

    @Test
    void shouldMatchEqualNumbersByValue() {
        var evaluator = NumericMatchEvaluator.builder().build();

        var result = evaluator.evaluate(testCase("5.0", "5"));

        assertThat(result.score()).isEqualTo(1.0);
        assertThat(result.success()).isTrue();
    }

    @Test
    void shouldRequireExactValueByDefault() {
        var evaluator = NumericMatchEvaluator.builder().build();

        var result = evaluator.evaluate(testCase("9.99", "10.0"));

        assertThat(result.score()).isEqualTo(0.0);
        assertThat(result.success()).isFalse();
        assertThat(result.reason()).contains("9.99").contains("10.0");
    }

    @Test
    void shouldMatchWithinAbsoluteTolerance() {
        var evaluator = NumericMatchEvaluator.builder().absoluteTolerance(0.05).build();

        assertThat(evaluator.evaluate(testCase("9.99", "10.0")).score()).isEqualTo(1.0);
        assertThat(evaluator.evaluate(testCase("10.05", "10.0")).score()).isEqualTo(1.0);
        assertThat(evaluator.evaluate(testCase("10.06", "10.0")).score()).isEqualTo(0.0);
    }

    @Test
    void shouldMatchWithinRelativeTolerance() {
        var evaluator = NumericMatchEvaluator.builder().relativeTolerance(0.01).build();

        // One percent of 1000 is 10.
        assertThat(evaluator.evaluate(testCase("1009", "1000")).score()).isEqualTo(1.0);
        assertThat(evaluator.evaluate(testCase("1011", "1000")).score()).isEqualTo(0.0);
        // The same absolute difference is too much for a small expected value.
        assertThat(evaluator.evaluate(testCase("19", "10")).score()).isEqualTo(0.0);
    }

    @Test
    void shouldUseTheLargerOfTheTwoTolerances() {
        var evaluator = NumericMatchEvaluator.builder()
                .absoluteTolerance(0.5)
                .relativeTolerance(0.01)
                .build();

        // Relative tolerance allows 10 here, more than the absolute 0.5.
        assertThat(evaluator.evaluate(testCase("1009", "1000")).score()).isEqualTo(1.0);
        // Absolute tolerance allows 0.5 here, more than one percent of 10.
        assertThat(evaluator.evaluate(testCase("10.4", "10")).score()).isEqualTo(1.0);
        assertThat(evaluator.evaluate(testCase("10.6", "10")).score()).isEqualTo(0.0);
    }

    @Test
    void shouldFallBackToAbsoluteToleranceWhenExpectedIsZero() {
        var evaluator = NumericMatchEvaluator.builder()
                .absoluteTolerance(0.1)
                .relativeTolerance(0.5)
                .build();

        assertThat(evaluator.evaluate(testCase("0.05", "0")).score()).isEqualTo(1.0);
        assertThat(evaluator.evaluate(testCase("0.2", "0")).score()).isEqualTo(0.0);
    }

    @Test
    void shouldParseWhitespaceAndScientificNotation() {
        var evaluator = NumericMatchEvaluator.builder().build();

        assertThat(evaluator.evaluate(testCase(" 1e3 ", "1000")).score()).isEqualTo(1.0);
        assertThat(evaluator.evaluate(testCase("-2.50", "-2.5")).score()).isEqualTo(1.0);
    }

    @Test
    void shouldScoreZeroWhenTheActualOutputIsNotANumber() {
        var evaluator = NumericMatchEvaluator.builder().absoluteTolerance(1.0).build();

        var actualNotNumeric = evaluator.evaluate(testCase("about ten", "10"));
        assertThat(actualNotNumeric.score()).isEqualTo(0.0);
        assertThat(actualNotNumeric.reason()).contains("actual output is not a number");

        var longText = evaluator.evaluate(testCase("x".repeat(100_000), "10"));
        assertThat(longText.reason()).hasSizeLessThan(400);

        var command = evaluator.evaluate(testCase("\n::error::fake\n##[error]10 dollars", "10"));
        assertThat(command.reason()).doesNotContain("\n", "##");
    }

    @Test
    void shouldThrowWhenTheExpectedOutputIsNotANumber() {
        var evaluator = NumericMatchEvaluator.builder().build();

        for (String wrong : List.of("ten", "$10", "1,000", "", "1e1000000000")) {
            assertThatThrownBy(() -> evaluator.evaluate(testCase("10", wrong)))
                    .isInstanceOf(EvaluationException.class)
                    .hasMessageContaining("expected output is not a number");
        }
    }

    @Test
    void shouldScoreZeroForNumbersOfExtremeSize() {
        var evaluator = NumericMatchEvaluator.builder().relativeTolerance(0.01).build();

        for (String extreme : List.of("1e1000000000", "-1e-1000000000", "9".repeat(1001))) {
            var result = evaluator.evaluate(testCase(extreme, "0"));

            assertThat(result.score()).isEqualTo(0.0);
            assertThat(result.reason()).contains("too large or too precise");
        }
        assertThat(evaluator.evaluate(testCase("1e300", "1e300")).score()).isEqualTo(1.0);
    }

    @Test
    void shouldRejectNegativeOrNonFiniteTolerances() {
        assertThatThrownBy(() ->
                        NumericMatchEvaluator.builder().absoluteTolerance(-0.1).build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("absoluteTolerance");
        assertThatThrownBy(() -> NumericMatchEvaluator.builder()
                        .relativeTolerance(Double.NaN)
                        .build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("relativeTolerance");
    }
}
