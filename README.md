<p align="center">
  <img src="https://raw.githubusercontent.com/dokimos-dev/dokimos/master/docs/static/img/logo.jpeg" alt="Dokimos logo" width="120">
</p>

<h1 align="center">Dokimos</h1>

<p align="center">
  The LLM and agent evaluation framework for Java and Kotlin
</p>

<p align="center">
  <a href="https://dokimos.dev/getting-started/quickstart">Quickstart</a> •
  <a href="https://dokimos.dev/evaluation/agent-evaluation">Test an agent</a> •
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

Dokimos is an open-source evaluation framework for AI agents and LLM applications in Java and Kotlin, including RAG. It runs your application on example inputs and scores the tool calls and the answers. You write the checks as JUnit tests, and you can compare each run with a saved baseline in CI.

It has integrations for Spring AI, Google ADK, LangChain4j, Koog, Embabel and the OpenAI SDK. For anything else, you pass in the inputs and outputs yourself. Dokimos runs locally and needs no account or server.

Dokimos needs Java 17 or later. To try it without an agent or an API key, follow the [quickstart](https://dokimos.dev/getting-started/quickstart).

## Example

### Check what an agent did

This test sends one request to a Spring AI agent and checks which tool it calls, and with which arguments. It needs no second model as a judge.

The test runs the real agent with its model and tools. If a tool changes data, as a refund does, use a test version of it.

```java
@Test
void refundsTheOrder() {
    String request = "Please refund order 1001.";

    AgentTrace run = SpringAiSupport.toAgentTrace(agent, request); // agent is your ChatClient

    assertEval(
            EvalTestCase.builder()
                    .input(request)
                    .actualOutputs(run.toOutputMap())
                    .expectedOutput("toolCalls", List.of(ToolCall.of("refundOrder", Map.of("orderId", "1001"))))
                    .build(),
            ToolCorrectnessEvaluator.builder().matchMode(NAMES_AND_ARGS).build());
}
```

If the agent refunds another order, the test fails:

```text
Evaluation 'Tool Correctness' failed: score=0.00 (threshold=1.00), reason=0 of 1 actual and 0 of 1 expected tool calls matched (with arguments). Unexpected: [refundOrder(orderId="1010")], Missing: [refundOrder(orderId="1001")]
  Input:    Please refund order 1001.
  Expected: {toolCalls=[ToolCall[name=refundOrder, arguments={orderId=1001}, result=null, metadata={}]]}
  Actual:   Order 1001 has been refunded.
```

The same test in Kotlin, with the DSL from `dokimos-kotlin`:

```kotlin
@Test
fun `refunds the order`() {
    val request = "Please refund order 1001."

    val run = SpringAiSupport.toAgentTrace(agent, request)

    assertEval(
        agentTestCase {
            input = request
            trace(run)
            expectedToolCall("refundOrder", mapOf("orderId" to "1001"))
        },
        toolCorrectness { matchMode = NAMES_AND_ARGS },
    )
}
```

With another framework, only the part that records the run is different. For a LangChain4j AI Service that returns `Result<String>`, it is `LangChain4jSupport.toAgentTrace(result)`. See the guides for [LangChain4j](https://dokimos.dev/integrations/langchain4j), [Koog](https://dokimos.dev/integrations/koog) and [Google ADK](https://dokimos.dev/integrations/adk).

### Check an answer

The wording of an answer can differ every time, so a second model compares it with the expected one:

```java
@ParameterizedTest
@DatasetSource(json = """
        {"examples": [
          {"input": "How long can I return an order?", "expectedOutput": "30 days"},
          {"input": "Do you ship to Norway?", "expectedOutput": "Yes, in 5 to 7 days"}
        ]}
        """)
void answersCorrectly(Example example) {
    Evaluator correctness = LLMJudgeEvaluator.builder()
            .name("Correctness")
            .criteria("Does the actual output give the same facts as the expected output?")
            .evaluationParams(List.of(INPUT, EXPECTED_OUTPUT, ACTUAL_OUTPUT))
            .judge(prompt -> judgeModel.ask(prompt)) // any model: prompt in, answer out
            .build();

    assertEval(example.toTestCase(assistant.answer(example.input())), correctness);
}
```

Your dataset can also come from a JSON or CSV file. For RAG, there are evaluators for faithfulness, hallucination and the relevance of the retrieved texts.

<details>
<summary>Dependencies and imports</summary>

Gradle:

```kotlin
testImplementation("dev.dokimos:dokimos-junit:1.5.0")
testImplementation("dev.dokimos:dokimos-spring-ai:1.5.0")
testImplementation("dev.dokimos:dokimos-kotlin:1.5.0") // only for Kotlin
```

Maven:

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

```java
import static dev.dokimos.core.Assertions.assertEval;
import static dev.dokimos.core.EvalTestCaseParam.*;
import static dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator.MatchMode.NAMES_AND_ARGS;

import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.Evaluator;
import dev.dokimos.core.Example;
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

Kotlin imports:

```kotlin
import dev.dokimos.core.Assertions.assertEval
import dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator.MatchMode.NAMES_AND_ARGS
import dev.dokimos.kotlin.dsl.agents.agentTestCase
import dev.dokimos.kotlin.dsl.toolCorrectness
import dev.dokimos.springai.SpringAiSupport
import org.junit.jupiter.api.Test
```

</details>

## Use a coding agent

The repository has skills that describe the Dokimos API for Claude Code, Codex, Cursor and other coding agents:

```bash
npx skills add dokimos-dev/dokimos
```

There is also an [llms.txt](https://dokimos.dev/llms.txt).

## What you can check

| Question | How |
|---|---|
| Did the agent call the right tools, with the right arguments, in the right order? | [Tool correctness and trajectory](https://dokimos.dev/evaluation/agent-evaluation), no LLM judge needed |
| Did a tool fail, or did the agent repeat the same call? | [Tool errors and efficiency](https://dokimos.dev/evaluation/agent-evaluation), no LLM judge needed |
| Did it finish the task, or make up an argument? | [Task completion and argument hallucination](https://dokimos.dev/evaluation/agent-evaluation), scored by an LLM judge |
| Is the answer right, and supported by the sources? | [LLM judge with your own criteria, faithfulness, hallucination](https://dokimos.dev/evaluation/evaluators) |
| Does it still work over several messages? | [Simulated users](https://dokimos.dev/evaluation/multi-turn-conversations) who talk to your agent (experimental) |
| Do the tools of my MCP server work? | [Tests for MCP servers](https://dokimos.dev/integrations/evaluate-mcp-servers) in any language (experimental) |
| Did the scores drop after a change? | [The regression gate](https://dokimos.dev/evaluation/regression-gate), see below |

If a check is missing, [write your own](https://dokimos.dev/evaluation/evaluators).

## Compare runs in CI

Put your examples into an experiment and call `assertNoRegression`. The first run on your machine saves the scores in a baseline file, which you commit. After that, the build fails if the scores drop clearly below the baseline, and the message names the examples:

```java
@Test
void supportAgentHasNoRegression() {
    assertNoRegression(Experiment.builder()
            .name("support-agent")
            .dataset(requests) // your examples with the expected tool calls, from code or JSON
            .task(SpringAiSupport.agentTask(agent))
            .evaluators(List.of(ToolCorrectnessEvaluator.builder().matchMode(NAMES_AND_ARGS).build()))
            .build());
}
```

Models do not act the same way twice, so one bad run does not prove that the agent got worse. The gate stores ten runs of each example in the baseline, and repeats an example before it fails the build for a single drop. These runs call your model, so they cost time and tokens. The gate can still miss a mistake that happens only sometimes. The [docs](https://dokimos.dev/evaluation/regression-gate#how-the-gate-decides) explain how it decides, and the [benchmark](./benchmarks/regression-gate) shows results for one demo agent.

## Integrations

Add the module for your framework. You bring your own version of the framework. See the [tested versions](https://dokimos.dev/api-stability#supported-versions).

| Your app uses | Module | Guide |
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
| Anything else | `dokimos-core` | [Write a task](https://dokimos.dev/evaluation/experiments) |

| To do this | Module | Guide |
|---|---|---|
| Write evals in JUnit 5 or 6 | `dokimos-junit` | [JUnit](https://dokimos.dev/integrations/junit) |
| Use the Kotlin DSL | `dokimos-kotlin` | [Installation](https://dokimos.dev/getting-started/installation) |
| Test an MCP server that you built, in any language | `dokimos-mcp-client` (experimental) | [Evaluate MCP servers](https://dokimos.dev/integrations/evaluate-mcp-servers) |
| Send results to Langfuse | `dokimos-langfuse` (experimental) | [Langfuse](https://dokimos.dev/integrations/langfuse) |
| Send results to the Dokimos server | `dokimos-server-client` | [Client](https://dokimos.dev/server/client) |
| Run evals from a chat with an AI assistant | `dokimos-mcp-server` | [MCP server](https://dokimos.dev/mcp-server) |

"Experimental" means that the API can change in a minor release. The rest follows the rules on [API stability](https://dokimos.dev/api-stability).

Dokimos can also record the [tokens, cost and latency](https://dokimos.dev/evaluation/cost-and-pricing) of each run. You supply the prices.

Results can go to HTML, JSON, Markdown and CSV, or to an optional [server with a web UI](https://dokimos.dev/server/overview) that you host yourself.

Dokimos has no ready-made checks for toxicity or bias, and no attack library for security tests. The [comparison](https://dokimos.dev/comparison) shows when another tool fits better.

## Get help and contribute

- Ask questions in [GitHub Discussions](https://github.com/dokimos-dev/dokimos/discussions).
- Report bugs in [GitHub Issues](https://github.com/dokimos-dev/dokimos/issues).
- To contribute, read [CONTRIBUTING.md](./CONTRIBUTING.md) and look for issues marked [contributions-welcome](https://github.com/dokimos-dev/dokimos/labels/contributions-welcome).

## License

MIT. See [LICENSE](./LICENSE).
