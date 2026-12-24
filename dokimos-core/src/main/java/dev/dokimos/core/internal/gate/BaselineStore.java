package dev.dokimos.core.internal.gate;

import com.fasterxml.jackson.databind.JsonNode;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.Example;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.ItemResult;
import dev.dokimos.core.RunResult;
import dev.dokimos.core.gate.GateConfig;
import dev.dokimos.core.internal.Json;
import dev.dokimos.core.internal.gate.BaselineFile.BaselineItem;
import dev.dokimos.core.internal.gate.BaselineFile.DatasetInfo;
import dev.dokimos.core.internal.gate.BaselineFile.EvaluatorEntry;
import dev.dokimos.core.internal.gate.BaselineFile.Provenance;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.LoggerFactory;
import org.slf4j.helpers.NOPLoggerFactory;

/**
 * Reads and writes the regression-gate baseline file, and reconstructs comparison-ready {@link
 * RunResult}s from it.
 *
 * <p>The baseline is a committed source file. It is read and written through the module-relative
 * filesystem path, never the classpath, so the read and the write always target the same file (a
 * classpath copy under {@code target/test-classes} would not).
 */
public final class BaselineStore {

    private static final double PRECISION_SCALE = 1_000_000.0; // 6 decimals, matching the engine
    private static final int ANCHOR_MAX = 80;
    private static final String POSITIONAL_PREFIX = "item-";

    private BaselineStore() {}

    /**
     * Projects an experiment result into the baseline format (no I/O). A result with several runs keeps
     * the scores of each run.
     *
     * @param result the experiment result to project (must have at least one run)
     * @param config the gate configuration (controls pairing)
     * @return the baseline projection
     * @throws IllegalArgumentException if the result has no runs
     * @throws IllegalStateException if an item has errors or no evaluator results
     */
    public static BaselineFile project(ExperimentResult result, GateConfig config) {
        List<RunResult> runs = result.runResults();
        if (runs.isEmpty()) {
            throw new IllegalArgumentException("Cannot baseline an experiment with no runs");
        }
        long errored = runs.stream()
                .flatMap(run -> run.itemResults().stream())
                .filter(ItemResult::errored)
                .count();
        if (errored > 0) {
            throw new IllegalStateException("Cannot write a baseline: " + errored
                    + " item result(s) have errors, so their scores are missing." + errorDetails(runs));
        }
        boolean byId = resolvePairById(runs, config.pairing());

        // Group items across runs by their pairing key, preserving first-seen order.
        LinkedHashMap<String, ItemAgg> byKey = new LinkedHashMap<>();
        for (RunResult run : runs) {
            List<ItemResult> items = run.itemResults();
            for (int i = 0; i < items.size(); i++) {
                ItemResult item = items.get(i);
                String key = byId ? item.example().datasetItemId() : POSITIONAL_PREFIX + i;
                byKey.computeIfAbsent(key, k -> new ItemAgg(item.example())).add(item);
            }
        }

        List<BaselineItem> baselineItems = new ArrayList<>(byKey.size());
        for (Map.Entry<String, ItemAgg> e : byKey.entrySet()) {
            ItemAgg agg = e.getValue();
            baselineItems.add(
                    new BaselineItem(e.getKey(), anchor(agg.example), agg.toEntries(e.getKey(), runs.size())));
        }
        baselineItems.sort(byId ? Comparator.comparing(BaselineItem::key) : positionalKeyComparator());

        DatasetInfo dataset = new DatasetInfo(datasetName(result), baselineItems.size());
        Provenance provenance = new Provenance(BaselineStore.class.getPackage().getImplementationVersion(), null);
        return new BaselineFile(
                runs.size() > 1 ? 2 : 1,
                result.name(),
                dataset,
                byId ? "dataset_item_id" : "positional",
                runs.size(),
                baselineItems,
                provenance);
    }

