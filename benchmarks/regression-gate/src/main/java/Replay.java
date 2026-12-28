import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.dokimos.core.Assertions;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.Evaluator;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.gate.GateConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Runs the regression gate many times on recorded runs and counts how often it fails the build. Each gate gets
 * its own random draw from the recording and never uses a recorded run twice.
 *
 * <p>Arguments: the recording and the number of gates per case. Needs no API key.
 */
public final class Replay {

    static final List<String> SCORES = List.of("Tool Correctness", "Correct Answer");
    static final Map<String, Double> THRESHOLDS = Map.of("Tool Correctness", 1.0, "Correct Answer", 0.7);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Recorded runs by variant and message. */
    static final Map<SupportAgent.Variant, Map<Integer, List<JsonNode>>> RUNS =
            new EnumMap<>(SupportAgent.Variant.class);

    /** Messages 4 and 9 ask about the order that the tool gets wrong. */
    private static final int[] ORDER_MESSAGES = {4, 9};

    /**
     * The gate settings to compare. The last one is the default since 0.36.0, the one before it was
     * the default in 0.35.0, and the first one works like 0.34.0. The second one only reacts when a score
     * drops by more than 0.8 instead of 0.15.
     */
    private enum Gate {
        ONE_RUN("one run", 1, 0),
        BIG_DROPS("one run, > 0.8", 1, 0, 0.8),
        MORE_BASELINE_RUNS("10 baseline runs", 10, 0),
        RECHECK_ONLY("recheck only", 1, 10),
        FIVE_BASELINE_RUNS("5 runs, recheck", 5, 10),
        DEFAULT("default", 10, 10);

        private final String label;
        private final GateConfig config;

        Gate(String label, int baselineRuns, int recheckRuns) {
            this(label, baselineRuns, recheckRuns, GateConfig.defaults().severityMargin());
        }

        Gate(String label, int baselineRuns, int recheckRuns, double severityMargin) {
            this.label = label;
            this.config = GateConfig.builder()
                    .baselineRuns(baselineRuns)
                    .recheckRuns(recheckRuns)
                    .severityMargin(severityMargin)
                    .build();
        }
    }

    private record Outcome(boolean failed, List<String> cases, int extraRuns) {}

    /** Picks the recorded runs of the app that the gate has to judge. */
    private interface Candidate {
        Map<Integer, Iterator<JsonNode>> runs(Map<Integer, Iterator<JsonNode>> unchanged, Random random, int build);
    }

    public static void main(String[] args) throws Exception {
        load(Path.of(args[0]));
        int builds = Integer.parseInt(args[1]);

        System.out.printf("%-18s %-16s %7s %11s  %s%n", "app", "gate", "fails", "extra runs", "most named messages");
        for (SupportAgent.Variant variant : SupportAgent.Variant.values()) {
            for (Gate gate : Gate.values()) {
                List<Outcome> outcomes = simulate(gate, builds, (unchanged, random, build) -> {
                    Map<Integer, Iterator<JsonNode>> runs = new HashMap<>(unchanged);
                    if (variant != SupportAgent.Variant.UNCHANGED) {
                        runs.putAll(shuffled(RUNS.get(variant), random));
                    }
                    return runs;
                });
                System.out.printf(
                        Locale.ROOT,
                        "%-18s %-16s %6.1f%% %11.1f  %s%n",
                        variant,
                        gate.label,
                        percent(outcomes, Outcome::failed),
                        outcomes.stream().mapToInt(Outcome::extraRuns).average().orElse(0),
                        mostNamed(outcomes));
            }
        }

        for (Gate gate : List.of(Gate.ONE_RUN, Gate.BIG_DROPS, Gate.FIVE_BASELINE_RUNS, Gate.DEFAULT)) {
            sometimesWrong(gate, builds);
        }
    }

    static void load(Path recording) throws IOException {
        for (String line : Files.readAllLines(recording)) {
            JsonNode run = JSON.readTree(line);
            RUNS.computeIfAbsent(SupportAgent.Variant.valueOf(run.get("variant").asText()), v -> new HashMap<>())
                    .computeIfAbsent(run.get("message").asInt(), m -> new ArrayList<>())
                    .add(run);
        }
        checkPoolSizes();
    }

