import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.dokimos.core.Assertions;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.Evaluator;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/**
 * Runs the regression gate many times on recorded runs and counts how often it fails the build. Each gate gets
 * its own random draw from the recording and never uses a recorded run twice.
 *
 * <p>Arguments: the recording and the number of gates per case. Needs no API key.
 */
public final class Replay {

    private static final List<String> SCORES = List.of("Tool Correctness", "Correct Answer");
    private static final Map<String, Double> THRESHOLDS = Map.of("Tool Correctness", 1.0, "Correct Answer", 0.7);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Recorded runs by variant and message. */
    private static final Map<SupportAgent.Variant, Map<Integer, List<JsonNode>>> RUNS =
            new EnumMap<>(SupportAgent.Variant.class);

    private record Outcome(String status, List<String> cases, int extraRuns) {}

    public static void main(String[] args) throws Exception {
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            JsonNode run = JSON.readTree(line);
            RUNS.computeIfAbsent(SupportAgent.Variant.valueOf(run.get("variant").asText()), v -> new HashMap<>())
                    .computeIfAbsent(run.get("message").asInt(), m -> new ArrayList<>())
                    .add(run);
        }
        int gates = Integer.parseInt(args[1]);
        Path dir = Files.createTempDirectory("gate-benchmark");

        System.out.printf("%-18s %-9s %8s %14s %11s%n", "app", "gate", "fails", "inconclusive", "extra runs");
        for (SupportAgent.Variant variant : SupportAgent.Variant.values()) {
            for (boolean recheck : new boolean[] {false, true}) {
                List<Outcome> outcomes = IntStream.range(0, gates)
                        .parallel()
                        .mapToObj(seed -> gate(variant, recheck, seed, dir))
                        .toList();
                System.out.printf(
                        Locale.ROOT,
                        "%-18s %-9s %7.1f%% %13.1f%% %11.1f%n",
                        variant,
                        recheck ? "recheck" : "one run",
                        percent(outcomes, "FAIL"),
                        percent(outcomes, "INCONCLUSIVE"),
                        outcomes.stream().mapToInt(Outcome::extraRuns).average().orElse(0));
                if (variant == SupportAgent.Variant.ONE_ORDER_WRONG) {
                    // Messages 4 and 9 ask about the order that the tool gets wrong.
                    long named = outcomes.stream()
                            .filter(o -> o.cases().contains("item-4") || o.cases().contains("item-9"))
                            .count();
                    System.out.printf(Locale.ROOT, "%30.1f%% name a message about that order%n", 100.0 * named / gates);
                }
            }
        }
    }

    /** Writes a baseline from the unchanged app, then runs the gate on the given variant. */
    private static Outcome gate(SupportAgent.Variant variant, boolean recheck, int seed, Path dir) {
        Random random = new Random(seed);
        Map<Integer, Deque<JsonNode>> unchanged = shuffled(RUNS.get(SupportAgent.Variant.UNCHANGED), random);
        Map<Integer, Deque<JsonNode>> candidate = new HashMap<>(unchanged);
        if (variant != SupportAgent.Variant.UNCHANGED) {
            candidate.putAll(shuffled(RUNS.get(variant), random));
        }
        String name = variant + "-" + recheck + "-" + seed;
        Path baseline = dir.resolve(name + ".json");
        AtomicInteger runs = new AtomicInteger();
        try {
            check(experiment(unchanged, new AtomicInteger()), recheck, baseline);
            try {
                check(experiment(candidate, runs), recheck, baseline);
            } catch (AssertionError failed) {
                // The verdict file has the details.
            }
            Path file = Path.of("target", "dokimos", name + ".json");
            JsonNode verdict = JSON.readTree(file.toFile());
            Files.delete(file);
            Files.delete(baseline);
            if (verdict.get("status").asText().equals("ERROR")) {
                throw new IllegalStateException("The recording has too few runs for " + name);
            }
            List<String> cases = new ArrayList<>();
            verdict.get("cases").forEach(c -> cases.add(c.get("index").asText()));
            return new Outcome(verdict.get("status").asText(), cases, runs.get() - unchanged.size());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void check(Experiment experiment, boolean recheck, Path baseline) {
        if (recheck) {
            Assertions.assertNoRegression(experiment, baseline);
        } else {
            Assertions.assertNoRegression(experiment.run(), baseline);
        }
    }

    /** An experiment whose task takes the next recorded run of a message instead of calling a model. */
    private static Experiment experiment(Map<Integer, Deque<JsonNode>> recorded, AtomicInteger runs) {
        Map<String, Integer> positions = new HashMap<>();
        List<Example> messages = Messages.all();
        for (int i = 0; i < messages.size(); i++) {
            positions.put(messages.get(i).input(), i);
        }
        Experiment.Builder experiment = Experiment.builder()
                .name("support-agent")
                .dataset(Messages.dataset())
                .task(message -> {
                    runs.incrementAndGet();
                    return Map.of("output", recorded.get(positions.get(message.input())).remove());
                });
        SCORES.forEach(score -> experiment.evaluator(new RecordedScore(score)));
        return experiment.build();
    }

    private record RecordedScore(String name) implements Evaluator {

        @Override
        public EvalResult evaluate(EvalTestCase testCase) {
            JsonNode run = (JsonNode) testCase.actualOutputs().get("output");
            return EvalResult.of(name, run.get(name).asDouble(), threshold(), "recorded");
        }

        @Override
        public double threshold() {
            return THRESHOLDS.get(name);
        }
    }

    private static Map<Integer, Deque<JsonNode>> shuffled(Map<Integer, List<JsonNode>> runs, Random random) {
        Map<Integer, Deque<JsonNode>> shuffled = new HashMap<>();
        runs.forEach((message, recorded) -> {
            List<JsonNode> copy = new ArrayList<>(recorded);
            Collections.shuffle(copy, random);
            shuffled.put(message, new ArrayDeque<>(copy));
        });
        return shuffled;
    }

    private static double percent(List<Outcome> outcomes, String status) {
        return 100.0 * outcomes.stream().filter(o -> o.status().equals(status)).count() / outcomes.size();
    }

    private Replay() {}
}