    /**
     * Writes a baseline atomically to the given source-tree path (creating parent directories).
     *
     * @param path the baseline file path
     * @param result the experiment result to project
     * @param config the gate configuration
     * @throws IOException if the file cannot be written
     */
    public static void write(Path path, ExperimentResult result, GateConfig config) throws IOException {
        writeFile(path, Json.writePretty(project(result, config)));
    }

    /**
     * Reads and validates a baseline file.
     *
     * @param path the baseline file path
     * @return the parsed and validated baseline
     * @throws IOException if the file cannot be read
     * @throws IllegalStateException if the format version is unsupported or the content is invalid
     * @throws IllegalArgumentException if the file is not valid JSON
     */
    public static BaselineFile read(Path path) throws IOException {
        String json = Files.readString(path);
        // Check the version before the rest, because a newer format can have fields this version rejects.
        int version = Json.read(json, JsonNode.class).path("formatVersion").asInt();
        if (version > BaselineFile.CURRENT_VERSION) {
            throw new IllegalStateException("Baseline formatVersion " + version
                    + " is newer than this Dokimos supports (" + BaselineFile.CURRENT_VERSION + "). Upgrade Dokimos.");
        }
        BaselineFile baseline = Json.read(json, BaselineFile.class);
        validate(baseline);
        return baseline;
    }

    /**
     * Reconstructs comparison-ready runs from a baseline. The reconstructed run is faithful for what
     * the comparison engine reads (item key + per-evaluator score and verdict); the model outputs,
     * reasons, and metrics the projection dropped are never consulted by the engine.
     *
     * @param baseline the baseline to reconstruct
     * @return one reconstructed run per run in the baseline
     */
    public static List<RunResult> toRunResults(BaselineFile baseline) {
        boolean byId = "dataset_item_id".equals(baseline.pairing());
        List<BaselineItem> items = new ArrayList<>(baseline.items());
        // Restore positional order so positions align with a candidate run built in dataset order.
        items.sort(byId ? Comparator.comparing(BaselineItem::key) : positionalKeyComparator());

        List<RunResult> runs = new ArrayList<>(baseline.runsPerItem());
        for (int run = 0; run < baseline.runsPerItem(); run++) {
            List<ItemResult> itemResults = new ArrayList<>(items.size());
            for (BaselineItem item : items) {
                List<EvalResult> evals = new ArrayList<>(item.evaluators().size());
                for (EvaluatorEntry ev : item.evaluators()) {
                    boolean single = ev.scores() == null;
                    if (single || run < ev.scores().size()) {
                        double score = single ? ev.score() : ev.scores().get(run);
                        boolean pass = single ? ev.pass() : ev.passes().get(run);
                        evals.add(new EvalResult(ev.name(), score, ev.threshold(), pass, "", Map.of()));
                    }
                }
                String anchor = item.input() != null ? item.input() : "";
                Example example = new Example(Map.of("input", anchor), Map.of(), Map.of(), byId ? item.key() : null);
                itemResults.add(new ItemResult(example, Map.of(), evals));
            }
            runs.add(new RunResult(run, itemResults));
        }
        return runs;
    }

    // --- internals ---

