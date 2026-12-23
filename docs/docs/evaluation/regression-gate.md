---
sidebar_position: 8
title: Regression gate (server-free)
---

# Regression gate (server-free)

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';
import ThemedImage from '@theme/ThemedImage';

Run your evals as a test and fail the build when quality drops. You commit a baseline next to your test, and on every run the gate compares the fresh result against it and throws on a real regression. No server, no account, no API key for the gate itself. The failing test is the gate, and it fires the same way locally and in CI.

This is eval-driven development: a quality change shows up as a red build on the PR that caused it, the same place a broken unit test does.

![The eval gate as a JUnit test: a clean run passes, a quality drop fails with the regressed cases, then re-running with the update flag re-baselines](/img/regression-gate-terminal.svg)

## Quickstart

Build an experiment and assert that it has not regressed against a named baseline. The gate runs the experiment for you.

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
import dev.dokimos.core.*;
import dev.dokimos.core.evaluators.ExactMatchEvaluator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RegressionGateTest {

    @Test
    void noRegression() {
        Dataset dataset = Dataset.builder()
            .name("QA")
            .addExample(Example.of("What is 2+2?", "4"))
            .addExample(Example.of("Capital of France?", "Paris"))
            .build();

        Task task = example -> Map.of("output", myBot.answer(example.input()));

        Evaluator exactMatch = ExactMatchEvaluator.builder()
            .name("Exact Match")
            .threshold(1.0)
            .build();

        Experiment experiment = Experiment.builder()
            .name("rag")              // resolves the baseline file name
            .dataset(dataset)
            .task(task)
            .evaluators(List.of(exactMatch))
            .build();

        // The gate. Throws on a regression; the baseline is src/test/resources/dokimos/baselines/rag.json
        Assertions.assertNoRegression(experiment, "rag");
    }
}
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
import dev.dokimos.kotlin.core.assertNoRegression
import dev.dokimos.kotlin.dsl.dataset
import dev.dokimos.kotlin.dsl.evaluators
import dev.dokimos.kotlin.dsl.exactMatch
import dev.dokimos.kotlin.dsl.experiment
import dev.dokimos.kotlin.dsl.task
import org.junit.jupiter.api.Test

class RegressionGateTest {

