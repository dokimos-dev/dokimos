<p align="center">
  <img src="https://raw.githubusercontent.com/dokimos-dev/dokimos/master/docs/static/img/logo.jpeg" alt="Dokimos logo" width="120">
</p>

<h1 align="center">Dokimos</h1>

<p align="center">
  <strong>The LLM and agent evaluation framework for Java and Kotlin</strong>
</p>

<p align="center">
  <a href="https://dokimos.dev/getting-started/quickstart">Quickstart</a> •
  <a href="https://dokimos.dev/evaluation/agent-evaluation">Agent evaluation</a> •
  <a href="https://dokimos.dev/overview">Docs</a> •
  <a href="./dokimos-examples">Examples</a> •
  <a href="https://dokimos.dev/comparison">Comparison</a>
</p>

<p align="center">
  <a href="https://central.sonatype.com/artifact/dev.dokimos/dokimos-core"><img src="https://img.shields.io/maven-central/v/dev.dokimos/dokimos-core?label=Maven%20Central" alt="Maven Central"></a>
  <a href="https://github.com/dokimos-dev/dokimos/actions"><img src="https://img.shields.io/github/actions/workflow/status/dokimos-dev/dokimos/ci.yml?branch=master" alt="Build Status"></a>
  <a href="https://opensource.org/licenses/MIT"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License"></a>
  <a href="https://www.oracle.com/java/"><img src="https://img.shields.io/badge/Java-17%2B-orange" alt="Java 17+"></a>
</p>

Dokimos is an evaluation framework for LLM applications and AI agents in Java and Kotlin. It helps you evaluate responses and tool calls, track quality over time, and catch regressions before they reach production.

It integrates with **JUnit**, **Spring AI**, **Spring AI Alibaba**, **LangChain4j**, **Google ADK**, **Koog**, **Embabel** and the **OpenAI Java SDK**, so you can run evaluations as part of your existing test suite and CI/CD pipeline. It also works with any other LLM client.

## Why Dokimos?

