import com.fasterxml.jackson.databind.JsonNode;
import dev.dokimos.core.Assertions;
import dev.dokimos.core.Dataset;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.gate.GateConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Further checks of the results of {@link Replay}, on the same recorded runs: how much the false alarms depend on
 * the messages, on the baseline and on the smallest drop that counts, and how much the judge itself varies.
 *
 * <p>Argument: the recording. Needs no API key.
 */
public final class Checks {

    /** The gate that compares single runs, as in 0.34.0. */
    private static final GateConfig SINGLE_RUNS =
            GateConfig.builder().baselineRuns(1).recheckRuns(0).build();

    private static final GateConfig DEFAULT = GateConfig.defaults();

    /** What is expected for these messages is open to interpretation. See the README. */
    private static final List<Integer> AMBIGUOUS = List.of(10, 14, 17, 21, 23);

    private static final List<Integer> ALL = IntStream.range(0, 24).boxed().toList();

    private static final Path DIR = tempDir();
    private static final AtomicLong FILES = new AtomicLong();

    public static void main(String[] args) throws Exception {
        Replay.load(Path.of(args[0]));
        passes();
        biggerDrops();
        noisiestMessages();
        ambiguousMessages();
        otherMessages();
        singleBaselines();
        judge();
        exampleOutput();
        delete(DIR);
    }

    /** Counts how many recorded answers pass both checks. */
    private static void passes() {
        System.out.printf("%-54s %14s %14s%n", "Runs that pass both checks", "unchanged", "cheaper model");
        for (int message : ALL) {
            System.out.printf(
                    "%-54s %14s %14s%n",
                    "item-" + message + " " + Messages.all().get(message).input(),
                    passed(unchanged(message)),
                    passed(Replay.RUNS.get(SupportAgent.Variant.CHEAPER_MODEL).get(message)));
        }
        System.out.printf(
                "%-54s %14s %14s%n%n",
                "all messages",
                passed(allRuns(SupportAgent.Variant.UNCHANGED)),
                passed(allRuns(SupportAgent.Variant.CHEAPER_MODEL)));
    }

    private static List<JsonNode> allRuns(SupportAgent.Variant variant) {
        return Replay.RUNS.get(variant).values().stream().flatMap(List::stream).toList();
    }

    private static String passed(List<JsonNode> runs) {
        long passed = runs.stream()
                .filter(run -> Replay.SCORES.stream()
                        .allMatch(score -> run.get(score).asDouble() >= Replay.THRESHOLDS.get(score)))
                .count();
        return passed + " of " + runs.size();
    }

    /** Lets the gate react only to drops of more than 0.8. */
    private static void biggerDrops() {
        System.out.println("The app did not change, and only a drop of more than 0.8 counts (no recheck)");
        for (int baselineRuns : new int[] {1, 10}) {
            GateConfig config = GateConfig.builder()
                    .baselineRuns(baselineRuns)
                    .recheckRuns(0)
                    .severityMargin(0.8)
                    .build();
            print(baselineRuns + " baseline run(s)", falseAlarms(ALL, config, 2000));
        }
    }

    /** Leaves out the four messages that cause the most false alarms on their own. */
    private static void noisiestMessages() {
        Map<Integer, Double> alone = new HashMap<>();
        ALL.forEach(message -> alone.put(message, falseAlarms(List.of(message), SINGLE_RUNS, 2000)));
        List<Integer> noisiest = ALL.stream()
                .sorted(Comparator.comparing(alone::get).reversed())
                .limit(4)
                .sorted()
                .toList();
        System.out.println("\nThe app did not change, gate with single runs, without the 4 noisiest messages");
        print("without items " + noisiest, falseAlarms(
                ALL.stream().filter(m -> !noisiest.contains(m)).toList(), SINGLE_RUNS, 2000));
    }

    private static void ambiguousMessages() {
        System.out.println("\nThe app did not change, gate with single runs");
        List<Integer> others = ALL.stream().filter(m -> !AMBIGUOUS.contains(m)).toList();
        print("only the 5 ambiguous messages", falseAlarms(AMBIGUOUS, SINGLE_RUNS, 2000));
        print("only the 19 other messages", falseAlarms(others, SINGLE_RUNS, 2000));
    }