    @Test
    fun noRegression() {
        experiment {
            name = "rag"
            dataset {
                name = "QA"
                example { input = "What is 2+2?"; expected = "4" }
                example { input = "Capital of France?"; expected = "Paris" }
            }
            task { example -> mapOf("output" to myBot.answer(example.input())) }
            evaluators { exactMatch { name = "Exact Match"; threshold = 1.0 } }
        }.assertNoRegression("rag")
    }
}
```

  </TabItem>
</Tabs>

`assertNoRegression` returns the `ExperimentResult`, for example to export it. If you already ran the experiment, you can pass the result instead. The gate then cannot run anything again, so [one changed judgement](#rechecking-a-single-drop) fails the build.

`assertNoRegression(experiment)` (no name) resolves the baseline from the experiment name; the explicit name above is the same thing spelled out. Both throw `IllegalArgumentException` if the experiment is unnamed, because two unnamed experiments would collide on one baseline file. To put the baseline somewhere else, pass a `Path` instead of a name.

:::note Working directory

The logical-name overload resolves `src/test/resources/dokimos/baselines/<name>.json` relative to the test JVM's working directory. Under Maven Surefire that is the module directory, so the path resolves correctly. If your runner starts the test JVM somewhere else, pass the `Path` overload (`assertNoRegression(experiment, Path)`) to make the location explicit.

:::

### First run scaffolds the baseline

There is no baseline yet, so the first **local** run writes one and passes:

```
Baseline created at .../src/test/resources/dokimos/baselines/rag.json. Commit it so the gate compares against it from now on.
```

The new file shows up in your `git status` and your PR diff. Review it and commit it like any other test fixture. From the next run on, the gate compares against it and stays green until quality actually changes.

A **CI** run with no committed baseline does not write one (the checkout is ephemeral, so the write would be lost); it reports `NO_BASELINE` and passes with a warning, measuring nothing. Create and commit the baseline locally first.

Prefer a red build until the baseline is reviewed? Set `bootstrapPasses(false)` and the first run still writes the file but fails once (`Review and commit it, then re-run.`), the strict approval-test stance where an unreviewed baseline never quietly becomes the source of truth. See [Configuration](#configuration).

## The baseline file

The baseline lives at `src/test/resources/dokimos/baselines/<name>.json`, committed to git alongside the test.

It is a stable projection of a run, not a dump of one. It records exactly what the comparison reads (a per-item key plus each evaluator's score, threshold, and pass/fail) and excludes model outputs, judge prose, and call metrics. The file changes only when measured quality changes, so a git diff shows the regression and nothing else.

```json
{
  "formatVersion" : 1,
  "experiment" : "rag",
  "dataset" : {
    "itemCount" : 2
  },
  "pairing" : "positional",
  "runsPerItem" : 1,
  "items" : [ {
    "key" : "item-0",
    "input" : "What is 2+2?",
    "evaluators" : [ {
      "name" : "Exact Match",
      "score" : 1.0,
      "threshold" : 1.0,
      "pass" : true
    } ]
  } ],
  "provenance" : { }
}
```

The `dataset` summary and the `provenance` block (Dokimos version and judge model/temperature, when known) are advisory; the comparison reads neither. They round out what a real committed file looks like.

### Re-baseline an intended change

When a change moves scores on purpose, accept it by regenerating the file. Re-run with the environment variable set, then commit the updated baseline:

```bash
DOKIMOS_UPDATE_BASELINE=true mvn test
```

The `-Ddokimos.updateBaseline=true` system property does the same thing, but the env var is the one to reach for. `-D` does not always reach the test JVM under Gradle or the IntelliJ runner. The FAIL message prints this exact command, so you never have to remember it.

## How the gate decides

The gate reports one of five results:

| Status | Meaning | The test |
| --- | --- | --- |
| `PASS` | No regression found. | passes |
| `FAIL` | Something got worse, or an evaluator from the baseline is missing. | fails |
| `ERROR` | [Items crashed](#when-items-crash), so the gate cannot tell. | fails |
| `INCONCLUSIVE` | A score dropped, but there are [too few items](#when-there-are-too-few-items) to tell whether the drop is real. | passes |
| `NO_BASELINE` | There is no baseline to compare with yet. | passes |

You can change what `ERROR` and `INCONCLUSIVE` do to the test in the [configuration](#configuration).

A regression is found by either of two guards:

1. **Broad regression.** A significance test (McNemar for pass/fail, a paired permutation test with a bootstrap interval otherwise) flags a real aggregate pass-rate drop or a significantly regressed evaluator. Random changes on a few items do not clear this test.
2. **Localized-severe regression.** Any single item whose worst per-evaluator score drop exceeds `severityMargin` (default 0.15) counts, even on a dataset too small for the significance test to react. This catches the one case that broke hard.

### Rechecking a single drop

If a single example scores much lower, the gate runs it again and fails only if the drop repeats. A judge can score the same answer differently, and an agent can answer the same question differently, so one low score is not yet a regression.

The recheck runs both the task and the evaluators, as many times as the first measurement (`runs(...)`). A drop is confirmed if the new score is again more than `severityMargin` below the baseline. Drops that do not repeat are listed as not confirmed.

The gate does not recheck when something else already fails it, such as the first guard, or when you pass an `ExperimentResult` instead of the `Experiment`.

This table shows how often the gate failed in a simulation with 20 examples, where every example is equally stable and the baseline has no unlucky scores:

| App | Without the recheck | With the recheck |
| --- | --- | --- |
| Unchanged, the judge is wrong 2% of the time | 33% | 1% |
| Unchanged, exact match, the agent slips 2% of the time | 33% | 1% |
| One example always broken, exact match | 100% | 100% |
| One example broken half the time, exact match | 50% | 24% |

Real apps are less even. Often a few examples are unstable, for example because the question is ambiguous or the judge is unsure about the answer, and all others are steady. An unstable example can score low twice in a row, so the recheck does not prevent every false alarm. If the same example keeps failing without a change, make its question, its expected answer or the judge's criteria clearer.

As the last row shows, the gate catches an example that breaks only some of the time less often. To fail on the first drop, pass the `ExperimentResult`:

```java
Assertions.assertNoRegression(experiment.run(), "rag");
```

A [Dokimos server](../server/ci-gate.md) receives only the first measurement, so it can still show a drop that the gate did not confirm.

### When there are too few items

With few items, or with scores that vary a lot, a real drop can look the same as noise. For example, no drop on fewer than six items can be significant, even if every score fell.

If neither guard fires but the mean score of an evaluator dropped by at least 0.05, the status is `INCONCLUSIVE`. The test passes, and the log and the pull request comment show the drop and roughly how many items you need at least:

```
Judge 0.9→0.76 on 5 item(s). It takes at least about 6 items to show a drop of this size.
```

Add examples to the dataset to find out. If the scores vary a lot and you have at least six items, averaging several runs with `runs(...)` can help too. To fail the test instead, set `onInconclusive(FAIL)`.

### When items crash

A crash says nothing about quality. If the task or an evaluator throws for an item, for example because the model provider is down, the gate leaves that item out of the comparison and decides on the others:

- If another item regressed, the gate fails as usual.
- Otherwise the status is `ERROR`. The test fails, and the message lists the items that crashed instead of a quality drop.

Fix the cause and run the test again. The gate also refuses to write a baseline from a run with errors, because that would record the outage.

To let the other items decide, set `onErroredItems(WARN)`. The gate then passes with a warning. If no item is left to compare, it still reports `ERROR`.

The verdict file and the pull request comment name the exception type but not its message, which can contain request details. The full exception is in the test log.

### Keep the scores stable

The gate is only as stable as the scores it compares. The recheck handles a rare slip, but a judge that is often wrong still causes false alarms. These steps help:

- Set the judge's temperature to 0 if the model supports it. This reduces the variation but does not remove it.
- Use a dated model snapshot instead of an alias. An alias can switch to a new model, which moves the scores although your code did not change.
- Keep the set of evaluators fixed. If you add or remove one, write a new baseline, because the overall pass rate then means something else.
- Give the judge one expected answer per example and criteria that leave little room for opinion.
- If you use `runs(...)`, raise `severityMargin` as well. With pass/fail scores and `runs(3)`, a single different run moves the average of an example by 0.33, which is more than the default margin of 0.15.

Evaluators such as `ExactMatchEvaluator` always score the same answer the same way. Their scores still vary if your app answers differently each time.

## Configuration

The defaults are tuned for an LLM-judge gate and need no configuration to start. To change them, build a `GateConfig` and pass it as the last argument to `assertNoRegression`.

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
import dev.dokimos.core.gate.GateConfig;

GateConfig config = GateConfig.builder()
    .severityMargin(0.10)                              // stricter single-item drop guard
    .pairing(GateConfig.Pairing.DATASET_ITEM_ID)       // pair strictly by id
    .bootstrapPasses(false)                            // fail once until the baseline is reviewed
    .build();

Assertions.assertNoRegression(experiment, "rag", config);
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
experiment.assertNoRegression("rag") {
    severityMargin = 0.10                              // stricter single-item drop guard
    pairing = GateConfig.Pairing.DATASET_ITEM_ID       // pair strictly by id
    bootstrapPasses = false                            // fail once until the baseline is reviewed
}
```

  </TabItem>