    private static void validate(BaselineFile baseline) {
        if (baseline.runsPerItem() < 1 || (baseline.formatVersion() == 1 && baseline.runsPerItem() != 1)) {
            throw new IllegalStateException("Version " + baseline.formatVersion()
                    + " baselines do not support runsPerItem=" + baseline.runsPerItem());
        }
        List<BaselineItem> items = baseline.items();
        if (items == null || items.isEmpty()) {
            throw new IllegalStateException("Baseline has no items");
        }
        boolean positional = !"dataset_item_id".equals(baseline.pairing());
        Set<String> seen = new HashSet<>();
        for (BaselineItem item : items) {
            if (item.key() == null || item.key().isBlank()) {
                throw new IllegalStateException("Baseline item has a blank key");
            }
            if (!seen.add(item.key())) {
                throw new IllegalStateException("Baseline has a duplicate item key: " + item.key());
            }
            // Positional keys are sorted by their numeric index; reject a malformed one here with a
            // clear, key-naming error rather than letting it surface as a raw NumberFormatException
            // deep in the sort comparator.
            if (positional) {
                positionalIndex(item.key());
            }
            if (item.evaluators() == null || item.evaluators().isEmpty()) {
                throw new IllegalStateException("Baseline item '" + item.key() + "' has no evaluators");
            }
            for (EvaluatorEntry ev : item.evaluators()) {
                if (ev.name() == null || ev.name().isBlank()) {
                    throw new IllegalStateException(
                            "Baseline item '" + item.key() + "' has an evaluator with a blank name");
                }
                if (baseline.runsPerItem() > 1
                        && (ev.scores() == null
                                || ev.passes() == null
                                || ev.scores().isEmpty()
                                || ev.scores().size() != ev.passes().size())) {
                    throw new IllegalStateException("Baseline item '" + item.key()
                            + "' has no score and verdict per run" + " for evaluator '" + ev.name() + "'");
                }
                if (ev.scores() != null
                        && Math.abs(ev.score()
                                        - ev.scores().stream()
                                                .mapToDouble(Double::doubleValue)
                                                .average()
                                                .orElseThrow())
                                > 1e-5) {
                    throw new IllegalStateException("Baseline item '" + item.key() + "' has a score for evaluator '"
                            + ev.name() + "' that is not the mean of its runs, for example after a merge conflict."
                            + " Write the baseline again.");
                }
            }
        }
    }