- **JUnit integration**: Run evaluations as parameterized tests in your existing test suite.
- **Agent evaluation**: Validate tool calls, arguments and trajectories, and score task completion.
- **RAG evaluation**: Measure faithfulness, hallucination, contextual relevance, precision and recall.
- **LLM as a judge**: Score responses against your own criteria, with any model as the judge.
- **Regression gate**: Commit a baseline and fail the build when quality drops. The gate runs suspicious examples again, so that a noisy judge rarely breaks your build.
- **Multi-turn conversations**: Evaluate whole conversations. Simulate users and generate datasets from the results (experimental).
- **Cost and latency tracking**: Record tokens, cost and latency per call. You supply the prices.
- **Kotlin DSL**: Define datasets, evaluators and experiments in idiomatic Kotlin.
- **Extensible**: Extend `BaseEvaluator` to add your own metrics.
- **No infrastructure**: Dokimos is a library. The [server](https://dokimos.dev/server/overview) with a web UI is optional.

## Quick Start

Dokimos requires Java 17 or later. Add the JUnit module and the module for your framework:

```xml
<dependency>
    <groupId>dev.dokimos</groupId>
    <artifactId>dokimos-junit</artifactId>
    <version>1.5.0</version>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>dev.dokimos</groupId>
    <artifactId>dokimos-spring-ai</artifactId>
    <version>1.5.0</version>
    <scope>test</scope>
</dependency>
```

The Kotlin examples also need `dokimos-kotlin`. For Gradle, see the [installation guide](https://dokimos.dev/getting-started/installation). To run an evaluation without an API key, follow the [quickstart](https://dokimos.dev/getting-started/quickstart).

### Evaluate responses

Use `@DatasetSource` to run an evaluator on every example of a dataset:

#### Java

```java
Evaluator correctness = LLMJudgeEvaluator.builder()
    .name("Correctness")
    .criteria("Is the actual output factually consistent with the expected output?")
    .evaluationParams(List.of(INPUT, EXPECTED_OUTPUT, ACTUAL_OUTPUT))
    .judge(SpringAiSupport.asJudge(chatModel))
    .build();

@ParameterizedTest
@DatasetSource("classpath:datasets/support.json")
void answersSupportQuestions(Example example) {
    String response = assistant.chat(example.input());

    assertEval(example.toTestCase(response), correctness);
}
```

#### Kotlin

```kotlin
val correctness = llmJudge(SpringAiSupport.asJudge(chatModel)) {
    name = "Correctness"
    criteria = "Is the actual output factually consistent with the expected output?"
    params(INPUT, EXPECTED_OUTPUT, ACTUAL_OUTPUT)
}

@ParameterizedTest
@DatasetSource("classpath:datasets/support.json")
fun answersSupportQuestions(example: Example) {
    val response = assistant.chat(example.input())

    assertEval(example.toTestCase(response), correctness)
}
```

### Evaluate an agent

Record an agent run as a trace and compare its tool calls with the expected ones. This evaluator is deterministic and does not call a judge.

#### Java

```java
@Test
void refundsOrder() {
    String input = "Please refund order 1001.";
    AgentTrace trace = SpringAiSupport.toAgentTrace(chatClient, input);

    EvalTestCase testCase = EvalTestCase.builder()
        .input(input)
        .actualOutputs(trace.toOutputMap())
        .expectedOutput("toolCalls", List.of(ToolCall.of("refundOrder", Map.of("orderId", "1001"))))
        .build();

    assertEval(testCase, ToolCorrectnessEvaluator.builder().matchMode(NAMES_AND_ARGS).build());
}
```

#### Kotlin

```kotlin
@Test
fun refundsOrder() {
    val request = "Please refund order 1001."

    val testCase = agentTestCase {
        input = request
        trace(SpringAiSupport.toAgentTrace(chatClient, request))
        expectedToolCall("refundOrder", mapOf("orderId" to "1001"))
    }

    assertEval(testCase, toolCorrectness { matchMode = NAMES_AND_ARGS })
}
```

If the arguments differ, the test fails:

```text
Evaluation 'Tool Correctness' failed: score=0.00 (threshold=1.00), reason=0 of 1 actual and 0 of 1 expected tool calls matched (with arguments). Unexpected: [refundOrder(orderId="1010")], Missing: [refundOrder(orderId="1001")]
  Input:    Please refund order 1001.
  Expected: {toolCalls=[ToolCall[name=refundOrder, arguments={orderId=1001}, result=null, metadata={}]]}
  Actual:   Order 1001 has been refunded.
```

The test calls your model and executes the tools. Use test implementations for tools with side effects.

### Catch regressions

An experiment runs your application on a dataset and aggregates the scores. `assertNoRegression` compares them with a baseline file in your repository:

```java
@Test
void hasNoRegression() {
    Experiment experiment = Experiment.builder()
        .name("support-agent")
        .dataset(dataset)
        .task(SpringAiSupport.agentTask(chatClient))
        .evaluators(List.of(ToolCorrectnessEvaluator.builder().matchMode(NAMES_AND_ARGS).build()))
        .build();

    assertNoRegression(experiment);
}
```

The first local run creates the baseline, which you commit. See the [regression gate](https://dokimos.dev/evaluation/regression-gate) for how it handles nondeterministic models, and for its limits.

<details>
<summary>Imports</summary>

```java
import static dev.dokimos.core.Assertions.assertEval;
import static dev.dokimos.core.Assertions.assertNoRegression;
import static dev.dokimos.core.EvalTestCaseParam.*;
import static dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator.MatchMode.NAMES_AND_ARGS;

import dev.dokimos.core.*;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.evaluators.LLMJudgeEvaluator;
import dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator;
import dev.dokimos.junit.DatasetSource;
import dev.dokimos.springai.SpringAiSupport;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
```

The Kotlin DSL is in the module `dokimos-kotlin`:

```kotlin
import dev.dokimos.core.Assertions.assertEval
import dev.dokimos.core.EvalTestCaseParam.*
import dev.dokimos.core.Example
import dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator.MatchMode.NAMES_AND_ARGS
import dev.dokimos.junit.DatasetSource
import dev.dokimos.kotlin.dsl.agents.agentTestCase
import dev.dokimos.kotlin.dsl.llmJudge
import dev.dokimos.kotlin.dsl.toolCorrectness
import dev.dokimos.springai.SpringAiSupport
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
```

</details>

More examples are in [dokimos-examples](./dokimos-examples).

## Modules

The framework modules use the framework version of your project. See the [supported versions](https://dokimos.dev/api-stability#supported-versions).

| Framework | Module | Guide |
|---|---|---|
| Spring AI | `dokimos-spring-ai` | [Spring AI](https://dokimos.dev/integrations/spring-ai) |
| Spring AI Agent | `dokimos-spring-ai-agent` (experimental) | [Spring AI Agent](https://dokimos.dev/integrations/spring-ai-agent) |
| Spring AI Alibaba | `dokimos-spring-ai-alibaba` | [Spring AI Alibaba](https://dokimos.dev/integrations/spring-ai-alibaba) |
| LangChain4j | `dokimos-langchain4j` | [LangChain4j](https://dokimos.dev/integrations/langchain4j) |
| Koog | `dokimos-koog` | [Koog](https://dokimos.dev/integrations/koog) |
| Google ADK for Java | `dokimos-adk-java` (experimental) | [Google ADK](https://dokimos.dev/integrations/adk) |
| Google ADK for Kotlin | `dokimos-adk-kotlin` (experimental) | [Google ADK](https://dokimos.dev/integrations/adk) |
| Embabel (Java 21+) | `dokimos-embabel` | [Embabel](https://dokimos.dev/integrations/embabel) |
| OpenAI Java SDK | `dokimos-openai` | [OpenAI](https://dokimos.dev/integrations/openai) |
| Any other LLM client | `dokimos-core` | [Experiments](https://dokimos.dev/evaluation/experiments) |

| Purpose | Module | Guide |
|---|---|---|
| JUnit 5 and 6 integration | `dokimos-junit` | [JUnit](https://dokimos.dev/integrations/junit) |
| Kotlin DSL | `dokimos-kotlin` | [Installation](https://dokimos.dev/getting-started/installation) |
| Evaluation of MCP servers and their tools | `dokimos-mcp-client` (experimental) | [Evaluate MCP servers](https://dokimos.dev/integrations/evaluate-mcp-servers) |
| Reporter for Langfuse | `dokimos-langfuse` (experimental) | [Langfuse](https://dokimos.dev/integrations/langfuse) |
| Reporter for the Dokimos server | `dokimos-server-client` | [Client](https://dokimos.dev/server/client) |
| MCP server that exposes the evaluation tools | `dokimos-mcp-server` | [MCP server](https://dokimos.dev/mcp-server) |

"Experimental" means that the API can change in a minor release. The other libraries follow the rules on [API stability](https://dokimos.dev/api-stability). The MCP server is not covered by these rules and is not on Maven Central. Run it with Docker or build it from source.

Results can be exported to JSON, HTML, Markdown and CSV.

## Coding Agents

The repository contains skills that explain the Dokimos API to Claude Code, Codex, Cursor and other coding agents:

```bash
npx skills add dokimos-dev/dokimos
```

The documentation is also available as [llms.txt](https://dokimos.dev/llms.txt).

## Comparison

The [comparison page](https://dokimos.dev/comparison) lists other evaluation tools for the JVM and explains how Dokimos differs from DeepEval and Ragas.

## Roadmap

See the [roadmap](https://dokimos.dev/overview#whats-next) for what comes next.

## Get Help

- Ask questions in [GitHub Discussions](https://github.com/dokimos-dev/dokimos/discussions).
- Report bugs in [GitHub Issues](https://github.com/dokimos-dev/dokimos/issues).
- To contribute, read [CONTRIBUTING.md](./CONTRIBUTING.md) and look for issues marked [contributions-welcome](https://github.com/dokimos-dev/dokimos/labels/contributions-welcome).

## License

MIT. See [LICENSE](./LICENSE).
