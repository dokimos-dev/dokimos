---
sidebar_position: 9
---

# Langfuse Integration

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

`LangfuseReporter` sends the results of your experiments to [Langfuse](https://langfuse.com). You run the evaluation in JUnit or in a main method as before, and compare the runs in the Langfuse UI.

:::caution Experimental
This module may change in any minor release. See [API stability](../api-stability).
:::

:::warning Your data leaves the machine
The reporter sends the inputs, outputs, expected outputs and metadata of each example to Langfuse, and also the reasons of the evaluators and the error messages. With Langfuse Cloud, this data goes to a third party. See [Leave out or redact data](#leave-out-or-redact-data).
:::

## Setup

You need Langfuse Cloud or your own server with Langfuse 4. We tested the versions 4.0.0 and 4.105.0.

Maven:

```xml
<dependency>
    <groupId>dev.dokimos</groupId>
    <artifactId>dokimos-langfuse</artifactId>
    <version>${dokimos.version}</version>
</dependency>
```

Gradle:

```groovy
implementation "dev.dokimos:dokimos-langfuse:${dokimosVersion}"
```

Create an API key in the settings of your Langfuse project, and set the same variables as for the Langfuse SDKs:

```bash
export LANGFUSE_BASE_URL='https://cloud.langfuse.com'
export LANGFUSE_PUBLIC_KEY='pk-lf-...'
export LANGFUSE_SECRET_KEY='sk-lf-...'
```

Langfuse Cloud has a different address for each region. Without `LANGFUSE_BASE_URL`, the reporter uses the EU region, as the Langfuse SDKs do.

## Send an experiment

Create the reporter and pass it to the experiment:

<Tabs groupId="language">
  <TabItem value="java" label="Java" default>

```java
import dev.dokimos.core.Dataset;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.ExperimentResult;
import dev.dokimos.core.evaluators.ExactMatchEvaluator;
import dev.dokimos.langfuse.LangfuseReporter;
import java.util.Map;

Dataset dataset = Dataset.builder()
    .name("capitals")
    .addExample(Example.of("What is the capital of France?", "Paris"))
    .build();

try (LangfuseReporter reporter = LangfuseReporter.fromEnvironment()) {
    ExperimentResult result = Experiment.builder()
        .name("capitals")
        .dataset(dataset)
        .task(example -> Map.of("output", "Paris")) // call your application here
        .evaluator(ExactMatchEvaluator.builder().build())
        .metadata(Map.of("model", "gpt-5.4-mini"))
        .reporter(reporter)
        .build()
        .run();
}
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
import dev.dokimos.core.Dataset
import dev.dokimos.core.Example
import dev.dokimos.core.evaluators.ExactMatchEvaluator
import dev.dokimos.kotlin.dsl.experiment
import dev.dokimos.langfuse.LangfuseReporter

val capitals = Dataset.builder()
    .name("capitals")
    .addExample(Example.of("What is the capital of France?", "Paris"))
    .build()

LangfuseReporter.fromEnvironment().use { langfuse ->
    experiment {
        name = "capitals"
        dataset(capitals)
        task { mapOf("output" to "Paris") } // call your application here
        evaluators { evaluator(ExactMatchEvaluator.builder().build()) }
        reporter = langfuse
    }.run()
}
```

  </TabItem>
</Tabs>

Then open **Experiments** in Langfuse. Select two runs to compare them example by example.

You can also set the values in code:

```java
LangfuseReporter reporter = LangfuseReporter.builder()
    .baseUrl("https://langfuse.example.com")
    .publicKey(publicKey)
    .secretKey(secretKey)
    .environment("ci")
    .build();
```

In JUnit tests with `@DatasetSource`, use the reporter in a field with `@DatasetReporter`. See [Report real outputs to a server](./junit#report-real-outputs-to-a-server).

## What you see in Langfuse

| Dokimos | Langfuse |
|---|---|
| A run | An experiment. Its name is the experiment name and the start time. With `runs(3)`, you get three experiments. |
| An example | An item with its own trace. The trace has one span with the input, the output and the expected output. |
| The result of an evaluator | A numeric score. The comment is the reason. The metadata holds the threshold, whether the evaluator passed and whether a lower score is better. |
| All evaluators passed | The score `passed`, which is true or false |
| The task or an evaluator threw | The item has the level `ERROR` and the message. It gets no `passed` score, and evaluators that threw get no score. |
| Token counts, cost and latency | The usage, cost and latency of the item, if your task [measures them](../evaluation/experiments#recording-tokens-cost-and-latency) |
| A run that stopped with an error, or a JUnit test with a failed example | The score `run_status` with the value `FAILED` on the experiment |

If two evaluators have the same name, the second one becomes `Name (2)`.

Langfuse compares items by their id. The id is the `datasetItemId` of the example. Without one, the reporter calculates it from the inputs, so an example keeps its id until you change its inputs.

### Link a dataset in Langfuse

To link the results to a dataset that you manage in Langfuse, set the id of the dataset on the reporter, and the id of the Langfuse item on each example:

```java
LangfuseReporter reporter = LangfuseReporter.builder()
    .baseUrl("https://langfuse.example.com")
    .publicKey(publicKey)
    .secretKey(secretKey)
    .datasetId("<id of the Langfuse dataset>")
    .build();

Example example = Example.builder()
    .input("input", "What is the capital of France?")
    .expectedOutput("output", "Paris")
    .datasetItemId("<id of the Langfuse dataset item>")
    .build();
```

## Leave out or redact data

To send only the scores, turn the content off:

```java
LangfuseReporter reporter = LangfuseReporter.builder()
    .baseUrl("https://langfuse.example.com")
    .publicKey(publicKey)
    .secretKey(secretKey)
    .includeContent(false)
    .build();
```

Langfuse then gets the names and scores of the evaluators, the types of the errors, the token counts, the cost and the latency. The inputs, outputs, expected outputs, item metadata, reasons and error messages stay out.

To send a changed version of the content, pass a function. The result of the experiment keeps the original:

```java
LangfuseReporter reporter = LangfuseReporter.builder()
    .baseUrl("https://langfuse.example.com")
    .publicKey(publicKey)
    .secretKey(secretKey)
    .redact(item -> new ItemResult(
        Example.of(mask(item.example().input()), mask(item.example().expectedOutput())),
        Map.of("output", mask(String.valueOf(item.actualOutputs().get("output")))),
        item.evalResults().stream()
            .map(result -> new EvalResult(
                result.name(), result.score(), result.threshold(), result.success(),
                null, Map.of(), result.lowerIsBetter()))
            .toList(),
        item.metrics(),
        item.errors().stream()
            .map(error -> new ItemError(error.evaluator(), error.type(), null))
            .toList()))
    .build();
```

A judge often quotes the answer in its reason, and an exception can quote the input. This function removes both. If the function throws, the item is not sent.

:::note
Both options still send the name and the metadata of the experiment. They also send the item id, which is a SHA-256 hash of the original inputs. If someone could guess an input, such as a phone number, they could check the guess against the hash. Set a `datasetItemId` on the examples to avoid that.
:::

## When Langfuse is not available

A problem with Langfuse never fails your evaluation. The reporter sends the results in the background, up to 50 items at a time. It repeats a request up to three times if Langfuse is down, too slow or limits the requests. After that, it logs a warning and drops the results.

At the end of each run, the experiment waits up to 30 seconds for the results to arrive. Change this with `flushTimeout`. To fail a build when results are missing, check the count after the run:

```java
assertEquals(0, reporter.getFailedItemCount());
```

If the log says `HTTP 401`, check that the keys belong to a project at the address in `LANGFUSE_BASE_URL`.

## Limits

- The trace holds one span per item. The model and tool calls of your application are not part of it.
- Without a measured latency, Langfuse shows a latency of zero.
- When examples run in parallel, the experiment reports them after the last one finished, so they all have about the same end time.
- We did not test Langfuse 3.
