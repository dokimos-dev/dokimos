package dev.dokimos.examples.springai;

import dev.dokimos.core.*;
import dev.dokimos.core.evaluators.ExactMatchEvaluator;
import dev.dokimos.server.client.DokimosServerReporter;
import dev.dokimos.springai.SpringAiSupport;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;

/**
 * Captures token usage, cost and latency through Spring AI and reports them to the Dokimos server.
 *
 * <p>The key change from a plain {@code SpringAiSupport.asyncTask(client)} is
 * {@link SpringAiSupport#measuredAsyncTask(ChatClient, String, PriceTable)}. It uses the response's
 * token usage, times the call, and computes cost from the caller's {@link PriceTable}.
 *
 * <p>Prerequisites: set {@code OPENAI_API_KEY} and start a Dokimos server at
 * {@code http://localhost:8080}. A live run calls the OpenAI API.
 *
 * <p>Run with
 * {@code mvn exec:java -pl dokimos-examples -Dexec.mainClass="dev.dokimos.examples.springai.SpringAiCostMetricsExample"}
 */
public class SpringAiCostMetricsExample {

    private static final String SERVER_URL = "http://localhost:8080";
    private static final String PROJECT_NAME = "spring-ai-cost-metrics-demo";

    // Use the same model ID for the model options and the PriceTable lookup.
    private static final String MODEL_ID = "gpt-5.4-mini";

    // ILLUSTRATIVE USD rates per million input/output tokens, not current provider prices.
    // Replace these with the rates for the model and provider you actually use.
    private static final Map<String, double[]> REFERENCE_PRICES = Map.of(MODEL_ID, new double[] {0.05, 0.40});

    private static final PriceTable PRICES = (model, tokensIn, tokensOut) -> {
        double[] rates = model == null ? null : REFERENCE_PRICES.get(model);
        if (rates == null || tokensIn == null || tokensOut == null) {
            return null; // Unknown or unmeasured is not free.
        }
        double usd = (tokensIn * rates[0] + tokensOut * rates[1]) / 1_000_000d;
        return Math.round(usd * 1_000_000d) / 1_000_000d;
    };

    public static void main(String[] args) {
        String apiKey = System.getenv("OPENAI_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            System.err.println("ERROR: OPENAI_API_KEY environment variable not set");
            System.exit(1);
        }

        OpenAiApi api = OpenAiApi.builder().apiKey(apiKey).build();
        ChatClient client = ChatClient.builder(OpenAiChatModel.builder()
                        .openAiApi(api)
                        .defaultOptions(
                                OpenAiChatOptions.builder().model(MODEL_ID).build())
                        .build())
                .build();

        try (DokimosServerReporter reporter = DokimosServerReporter.builder()
                .serverUrl(SERVER_URL)
                .projectName(PROJECT_NAME)
                .build()) {
            ExperimentResult result = runExperiment(client, reporter);
            System.out.println("\n=== Captured metrics ===");
            result.itemResults().forEach(item -> {
                CallMetrics metrics = item.metrics();
                if (metrics != null) {
                    System.out.printf(
                            "  tokensIn=%s tokensOut=%s costUsd=%s latencyMs=%s%n",
                            metrics.tokensIn(), metrics.tokensOut(), metrics.costUsd(), metrics.latencyMs());
                }
            });
            System.out.println(
                    "\nOpen " + SERVER_URL + " — the run detail shows Total Tokens, Total Cost, and Avg Latency.");
        }
    }

    // Keep the experiment separate from external service setup so it can be exercised offline.
    static ExperimentResult runExperiment(ChatClient client, Reporter reporter) {
        Dataset dataset = Dataset.builder()
                .name("Capital Cities QA")
                .addExample(Example.of("What is the capital of France?", "Paris"))
                .addExample(Example.of("What is the capital of Japan?", "Tokyo"))
                .build();

        // Keep the token usage and latency in the async result, not just the output text.
        AsyncTask task = SpringAiSupport.measuredAsyncTask(client, MODEL_ID, PRICES);

        return Experiment.builder()
                .name(PROJECT_NAME)
                .dataset(dataset)
                .asyncTask(task)
                .evaluators(List.of(ExactMatchEvaluator.builder()
                        .name("exact-match")
                        .threshold(1.0)
                        .build()))
                .reporter(reporter)
                .metadata(Map.of("model", MODEL_ID))
                .build()
                .run();
    }
}
