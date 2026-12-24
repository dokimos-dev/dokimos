package dev.dokimos.core.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.Example;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.ItemError;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.RunResult;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Other tools read the exported JSON. If a test fails here, the format changed: a new field is fine, so add
 * it to the example file and the docs. Do not rename, remove or change the meaning of a field.
 */
class ExportedJsonFormatTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Example QUESTION = Example.of("What is the capital of France?", "Paris");

    @Test
    void oneRun() throws IOException {
        EvalResult exact = EvalResult.builder()
                .name("Exact Match")
                .score(1.0)
                .threshold(1.0)
                .reason("The outputs are equal.")
                .build();

        assertMatches(
                "experiment-result-one-run.json",
                result(new RunResult(0, List.of(new ItemResult(QUESTION, Map.of("output", "Paris"), List.of(exact))))));
    }

    @Test
    void severalRunsWithAnErrorInTheFirst() throws IOException {
        Map<String, Object> outputs = Map.of("output", "Paris", "context", List.of("Paris is the capital."));
        ItemError error = new ItemError("Hallucination", "java.net.SocketTimeoutException", "Read timed out");

        assertMatches(
                "experiment-result-several-runs.json",
                result(
                        new RunResult(
                                0, List.of(new ItemResult(QUESTION, outputs, List.of(exact()), null, List.of(error)))),
                        new RunResult(
                                1, List.of(new ItemResult(QUESTION, outputs, List.of(exact(), hallucination(0.1))))),
                        new RunResult(
                                2, List.of(new ItemResult(QUESTION, outputs, List.of(exact(), hallucination(0.3)))))));
    }

    private static EvalResult exact() {
        return EvalResult.success("Exact Match", 1.0, "The outputs are equal.");
    }

    private static EvalResult hallucination(double score) {
        return EvalResult.builder()
                .name("Hallucination")
                .score(score)
                .threshold(0.5)
                .reason("Most statements are supported.")
                .lowerIsBetter(true)
                .build();
    }

    private static ExperimentResult result(RunResult... runs) {
        return new ExperimentResult("Capitals", "Geography questions", Map.of("model", "gpt-5.4-mini"), List.of(runs));
    }

    private static void assertMatches(String file, ExperimentResult result) throws IOException {
        ObjectNode actual = (ObjectNode) MAPPER.readTree(result.toJson());
        assertThat(actual.get("timestamp").asText()).matches("\\d{4}-\\d{2}-\\d{2}T.*Z");
        actual.put("timestamp", "2026-01-02T14:30:00Z");

        try (InputStream expected = ExportedJsonFormatTest.class.getResourceAsStream("/export/" + file)) {
            JsonNode example = MAPPER.readTree(expected);
            assertThat(actual).withFailMessage(actual::toPrettyString).isEqualTo(example);
        }
    }
}
