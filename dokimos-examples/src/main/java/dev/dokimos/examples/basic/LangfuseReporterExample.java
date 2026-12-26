package dev.dokimos.examples.basic;

import dev.dokimos.core.Dataset;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.evaluators.ExactMatchEvaluator;
import dev.dokimos.langfuse.LangfuseReporter;
import java.util.Map;

/**
 * Sends the results of an experiment to Langfuse. It needs no model, because the answers are fixed.
 * <p>
 * Set {@code LANGFUSE_BASE_URL}, {@code LANGFUSE_PUBLIC_KEY} and {@code LANGFUSE_SECRET_KEY}, then run:
 * {@code mvn exec:java -pl dokimos-examples -Dexec.mainClass="dev.dokimos.examples.basic.LangfuseReporterExample"}
 */
public class LangfuseReporterExample {

    private static final Map<String, String> ANSWERS = Map.of(
            "What is the capital of France?", "Paris",
            "What is the capital of Japan?", "Kyoto");

    public static void main(String[] args) {
        Dataset dataset = Dataset.builder()
                .name("capitals")
                .addExample(Example.of("What is the capital of France?", "Paris"))
                .addExample(Example.of("What is the capital of Japan?", "Tokyo"))
                .build();

        try (LangfuseReporter reporter = LangfuseReporter.fromEnvironment()) {
            ExperimentResult result = Experiment.builder()
                    .name("capitals")
                    .dataset(dataset)
                    // Replace this with a call to your application.
                    .task(example -> Map.of("output", ANSWERS.get(example.input())))
                    .evaluator(ExactMatchEvaluator.builder().build())
                    .metadata(Map.of("model", "fixed-answers"))
                    .reporter(reporter)
                    .build()
                    .run();

            System.out.println("Pass rate: " + result.passRate());
            System.out.println("Items that Langfuse did not confirm: " + reporter.getUndeliveredItemCount());
        }
    }
}
