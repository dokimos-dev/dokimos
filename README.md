<p align="center">
  <img src="https://raw.githubusercontent.com/dokimos-dev/dokimos/master/docs/static/img/logo.jpeg" alt="Dokimos logo" width="120">
</p>

<h1 align="center">Dokimos</h1>

<p align="center">
  <strong>Your agent says it's done. Test what it really did.</strong><br>
  Agent and LLM evaluation for Java and Kotlin, in JUnit.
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

<p align="center">
  <img src="./docs/static/img/agent-test.svg" alt="A customer asks for money back. The agent answers that the money is on its way. The test fails, because the agent sent a voucher and never called refundOrder." width="860">
</p>

Agents fail in a new way: the answer sounds right, but the work was not done. Dokimos is an open-source library that runs your agent in a test, records every tool call, and checks the steps as well as the answer. When a new prompt, tool or model makes the agent worse, your build fails.

It works with Spring AI, Google ADK, LangChain4j, Koog, Embabel and the OpenAI SDK, or with your own agent loop. You need no account, no server and no Python.

## Test an agent

This is the test from the picture, for a Spring AI agent. It compares the tool calls of the agent, with their arguments, with the calls it should make. This check needs no second model:

```java
@Test
void refundsABrokenLamp() {
    String request = "My lamp arrived broken. I want my money back for order 1001.";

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

<details>
<summary>The same test in Kotlin</summary>

```kotlin
@Test
fun `refunds a broken lamp`() {
    val request = "My lamp arrived broken. I want my money back for order 1001."

    val run = SpringAiSupport.toAgentTrace(agent, request) // agent is your ChatClient

    assertEval(
        EvalTestCase.builder()
            .input(request)
            .actualOutputs(run.toOutputMap())
            .expectedOutput("toolCalls", listOf(ToolCall.of("refundOrder", mapOf("orderId" to "1001"))))
            .build(),
        toolCorrectness { matchMode = NAMES_AND_ARGS },
    )
}
```

</details>

<details>
<summary>Dependencies and imports</summary>

```xml
<dependency>
    <groupId>dev.dokimos</groupId>
    <artifactId>dokimos-junit</artifactId>
    <version>1.4.2</version>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>dev.dokimos</groupId>
    <artifactId>dokimos-spring-ai</artifactId>
    <version>1.4.2</version>
    <scope>test</scope>
</dependency>
```

With Gradle (`build.gradle.kts`):

```kotlin
dependencies {
    testImplementation("dev.dokimos:dokimos-junit:1.4.2")
    testImplementation("dev.dokimos:dokimos-spring-ai:1.4.2")
    testImplementation("dev.dokimos:dokimos-kotlin:1.4.2") // only for Kotlin
}
```

```java
import static dev.dokimos.core.Assertions.assertEval;
import static dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator.MatchMode.NAMES_AND_ARGS;

import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator;
import dev.dokimos.springai.SpringAiSupport;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
```

In Kotlin, import `toolCorrectness` from `dev.dokimos.kotlin.dsl`. The other imports are the same.

</details>

Dokimos needs Java 17 or later. To try it without an agent or an API key, follow the [quickstart](https://dokimos.dev/getting-started/quickstart).

## Let your coding agent write the tests

Paste this into Claude Code, Codex, Cursor or another coding agent:

```text
Fetch https://dokimos.dev/llms.txt and follow its instructions to add Dokimos evals to this project.
```

Or install the skills, which teach it the Dokimos API:

```bash
npx skills add dokimos-dev/dokimos
```

## What you can check

| Question | How |
|---|---|
| Did the agent call the right tools, with the right arguments, in the right order? | [Tool correctness and trajectory](https://dokimos.dev/evaluation/agent-evaluation), without a second model |
| Did a tool fail, or did the agent repeat the same call? | [Tool errors and efficiency](https://dokimos.dev/evaluation/agent-evaluation), without a second model |
| Did it finish the task, or make up an argument? | [Task completion and argument hallucination](https://dokimos.dev/evaluation/agent-evaluation), scored by a judge model |
| Is the answer right, and supported by the sources? | [An LLM judge with your criteria, faithfulness and more](https://dokimos.dev/evaluation/evaluators) |
| Does it hold up in a longer conversation? | [Simulated users](https://dokimos.dev/evaluation/multi-turn-conversations) who talk to your agent (experimental) |
| Do the tools of my MCP server work? | [Tests for MCP servers](https://dokimos.dev/integrations/evaluate-mcp-servers) in any language (experimental) |
| Did my change make it worse? | [The regression gate](https://dokimos.dev/evaluation/regression-gate), see below |

If a check is missing, [write your own](https://dokimos.dev/evaluation/evaluators).

## Catch regressions in CI

Put your examples into an experiment and call `assertNoRegression`. The first run on your machine saves the scores in a baseline file, which you commit. After that, the build fails when the agent gets worse, and names the examples:

```java
@Test
void agentDidNotGetWorse() {
    assertNoRegression(Experiment.builder()
            .name("support-agent")
            .dataset(requests) // your examples, from code, JSON or CSV
            .task(SpringAiSupport.agentTask(agent))
            .evaluators(List.of(ToolCorrectnessEvaluator.builder().matchMode(NAMES_AND_ARGS).build()))
            .build());
}
```

Models do not act the same way twice. So the gate stores ten runs of each example in the baseline, and runs an example again before it fails the build for a single drop. It still misses many mistakes that happen only some of the time. The [docs](https://dokimos.dev/evaluation/regression-gate#how-the-gate-decides) explain how it decides, and the [benchmark](./benchmarks/regression-gate) shows how it did with one demo agent.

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

Results can go to HTML, JSON, Markdown and CSV, or to an optional [server with a web UI](https://dokimos.dev/server/overview) that you host yourself.

Dokimos has no ready-made checks for toxicity or bias, and no attack library for security tests. The [comparison](https://dokimos.dev/comparison) shows when another tool fits better.

## Get help and contribute

- Ask questions in [GitHub Discussions](https://github.com/dokimos-dev/dokimos/discussions).
- Report bugs in [GitHub Issues](https://github.com/dokimos-dev/dokimos/issues).
- To contribute, read [CONTRIBUTING.md](./CONTRIBUTING.md) and look for issues marked [contributions-welcome](https://github.com/dokimos-dev/dokimos/labels/contributions-welcome).

## License

MIT. See [LICENSE](./LICENSE).
