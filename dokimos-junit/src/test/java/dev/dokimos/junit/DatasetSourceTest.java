package dev.dokimos.junit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.dokimos.core.*;
import dev.dokimos.core.internal.NoOpReporter;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;

class DatasetSourceTest {

    @DatasetReporter
    static final Reporter reporter = NoOpReporter.INSTANCE;

    private final Evaluator passingEvaluator = new Evaluator() {
        @Override
        public EvalResult evaluate(EvalTestCase testCase) {
            return EvalResult.success("mockEval", 1.0, "Looks good!");
        }

        @Override
        public String name() {
            return "mockEvaluator";
        }

        @Override
        public double threshold() {
            return 0.5;
        }
    };

    @ParameterizedTest
    @DatasetSource("classpath:datasets/sample.json")
    void shouldLoadFromClasspath(Example example) {
        assertThat(example.input()).isNotBlank();
        assertThat(example.expectedOutput()).isNotBlank();
    }

    @ParameterizedTest
    @DatasetSource(json = """
      {
        "examples": [
          {"input": "What is 2+2?", "expectedOutput": "4"},
          {"input": "What is 3*3?", "expectedOutput": "9"}
        ]
      }
      """)
    void shouldLoadFromInlineJson(Example example) {
        assertThat(example.input()).isNotBlank();
    }

    @ParameterizedTest
    @DatasetSource(json = """
      {
        "examples": [
          {"input": "Hello", "expectedOutput": "Hi"}
        ]
      }
      """)
    void shouldSupportEvaluators(Example example) {
        String actualOutput = "Hi, how can I help you today?";
        var testCase = example.toTestCase(actualOutput);

        Assertions.assertEval(testCase, List.of(passingEvaluator));
    }

    @ParameterizedTest
    @DatasetSource(json = """
      {
        "examples": [
          {"input": "Capital of France?", "expectedOutput": "Paris"},
          {"input": "Capital of Germany?", "expectedOutput": "Berlin"},
          {"input": "Capital of Italy?", "expectedOutput": "Rome"}
        ]
      }
      """)
    void shouldRunMultipleExamples(Example example) {
        // This will run 3 times, once for each example
        assertThat(example.input()).contains("Capital");
    }

    @ParameterizedTest
    @DatasetSource("classpath:datasets/sample.jsonl")
    void shouldLoadJsonlFromClasspath(Example example) {
        assertThat(example.input()).isNotBlank();
        assertThat(example.expectedOutput()).isNotBlank();
    }

    @ParameterizedTest
    @DatasetSource(jsonl = """
      {"input": "What is 2+2?", "expectedOutput": "4"}
      {"input": "What is 3*3?", "expectedOutput": "9"}
      """)
    void shouldLoadFromInlineJsonl(Example example) {
        assertThat(example.input()).isNotBlank();
    }

    @ParameterizedTest
    @DatasetSource(csv = """
      input,expectedOutput,category
      What is 2+2?,4,math
      Capital of France?,"Paris, France",geography
      """)
    void shouldLoadFromInlineCsv(Example example) {
        assertThat(example.input()).isNotBlank();
        assertThat(example.expectedOutput()).isNotBlank();
        assertThat(example.metadata()).isNotEmpty();
    }

    @DatasetSource
    private void withoutSource() {}

    @Test
    void shouldMentionCsvWhenNoSourceIsSpecified() throws NoSuchMethodException {
        DatasetArgumentsProvider provider = new DatasetArgumentsProvider();
        provider.accept(
                DatasetSourceTest.class.getDeclaredMethod("withoutSource").getAnnotation(DatasetSource.class));

        assertThatThrownBy(() -> provider.provideArguments(null).toList())
                .isInstanceOf(DatasetResolutionException.class)
                .hasMessageContaining("`csv()`");
    }
}
