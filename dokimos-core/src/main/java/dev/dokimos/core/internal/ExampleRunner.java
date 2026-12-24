package dev.dokimos.core.internal;

import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.ItemResult;
import java.util.List;
import java.util.function.BiFunction;

/**
 * Lets the regression gate run single examples of an experiment without a public method on {@link
 * Experiment}, which registers itself here when its class is loaded.
 */
public final class ExampleRunner {

    private static volatile BiFunction<Experiment, List<Example>, List<ItemResult>> runner;

    private ExampleRunner() {}

    /**
     * Called once by {@link Experiment}.
     *
     * @param runner runs examples of an experiment
     */
    public static void register(BiFunction<Experiment, List<Example>, List<ItemResult>> runner) {
        ExampleRunner.runner = runner;
    }

    /**
     * Runs the given examples with the task and the evaluators of the experiment.
     *
     * @param experiment the experiment
     * @param examples the examples to run
     * @return one result per example, in the same order
     */
    public static List<ItemResult> run(Experiment experiment, List<Example> examples) {
        return runner.apply(experiment, examples);
    }
}