</Tabs>

The block overload builds a `GateConfig` inline via the `dev.dokimos.kotlin.dsl.gate.gateConfig` DSL, starting from `GateConfig.defaults()` so unset properties keep their core defaults. Use `dev.dokimos.kotlin.dsl.gate.gateConfig { ... }` directly when you want a standalone `GateConfig` — for example to reuse across several `assertNoRegression` calls, or to pass to `RegressionGate.evaluate(...)`.

| Option | Default | What it controls |
| --- | --- | --- |
| `bootstrapPasses` | `true` | First local run with no baseline writes the file and passes. Set `false` to write it but fail once until you review and commit it (the strict approval-test stance). |
| `severityMargin` | `0.15` | Guard 2. Any single item whose worst per-evaluator score drops by more than this fails the gate, even on a dataset too small for the significance test to react. See [Rechecking a single drop](#rechecking-a-single-drop). |
| `pairing` | `AUTO` | How baseline and candidate items are matched. `AUTO` pairs by `id` when every item carries one, else by position; `POSITIONAL` always pairs by position; `DATASET_ITEM_ID` always pairs by id and fails if any item lacks one. |
| `failOnRegression` | `true` | Whether a significant regression fails the gate. Set `false` to record a regression without failing the build. Removed evaluators, crashed items and inconclusive drops have their own options below. |
| `failOnRemovedItems` | `false` | Whether an item present in the baseline but absent from the candidate fails the gate. |
| `onRemovedEvaluator` | `FAIL` | What happens when an evaluator in the baseline is missing from the candidate. `FAIL`, because a dropped evaluator is indistinguishable from hiding a regression; `WARN` to allow it. |
| `onErroredItems` | `FAIL` | What happens when the task or an evaluator throws for an item. `FAIL` reports `ERROR` and fails the test; `WARN` decides on the other items. See [When items crash](#when-items-crash). |
| `onInconclusive` | `WARN` | What happens when a score dropped but there are too few items to tell. `WARN` passes and says what is missing; `FAIL` fails the test. See [When there are too few items](#when-there-are-too-few-items). |
| `alpha` | `0.05` | Significance level for the McNemar and permutation tests. Lower is more conservative, so fewer changes are called regressions. |
| `seed` | `42` | RNG seed for the permutation and bootstrap tests, pinned so a verdict is reproducible run to run. |
| `permutationIterations` | `10000` | Permutation-test iteration count (guard 1, non-binary scores). |
| `bootstrapIterations` | `10000` | Bootstrap confidence-interval iteration count (guard 1). |
| `updateBaseline` | `false` | Overwrite the baseline from this run and pass. Usually set out of band with `DOKIMOS_UPDATE_BASELINE=true` (see [Re-baseline an intended change](#re-baseline-an-intended-change)) rather than in code. |

## Stable ids for evolving datasets

Without ids, the gate pairs baseline and candidate items by position, so inserting or reordering a row shifts every later item and blows up the diff.

Give each example a stable `id` and the gate pairs by id instead. Inserting, reordering, or removing rows keeps the diff scoped to the item that actually changed. A JSON or JSONL example carries a top-level `"id"`; a CSV adds an `id` column.

```json
{ "id": "qa-001", "input": "What is 2+2?", "expectedOutput": "4" }
```

```csv
id,input,expectedOutput
qa-001,What is 2+2?,4
```

## In CI

The loop is: run the gate test (it throws on a regression), then report the verdict, even when the build failed. Drop this PR-triggered job into your workflow:

```yaml
eval-gate:
  name: Eval Gate (server-free)
  runs-on: ubuntu-latest
  if: github.event_name == 'pull_request'
  permissions:
    contents: read
    pull-requests: write

  steps:
    - uses: actions/checkout@v4

    - name: Set up JDK 17
      uses: actions/setup-java@v4
      with:
        java-version: '17'
        distribution: 'temurin'
        cache: 'maven'

    # A real regression fails this step. The report step still runs (if: always()),
    # and the gate writes a per-baseline verdict file before throwing, so the verdict is always available.
    - name: Run eval gate
      run: mvn -B test -Dtest=RegressionGateTest

    - name: Report gate verdict
      if: always()
      uses: dokimos-dev/dokimos/.github/actions/eval-gate-report@v0
      with:
        verdict-dir: target/dokimos
```

`RegressionGateTest` and the single-module `mvn test` are placeholders. Point `-Dtest` at your own gate test and adjust the build for your module layout.

The `if: always()` on the report step is the load-bearing part. The gate writes a per-baseline verdict JSON under `target/dokimos` *before* it throws, so the report step posts the sticky PR comment after a failing build. Without `always()`, the one run you most want explained would post nothing. The action renders every verdict file in the directory, so one job can gate several baselines. The comment shows the pass-rate move and the regressed cases, and updates in place on each push instead of stacking up.

<div style={{maxWidth: '560px'}}>
  <ThemedImage
    alt="The eval gate's comment on a pull request: a failing run posts the pass-rate move, the significance flag, and the regressed cases"
    sources={{
      light: '/img/eval-gate-pr-comment-light.png',
      dark: '/img/eval-gate-pr-comment-dark.png',
    }}
  />
</div>

**Not on GitHub?** A failing `mvn test` is the gate on every runner: GitLab, Jenkins, Gradle, local. The verdict JSON lands under `target/dokimos`, one file per baseline (named for the baseline stem), if you want to render it yourself.

**Cost.** The candidate re-runs the eval on every push, so an LLM-judge gate costs tokens each time. Path-filter the workflow to PRs that touch datasets, prompts, model config, or the code under test. There is nothing to regress when only docs changed. Deterministic evaluators are free, so a gate built on those can run on every push.

## Server-based gate

Already running the Dokimos server? It offers the same gate as an HTTP endpoint that picks the baseline run for you and branches CI on a single `passed` boolean, with no committed baseline file to maintain. See [CI regression gate](../server/ci-gate.md). The server-free gate on this page is the right fit when you want the baseline in git and the gate to run as an ordinary test with no extra infrastructure.
