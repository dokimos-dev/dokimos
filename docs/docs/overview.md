---
sidebar_position: 1
title: "What is Dokimos? LLM evaluation for Java and Kotlin"
sidebar_label: "Overview"
description: "Dokimos is an open-source LLM and agent evaluation framework for Java and Kotlin. Score answers and tool calls, run evals in JUnit, and catch regressions in CI."
---

import AgentPrompt from '@site/src/components/AgentPrompt';
import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

# Dokimos Overview

Dokimos is an open-source evaluation framework for LLM applications and AI agents in Java and Kotlin. It runs your app on example inputs and scores the answers and tool calls, so you know when a prompt or model change made things better or worse.

It works with Spring AI, Spring AI Alibaba, LangChain4j, Koog, Google ADK, Embabel, the OpenAI Java SDK, or any other client, and it helps you:

1. Build and manage datasets in code, from files, or with custom sources
2. Run experiments with built-in evaluators, or your own custom evaluators
3. Evaluate AI agents, including their tool calls and execution traces
4. Capture per-call cost, tokens, and latency and roll them up per run
5. Work with typed, structured data end to end, from task output to evaluator
6. Run evals in a test-driven way with JUnit parameterized tests
7. Track experiment results over time with an optional server and web UI

Dokimos is framework agnostic. The core depends on no AI framework, so it works with any LLM client, or none at all. The modules for these frameworks are thin, optional bridges that capture a run in one line. You never need them to use Dokimos.

If you know DeepEval or Ragas from Python, or want to see other tools for the JVM, read the [comparison](./comparison).

## See it run

Here is a complete experiment. It runs your LLM application against three examples, scores each answer with an LLM judge, and prints the pass rate.

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
import dev.dokimos.core.*;
import dev.dokimos.core.evaluators.LLMJudgeEvaluator;
import java.util.List;
import java.util.Map;

// 1. Build a dataset.
Dataset dataset = Dataset.builder()
    .name("Product Support Questions")
    .addExample(Example.of(
        "How do I reset my password?",
        "Click 'Forgot Password' on the login page and follow the email instructions"
    ))
    .addExample(Example.of(
        "Where can I track my order?",
        "Go to your account dashboard and click on 'Order History'"
    ))
    .addExample(Example.of(
        "What payment methods do you accept?",
        "We accept credit cards, PayPal, and bank transfers"
    ))
    .build();

// 2. Define the task that calls your application.
Task task = example -> {
    String answer = customerSupportBot.generateAnswer(example.input());
    return Map.of("output", answer);
};

// 3. Wrap the model that grades the answers.
JudgeLM judge = prompt -> judgeModel.chat(prompt);

// 4. Pick evaluators.
List<Evaluator> evaluators = List.of(
    LLMJudgeEvaluator.builder()
        .name("Answer Quality")
        .criteria("Is the answer helpful and accurate?")
        .judge(judge)
        .threshold(0.8)
        .build()
);

// 5. Run the experiment.
ExperimentResult result = Experiment.builder()
    .name("QA Evaluation")
    .dataset(dataset)
    .task(task)
    .evaluators(evaluators)
    .build()
    .run();

// 6. Read the results.
System.out.println("Pass rate: " + String.format("%.2f%%", result.passRate() * 100));
System.out.println("Total examples: " + result.totalCount());
System.out.println("Passed: " + result.passCount());
System.out.println("Failed: " + result.failCount());
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
import dev.dokimos.core.JudgeLM
import dev.dokimos.kotlin.dsl.dataset
import dev.dokimos.kotlin.dsl.experiment
import dev.dokimos.kotlin.dsl.llmJudge
import dev.dokimos.kotlin.dsl.task

// 1. Build a dataset.
val dataset = dataset {
    name = "Product Support Questions"
    example {
        input = "How do I reset my password?"
        expected = "Click 'Forgot Password' on the login page and follow the email instructions"
    }
    example {
        input = "Where can I track my order?"
        expected = "Go to your account dashboard and click on 'Order History'"
    }
    example {
        input = "What payment methods do you accept?"
        expected = "We accept credit cards, PayPal, and bank transfers"
    }
}

// 2. Define the task that calls your application.
val task = task { example ->
    val answer = customerSupportBot.generateAnswer(example.input())
    mapOf("output" to answer)
}

// 3. Wrap the model that grades the answers.
val judge = JudgeLM { prompt -> judgeModel.chat(prompt) }

// 4. Run the experiment with an LLM judge.
val result = experiment {
    name = "QA Evaluation"
    dataset(dataset)
    task(task)
    evaluators {
        llmJudge(judge) {
            name = "Answer Quality"
            criteria = "Is the answer helpful and accurate?"
            threshold = 0.8
        }
    }
}.run()

// 5. Read the results.
println("Pass rate: %.2f%%".format(result.passRate() * 100))
println("Total examples: ${result.totalCount()}")
println("Passed: ${result.passCount()}")
println("Failed: ${result.failCount()}")
```

  </TabItem>
</Tabs>

Want the full walkthrough, from adding the dependency to running this in a test? Read the **[Quickstart](./getting-started/quickstart)**.

To see what you can build, explore the [examples module](https://github.com/dokimos-dev/dokimos/tree/master/dokimos-examples).

## Using a coding agent?

Paste this prompt to get a first eval written against your own code.

<AgentPrompt />

## Structured and typed data

A task can return a real domain object, such as a record, a POJO, or a list. Dokimos compares it structurally, so numbers compare by value and formatting and key order do not count. You read it back type-safely in custom evaluators, LLM judges, tool-call results, and metadata. See the **[Structured and Typed Data](./evaluation/structured-typed-data.md)** guide for the whole pipeline in one place.

## Evaluation with the server

With the optional **[server](./server/overview)**, you can track quality over time and evaluate production traces. You can:

- Hold datasets on the server and pin tests to a version with [server datasets](./server/datasets).
- Fail a build when a run regresses against its baseline with the [CI regression gate](./server/ci-gate).
- Score runs and traces with the [server LLM judge](./server/llm-judge).
- Evaluate [production traces](./server/traces) online as they arrive.
- Get a webhook on a quality drop with [regression alerting](./server/alerting).
- Turn the items evaluators got wrong into new dataset versions through [review and curation](./server/curation).

See the [server overview](./server/overview) for how the pieces fit together.

## For AI agents

Point a coding agent at the machine-readable docs. [llms.txt](https://dokimos.dev/llms.txt) indexes the documentation, and [llms-full.txt](https://dokimos.dev/llms-full.txt) is the whole thing in one file. Every page also has a Markdown version, linked from its footer under "For AI agents".

## Roadmap {#whats-next}

These topics come next. The order can change, and there are no fixed dates:

- **Stable APIs**: Make the modules and features that are still [experimental](./api-stability#experimental-parts) stable, such as Google ADK, MCP servers and simulated users.
- **New framework versions**: Support new major versions of Spring AI, LangChain4j, Google ADK, Koog and Embabel.
- **Clearer failure messages**: Show why a check failed, without debugging the test.
- **Kotlin**: More examples for Kotlin and the Gradle Kotlin DSL in the documentation.

A command line tool and more extension points, for example for storage, are ideas without a plan. If you need one of them, or something else, [open an issue](https://github.com/dokimos-dev/dokimos/issues).

If you want to contribute, look for issues marked [contributions-welcome](https://github.com/dokimos-dev/dokimos/labels/contributions-welcome). The [changelog](./changelog) lists what was released.