    /** One message about an order gets a wrong answer in only some of its runs. */
    private static void sometimesWrong(Gate gate, int builds) throws IOException {
        System.out.printf("%n%-40s %7s %11s%n", gate.label + ": one message is wrong in", "fails", "names it");
        for (double share : new double[] {0.1, 0.3, 0.5, 0.7, 0.9, 1.0}) {
            List<Outcome> outcomes = simulate(gate, builds, (unchanged, random, build) -> {
                int message = ORDER_MESSAGES[build % 2];
                Iterator<JsonNode> right = unchanged.get(message);
                Iterator<JsonNode> wrong = shuffled(RUNS.get(SupportAgent.Variant.ONE_ORDER_WRONG), random).get(message);
                Map<Integer, Iterator<JsonNode>> runs = new HashMap<>(unchanged);
                runs.put(message, Stream.generate(() -> (random.nextDouble() < share ? wrong : right).next()).iterator());
                return runs;
            });
            int[] build = {0};
            double named = percent(outcomes, o -> o.cases().contains("item-" + ORDER_MESSAGES[build[0]++ % 2]));
            System.out.printf(
                    Locale.ROOT, "%3.0f%% of its runs %31.1f%% %10.1f%%%n", share * 100, percent(outcomes, Outcome::failed), named);
        }
    }

    /** One build uses up to 21 unchanged runs of a message (10 + 1 + 10) and up to 11 changed ones (1 + 10). */
    private static void checkPoolSizes() {
        RUNS.forEach((variant, messages) -> messages.forEach((message, runs) -> {
            int needed = variant == SupportAgent.Variant.UNCHANGED ? 21 : 11;
            if (runs.size() < needed) {
                throw new IllegalArgumentException(
                        variant + " has only " + runs.size() + " runs of message " + message + ", needs " + needed);
            }
        }));
    }

    private static List<Outcome> simulate(Gate gate, int builds, Candidate candidate) throws IOException {
        Path dir = Files.createTempDirectory("gate-benchmark");
        return IntStream.range(0, builds)
                .parallel()
                .mapToObj(build -> build(gate, candidate, build, dir))
                .toList();
    }

    /** Writes a baseline from the unchanged app, then runs the gate on the candidate. */
    private static Outcome build(Gate gate, Candidate candidate, int build, Path dir) {
        Random random = new Random(build);
        Map<Integer, Iterator<JsonNode>> unchanged = shuffled(RUNS.get(SupportAgent.Variant.UNCHANGED), random);
        String name = dir.getFileName() + "-" + build + ".json";
        Path baseline = dir.resolve(name);
        AtomicInteger runs = new AtomicInteger();
        try {
            Assertions.assertNoRegression(experiment(unchanged, new AtomicInteger()), baseline, gate.config);
            try {
                Experiment changed = experiment(candidate.runs(unchanged, random, build), runs);
                Assertions.assertNoRegression(changed, baseline, gate.config);
            } catch (AssertionError failed) {
                // The verdict file has the details.
            }
            Path file = Path.of("target", "dokimos", name);
            JsonNode verdict = JSON.readTree(file.toFile());
            Files.delete(file);
            Files.delete(baseline);
            String status = verdict.get("status").asText();
            if (status.equals("ERROR")) {
                throw new IllegalStateException("The replay failed in " + name);
            }
            List<String> cases = new ArrayList<>();
            verdict.get("cases").forEach(c -> cases.add(c.get("index").asText()));
            return new Outcome(status.equals("FAIL"), cases, runs.get() - unchanged.size());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The three messages that failed builds name most often. */
    private static String mostNamed(List<Outcome> outcomes) {
        Map<String, Integer> counts = new HashMap<>();
        outcomes.stream().filter(Outcome::failed).forEach(o -> o.cases().forEach(c -> counts.merge(c, 1, Integer::sum)));
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(3)
                .map(e -> String.format(Locale.ROOT, "%s %.0f%%", e.getKey(), 100.0 * e.getValue() / outcomes.size()))
                .collect(Collectors.joining(", "));
    }

    /** An experiment whose task takes the next recorded run of a message instead of calling a model. */
    private static Experiment experiment(Map<Integer, Iterator<JsonNode>> recorded, AtomicInteger runs) {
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
                    return Map.of("output", recorded.get(positions.get(message.input())).next());
                });
        SCORES.forEach(score -> experiment.evaluator(new RecordedScore(score)));
        return experiment.build();
    }

    record RecordedScore(String name) implements Evaluator {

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

    static Map<Integer, Iterator<JsonNode>> shuffled(Map<Integer, List<JsonNode>> runs, Random random) {
        Map<Integer, Iterator<JsonNode>> shuffled = new HashMap<>();
        runs.forEach((message, recorded) -> {
            List<JsonNode> copy = new ArrayList<>(recorded);
            Collections.shuffle(copy, random);
            shuffled.put(message, copy.iterator());
        });
        return shuffled;
    }

    private static double percent(List<Outcome> outcomes, Predicate<Outcome> condition) {
        return 100.0 * outcomes.stream().filter(condition).count() / outcomes.size();
    }

    private Replay() {}
}
