package dev.dokimos.langfuse;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.dokimos.core.CallMetrics;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.Example;
import dev.dokimos.core.ItemError;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.RunHandle;
import dev.dokimos.core.RunStatus;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Writes two small experiments to the Langfuse project of the {@code LANGFUSE_*} variables and reads them back. */
@Tag("integration")
@EnabledIfEnvironmentVariable(named = "LANGFUSE_BASE_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "LANGFUSE_PUBLIC_KEY", matches = ".+")
@EnabledIfEnvironmentVariable(named = "LANGFUSE_SECRET_KEY", matches = ".+")
class LangfuseReporterIT {

    private static final String WINDOW =
            "&fromStartTime=" + Instant.now().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);

    @Test
    void shouldShowTheExperimentInLangfuse() throws Exception {
        ItemResult passed = new ItemResult(
                Example.of("What is 2+2?", "4"),
                Map.of("output", "4 \u0000 é"),
                List.of(
                        new EvalResult("Judge", 0.8, 0.5, true, "Correct", Map.of("votes", 3)),
                        EvalResult.success("Judge", 1.0, "Correct")),
                new CallMetrics(11, 7, 0.0042, 1500L));
        ItemResult errored = new ItemResult(
                Example.of("fail", "x"),
                Map.of(),
                List.of(),
                null,
                List.of(ItemError.ofTask(new IllegalStateException("boom"))));

        RunHandle first;
        RunHandle second;
        try (LangfuseReporter reporter = LangfuseReporter.fromEnvironment()) {
            first = reporter.startRun("dokimos-it", Map.of("model", "m1"));
            reporter.reportItem(first, passed);
            reporter.reportItem(first, errored);
            reporter.completeRun(first, RunStatus.FAILED);
            second = reporter.startRun("dokimos-it", Map.of("model", "m2"));
            IntStream.range(0, 120)
                    .mapToObj(i -> i == 0 ? passed : new ItemResult(Example.of("q" + i, "a"), Map.of(), List.of()))
                    .forEach(item -> reporter.reportItem(second, item));
            reporter.completeRun(second, RunStatus.SUCCESS);
            reporter.flush();
            assertThat(reporter.getUndeliveredItemCount()).isZero();
        }

        Map<String, JsonNode> items = new HashMap<>();
        // The scores arrive a little later than the items.
        JsonNode data = waitFor(
                "/api/public/experiment-items?fields=core,io,experimentMetadata,scores&experimentId=" + first.runId(),
                node -> node.size() == 2 && node.findValues("dataType").size() == 3);
        data.forEach(item -> items.put(item.path("input").asText(), item));

        JsonNode item = items.get("What is 2+2?");
        assertThat(item.path("experimentName").asText()).startsWith("dokimos-it - ");
        assertThat(item.path("output").asText()).isEqualTo("4 \u0000 é");
        assertThat(item.path("expectedOutput").asText()).isEqualTo("4");
        assertThat(item.at("/experimentMetadata/model").asText()).isEqualTo("m1");
        assertThat(Instant.parse(item.path("startTime").asText()).plusMillis(1500))
                .isEqualTo(Instant.parse(item.path("endTime").asText()));
        Map<String, String> scores = new HashMap<>();
        item.path("scores")
                .forEach(score -> scores.put(
                        score.path("name").asText(), score.path("value").asText()));
        assertThat(scores)
                .containsOnly(Map.entry("Judge", "0.8"), Map.entry("Judge (2)", "1"), Map.entry("passed", "true"));
        assertThat(items.get("fail").path("level").asText()).isEqualTo("ERROR");
        assertThat(items.get("fail").path("scores")).isEmpty();

        JsonNode experiment = waitFor(
                        "/api/public/experiments?fields=core,scores&id=" + first.runId(),
                        node -> node.size() == 1 && node.at("/0/scores").size() == 1)
                .get(0);
        assertThat(experiment.at("/scores/0/value").asText()).isEqualTo("FAILED");

        JsonNode large = waitFor(
                "/api/public/experiments?fields=core&id=" + second.runId(),
                node -> node.at("/0/itemCount").asInt() == 120);
        assertThat(large.get(0).path("itemCount").asInt()).isEqualTo(120);
        JsonNode same = waitFor(
                "/api/public/experiment-items?experimentId=" + second.runId() + "&experimentItemId="
                        + item.path("experimentItemId").asText(),
                node -> node.size() == 1);
        assertThat(same).hasSize(1);
    }

    private static JsonNode waitFor(String path, Predicate<JsonNode> ready) throws Exception {
        String keys = System.getenv("LANGFUSE_PUBLIC_KEY").strip() + ":"
                + System.getenv("LANGFUSE_SECRET_KEY").strip();
        HttpClient http =
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(System.getenv("LANGFUSE_BASE_URL").strip().replaceAll("/+$", "") + path + WINDOW))
                .header(
                        "Authorization",
                        "Basic " + Base64.getEncoder().encodeToString(keys.getBytes(StandardCharsets.UTF_8)))
                .build();
        JsonNode data = null;
        for (int i = 0; i < 60; i++) {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            data = new ObjectMapper().readTree(response.body()).path("data");
            if (ready.test(data)) {
                return data;
            }
            Thread.sleep(1_000);
        }
        throw new AssertionError("Langfuse did not show the results: " + data);
    }
}