    /** Draws 200 sets of 24 messages. A set can contain a message more than once. */
    private static void otherMessages() {
        System.out.println("\nThe app did not change, 200 other sets drawn from the same 24 messages, 200 builds each");
        for (GateConfig config : List.of(SINGLE_RUNS, DEFAULT)) {
            List<Double> rates = new ArrayList<>();
            for (int set = 0; set < 200; set++) {
                List<Integer> messages = new Random(set).ints(24, 0, 24).boxed().toList();
                rates.add(falseAlarms(messages, config, 200));
            }
            print(config == DEFAULT ? "default gate" : "single runs", rates);
        }
    }

    /** Keeps one baseline for many builds, as a real project does. The builds use the 30 other runs. */
    private static void singleBaselines() {
        System.out.println("\nThe app did not change, 500 baselines, 300 builds with each, default gate");
        List<Double> rates = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            Random random = new Random(i);
            List<Iterator<JsonNode>> forBaseline = new ArrayList<>();
            List<List<JsonNode>> forBuilds = new ArrayList<>();
            for (int message : ALL) {
                List<JsonNode> runs = shuffled(unchanged(message), random);
                forBaseline.add(runs.subList(0, 10).iterator());
                forBuilds.add(runs.subList(10, runs.size()));
            }
            Path baseline = tempFile();
            Assertions.assertNoRegression(experiment(ALL, forBaseline), baseline, DEFAULT);
            rates.add(share(300, build -> {
                Path copy = tempFile();
                Files.copy(baseline, copy);
                Random buildRandom = new Random(build);
                List<Iterator<JsonNode>> runs = forBuilds.stream()
                        .map(r -> shuffled(r, buildRandom).iterator())
                        .toList();
                return failure(ALL, runs, copy, DEFAULT).isPresent();
            }));
            delete(baseline);
        }
        print("one baseline", rates);
        long few = rates.stream().filter(rate -> rate < 2).count();
        long many = rates.stream().filter(rate -> rate > 5).count();
        print("baselines with fewer than 2% false alarms", 100.0 * few / rates.size());
        print("baselines with more than 5% false alarms", 100.0 * many / rates.size());
    }

    /** Compares the judge's scores for answers to a message that have exactly the same text. */
    private static void judge() {
        Map<String, List<Double>> scores = new TreeMap<>();
        Replay.RUNS.values().forEach(messages -> messages.forEach((message, runs) -> runs.forEach(run -> scores
                .computeIfAbsent(message + ": " + run.get("answer").asText(), a -> new ArrayList<>())
                .add(run.get("Correct Answer").asDouble()))));
        List<List<Double>> repeated =
                scores.values().stream().filter(s -> s.size() > 1).toList();
        System.out.printf(
                "%n%d answers occur more than once with the same text. For %d of them, the judge's scores differ by more"
                        + " than 0.15. It changed its verdict on:%n",
                repeated.size(),
                repeated.stream()
                        .filter(s -> Collections.max(s) - Collections.min(s) > 0.15)
                        .count());
        double threshold = Replay.THRESHOLDS.get("Correct Answer");
        scores.forEach((answer, s) -> {
            long passed = s.stream().filter(score -> score >= threshold).count();
            if (passed > 0 && passed < s.size()) {
                System.out.printf(
                        Locale.ROOT,
                        "passed %d of %d, scores %.2f to %.2f  item-%s%n",
                        passed,
                        s.size(),
                        Collections.min(s),
                        Collections.max(s),
                        answer);
            }
        });
    }

    /** Prints what the gate says about the cheaper model in the first simulated build that fails. */
    private static void exampleOutput() {
        System.out.println("\nThe gate's message for the cheaper model in the first build that fails");
        System.out.println(IntStream.range(0, 2000)
                .mapToObj(Checks::cheaperModel)
                .flatMap(Optional::stream)
                .findFirst()
                .orElse("No build failed.")
                .lines()
                .limit(2)
                .collect(Collectors.joining("\n")));
    }

    private static Optional<String> cheaperModel(int build) {
        Random random = new Random(build);
        Map<Integer, Iterator<JsonNode>> unchanged =
                Replay.shuffled(Replay.RUNS.get(SupportAgent.Variant.UNCHANGED), random);
        Map<Integer, Iterator<JsonNode>> cheaper =
                Replay.shuffled(Replay.RUNS.get(SupportAgent.Variant.CHEAPER_MODEL), random);
        Path baseline = tempFile();
        Assertions.assertNoRegression(
                experiment(ALL, ALL.stream().map(unchanged::get).toList()), baseline, DEFAULT);
        return failure(ALL, ALL.stream().map(cheaper::get).toList(), baseline, DEFAULT);
    }

    /** The share of builds that fail although each one compares the unchanged app with itself. */
    private static double falseAlarms(List<Integer> messages, GateConfig config, int builds) {
        return share(builds, build -> {
            Random random = new Random(build);
            List<Iterator<JsonNode>> runs = messages.stream()
                    .map(message -> shuffled(unchanged(message), random).iterator())
                    .toList();
            Path baseline = tempFile();
            Assertions.assertNoRegression(experiment(messages, runs), baseline, config);
            return failure(messages, runs, baseline, config).isPresent();
        });
    }

    private interface Build {
        boolean fails(int number) throws IOException;
    }

    private static double share(int builds, Build build) {
        long failed = IntStream.range(0, builds)
                .parallel()
                .filter(number -> {
                    try {
                        return build.fails(number);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                })
                .count();
        return 100.0 * failed / builds;
    }

    /** Runs the gate, deletes its files and returns its message if it found a regression. */
    private static Optional<String> failure(
            List<Integer> messages, List<Iterator<JsonNode>> runs, Path baseline, GateConfig config) {
        try {
            Assertions.assertNoRegression(experiment(messages, runs), baseline, config);
            return Optional.empty();
        } catch (AssertionError e) {
            if (!e.getMessage().startsWith("Eval gate FAILED")) {
                throw new IllegalStateException("The gate did not find a regression but stopped", e);
            }
            return Optional.of(e.getMessage());
        } finally {
            delete(baseline);
            delete(Path.of("target", "dokimos").resolve(baseline.getFileName()));
        }
    }

    /** An experiment that takes the next recorded run of a message each time. A message can occur twice. */
    private static Experiment experiment(List<Integer> messages, List<Iterator<JsonNode>> runs) {
        Map<String, Integer> positions = new HashMap<>();
        Dataset.Builder dataset = Dataset.builder().name("support-messages");
        for (int i = 0; i < messages.size(); i++) {
            String text = Messages.all().get(messages.get(i)).input();
            String input = positions.containsKey(text) ? text + " #" + i : text;
            positions.put(input, i);
            dataset.addExample(Example.of(input, ""));
        }
        Experiment.Builder experiment = Experiment.builder()
                .name("support-agent")
                .dataset(dataset.build())
                .task(message -> Map.of("output", runs.get(positions.get(message.input())).next()));
        Replay.SCORES.forEach(score -> experiment.evaluator(new Replay.RecordedScore(score)));
        return experiment.build();
    }

    private static List<JsonNode> unchanged(int message) {
        return Replay.RUNS.get(SupportAgent.Variant.UNCHANGED).get(message);
    }

    private static List<JsonNode> shuffled(List<JsonNode> runs, Random random) {
        List<JsonNode> copy = new ArrayList<>(runs);
        Collections.shuffle(copy, random);
        return copy;
    }

    private static Path tempFile() {
        return DIR.resolve(DIR.getFileName() + "-" + FILES.incrementAndGet() + ".json");
    }

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("gate-checks");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void print(String label, double percent) {
        System.out.printf(Locale.ROOT, "%-45s %5.1f%%%n", label, percent);
    }

    private static void print(String label, List<Double> rates) {
        List<Double> sorted = rates.stream().sorted().toList();
        System.out.printf(
                Locale.ROOT,
                "%-45s %5.1f%% to %.1f%% in 90%% of the cases, median %.1f%%, highest %.1f%%%n",
                label,
                sorted.get(sorted.size() / 20),
                sorted.get(sorted.size() - 1 - sorted.size() / 20),
                sorted.get(sorted.size() / 2),
                sorted.get(sorted.size() - 1));
    }

    private Checks() {}
}