    private static void writeFile(Path path, String content) throws IOException {
        Path target = path.toAbsolutePath();
        Path dir = target.getParent();
        if (dir != null) {
            Files.createDirectories(dir);
        }
        // Temp file in the TARGET's own directory so the rename stays on one filesystem.
        Path tmp = Files.createTempFile(dir, ".baseline-", ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static boolean resolvePairById(List<RunResult> runs, GateConfig.Pairing pairing) {
        if (pairing == GateConfig.Pairing.POSITIONAL) {
            return false;
        }
        boolean allLinked = true;
        for (RunResult run : runs) {
            for (ItemResult item : run.itemResults()) {
                if (item.example().datasetItemId() == null) {
                    allLinked = false;
                    break;
                }
            }
            if (!allLinked) {
                break;
            }
        }
        if (pairing == GateConfig.Pairing.DATASET_ITEM_ID && !allLinked) {
            throw new IllegalStateException("pairing=DATASET_ITEM_ID requires every item to carry a datasetItemId");
        }
        return allLinked;
    }

    private static Comparator<BaselineItem> positionalKeyComparator() {
        return Comparator.comparingInt(item -> positionalIndex(item.key()));
    }

    private static int positionalIndex(String key) {
        if (key.startsWith(POSITIONAL_PREFIX)) {
            try {
                int index = Integer.parseInt(key.substring(POSITIONAL_PREFIX.length()));
                if (index >= 0) {
                    return index;
                }
            } catch (NumberFormatException ignored) {
                // Fall through to the uniform error below (empty, non-numeric, or overflowing suffix).
            }
        }
        throw new IllegalStateException(
                "Malformed positional baseline key '" + key + "'; expected '" + POSITIONAL_PREFIX + "<index>'");
    }

    private static double round6(double value) {
        return Math.round(value * PRECISION_SCALE) / PRECISION_SCALE;
    }

    private static String anchor(Example example) {
        String raw = example.input();
        if (raw == null) {
            raw = Json.writeCompact(canonicalize(example.inputs()));
        }
        String normalized = raw.trim().replaceAll("\\s+", " ");
        return normalized.length() > ANCHOR_MAX ? normalized.substring(0, ANCHOR_MAX) : normalized;
    }

    /** Recursively sorts map keys so the serialized anchor form is deterministic. */
    private static Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                sorted.put(String.valueOf(e.getKey()), canonicalize(e.getValue()));
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object o : list) {
                out.add(canonicalize(o));
            }
            return out;
        }
        return value;
    }

    private static String datasetName(ExperimentResult result) {
        Object name = result.metadata().get("dataset");
        if (name == null) {
            name = result.metadata().get("datasetName");
        }
        return name != null ? name.toString() : null;
    }

    /** Aggregates one item's observations across runs into a single projected entry. */
    private static final class ItemAgg {
        private final Example example;
        private final LinkedHashMap<String, EvalAgg> evaluators = new LinkedHashMap<>();

        ItemAgg(Example example) {
            this.example = example;
        }

        void add(ItemResult item) {
            // Evaluators that share a name count as one: the mean score, and a pass only if all passed.
            LinkedHashMap<String, List<EvalResult>> byName = new LinkedHashMap<>();
            for (EvalResult er : item.evalResults()) {
                byName.computeIfAbsent(er.name(), n -> new ArrayList<>()).add(er);
                EvalAgg ev = evaluators.computeIfAbsent(er.name(), n -> new EvalAgg());
                ev.scoreSum += er.score();
                ev.count++;
                if (er.success()) {
                    ev.successCount++;
                }
                if (ev.threshold == null) {
                    ev.threshold = er.threshold();
                }
            }
            byName.forEach((name, results) -> {
                EvalAgg ev = evaluators.get(name);
                ev.scores.add(round6(results.stream()
                        .mapToDouble(EvalResult::score)
                        .average()
                        .orElseThrow()));
                ev.passes.add(results.stream().allMatch(EvalResult::success));
            });
        }

        List<EvaluatorEntry> toEntries(String key, int runs) {
            if (evaluators.isEmpty()) {
                throw new IllegalStateException("Baseline item '" + key + "' has no evaluator results");
            }
            List<EvaluatorEntry> out = new ArrayList<>(evaluators.size());
            for (Map.Entry<String, EvalAgg> e : evaluators.entrySet()) {
                EvalAgg ev = e.getValue();
                double mean = round6(ev.scoreSum / ev.count);
                boolean pass = ev.successCount * 2 >= ev.count; // majority across runs; ties -> pass
                out.add(
                        runs > 1
                                ? new EvaluatorEntry(e.getKey(), mean, ev.threshold, pass, ev.scores, ev.passes)
                                : new EvaluatorEntry(e.getKey(), mean, ev.threshold, pass));
            }
            out.sort(Comparator.comparing(EvaluatorEntry::name));
            return out;
        }
    }

    private static final class EvalAgg {
        private double scoreSum;
        private int count;
        private int successCount;
        private Double threshold;
        private final List<Double> scores = new ArrayList<>();
        private final List<Boolean> passes = new ArrayList<>();
    }

    /**
     * Points to the log for the exceptions. Their messages can contain request details, so they are not part
     * of the failure message, which test reports publish. Only a project without a logger gets the first one
     * here, because nothing else would show it.
     */
    static String errorDetails(List<RunResult> runs) {
        return errorDetails(runs, LoggerFactory.getILoggerFactory() instanceof NOPLoggerFactory);
    }

    static String errorDetails(List<RunResult> runs, boolean noLogger) {
        String log = "\nThe log has the full exceptions. Fix the cause and re-run.";
        if (!noLogger) {
            return log;
        }
        return runs.stream()
                .flatMap(run -> run.itemResults().stream())
                .flatMap(item -> item.errors().stream())
                .findFirst()
                .map(e -> "\nFirst error: " + (e.evaluator() != null ? e.evaluator() : "task") + ": " + e.type() + ": "
                        + (e.message().length() > 500 ? e.message().substring(0, 500) + "..." : e.message())
                        + "\nAdd an SLF4J logger, such as slf4j-simple, to see all exceptions.")
                .orElse(log);
    }
}
