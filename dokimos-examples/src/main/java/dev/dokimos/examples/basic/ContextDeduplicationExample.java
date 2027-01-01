package dev.dokimos.examples.basic;

import dev.dokimos.core.BaseEvaluator;
import dev.dokimos.core.Dataset;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.ExperimentResult;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Checks semantic redundancy in retrieved RAG context chunks, with no API key.
 *
 * <p>The retrieval task deduplicates near-identical chunks before returning them, and the custom
 * {@link ContextDeduplicationEvaluator} scores the surviving chunks for remaining redundancy.
 * Similarity is deterministic cosine similarity over lowercase word counts, standing in for an
 * embedding model so the example runs locally.
 *
 * <p>Run: {@code make run-example CLASS=dev.dokimos.examples.basic.ContextDeduplicationExample}
 */
public class ContextDeduplicationExample {

    private static final String CONTEXT_KEY = "context";
    private static final double DEDUP_SIMILARITY = 0.80;
    private static final double MAX_ALLOWED_SIMILARITY = 0.35;

    private static final Set<String> STOPWORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "by", "for", "from", "get", "in", "is", "it", "of", "on", "or",
            "request", "the", "to", "with", "within", "your");

    public static void main(String[] args) {
        Dataset dataset = Dataset.builder()
                .name("Support retrieval")
                .addExample(Example.of("How long do refunds take?", "refunds"))
                .addExample(Example.of("What is the shipping time?", "shipping"))
                .build();

        ExperimentResult result = Experiment.builder()
                .name("context-deduplication")
                .dataset(dataset)
                .task(example -> {
                    List<String> retrieved = retrieve(example.input());
                    List<String> deduplicated = deduplicate(retrieved, DEDUP_SIMILARITY);
                    return Map.of(
                            "output",
                            String.join(" | ", deduplicated),
                            CONTEXT_KEY,
                            deduplicated,
                            "rawChunkCount",
                            retrieved.size());
                })
                .evaluator(new ContextDeduplicationEvaluator(CONTEXT_KEY, MAX_ALLOWED_SIMILARITY))
                .build()
                .run();

        System.out.println("Pass rate: " + String.format("%.0f%%", result.passRate() * 100));
        result.itemResults().forEach(item -> {
            System.out.println("\nQuestion: " + item.example().input());
            System.out.println("Raw chunks: " + item.actualOutputs().get("rawChunkCount"));
            System.out.println("Kept chunks:");
            @SuppressWarnings("unchecked")
            List<String> chunks = (List<String>) item.actualOutputs().get(CONTEXT_KEY);
            chunks.forEach(chunk -> System.out.println("  - " + chunk));
            item.evalResults()
                    .forEach(eval -> System.out.println("  " + eval.name() + ": " + String.format("%.2f", eval.score())
                            + " (" + eval.reason() + ")"));
            System.out.println("Status: " + (item.success() ? "PASS" : "FAIL"));
        });
    }

    /** Stands in for a vector store that returns overlapping chunks. */
    private static List<String> retrieve(String query) {
        if (query.toLowerCase(Locale.ROOT).contains("refund")) {
            return List.of(
                    "Refunds are processed within 5 business days after approval.",
                    "Refunds are processed within 5 business days of approval.",
                    "Refunds are processed within 5 business days after approval.",
                    "To request a refund, contact support with your order number.");
        }
        return List.of(
                "Standard shipping takes 3 to 5 business days.",
                "Standard shipping takes 3 to 5 business days after dispatch.",
                "Express shipping takes 1 business day.",
                "Standard shipping takes 3 to 5 business days.");
    }

    /** Keeps the first chunk of each near-duplicate group. */
    static List<String> deduplicate(List<String> chunks, double threshold) {
        List<String> kept = new ArrayList<>();
        for (String chunk : chunks) {
            boolean duplicate = false;
            for (String existing : kept) {
                if (similarity(existing, chunk) >= threshold) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) {
                kept.add(chunk);
            }
        }
        return List.copyOf(kept);
    }

    /** Cosine similarity over bag-of-words vectors. Replace with embeddings in a real application. */
    static double similarity(String a, String b) {
        Map<String, Integer> va = vector(a);
        Map<String, Integer> vb = vector(b);
        double dot = 0.0;
        for (Map.Entry<String, Integer> entry : va.entrySet()) {
            dot += entry.getValue() * vb.getOrDefault(entry.getKey(), 0);
        }
        if (dot == 0.0) {
            return 0.0;
        }
        return dot / (Math.sqrt(normSquared(va)) * Math.sqrt(normSquared(vb)));
    }

    private static Map<String, Integer> vector(String text) {
        Map<String, Integer> counts = new HashMap<>();
        for (String word : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (!word.isEmpty() && !STOPWORDS.contains(word)) {
                counts.merge(word, 1, Integer::sum);
            }
        }
        return counts;
    }

    private static double normSquared(Map<String, Integer> vector) {
        double sum = 0.0;
        for (int count : vector.values()) {
            sum += (double) count * count;
        }
        return sum;
    }

    /** Scores 1 - max pairwise similarity, so 1.0 means no two chunks are near duplicates. */
    public static class ContextDeduplicationEvaluator extends BaseEvaluator {

        private final String contextKey;

        public ContextDeduplicationEvaluator(String contextKey, double threshold) {
            super("Context Deduplication", threshold, List.of());
            this.contextKey = contextKey;
        }

        @Override
        protected EvalResult runEvaluation(EvalTestCase testCase) {
            Object context = testCase.actualOutputs().get(contextKey);
            if (!(context instanceof List<?> list)) {
                throw new IllegalArgumentException(contextKey + " must be a List<String> in actualOutputs");
            }
            List<String> chunks = list.stream().map(Object::toString).toList();
            double maxSimilarity = 0.0;
            String closestPair = "none";
            for (int i = 0; i < chunks.size(); i++) {
                for (int j = i + 1; j < chunks.size(); j++) {
                    double sim = similarity(chunks.get(i), chunks.get(j));
                    if (sim > maxSimilarity) {
                        maxSimilarity = sim;
                        closestPair = (i + 1) + " & " + (j + 1);
                    }
                }
            }
            double score = 1.0 - maxSimilarity;
            return EvalResult.builder()
                    .name(name())
                    .score(score)
                    .threshold(threshold())
                    .reason(String.format(
                            "%d chunks, max similarity %.2f (chunks %s); threshold %.2f",
                            chunks.size(), maxSimilarity, closestPair, 1.0 - threshold()))
                    .build();
        }
    }
}
