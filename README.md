<p align="center">
  <img src="https://raw.githubusercontent.com/dokimos-dev/dokimos/master/docs/static/img/logo.jpeg" alt="Dokimos Logo" width="150">
</p>

<h1 align="center">Dokimos</h1>

<p align="center">
  <strong>LLM and agent evaluation for Java and Kotlin</strong>
</p>

<p align="center">
  <a href="https://dokimos.dev/getting-started/quickstart">Quickstart</a> •
  <a href="https://dokimos.dev/overview">Documentation</a> •
  <a href="./dokimos-examples">Examples</a> •
  <a href="https://dokimos.dev/comparison">Comparison</a> •
  <a href="https://github.com/dokimos-dev/dokimos/discussions">Discussions</a>
</p>

<p align="center">
  <a href="https://central.sonatype.com/artifact/dev.dokimos/dokimos-core"><img src="https://img.shields.io/maven-central/v/dev.dokimos/dokimos-core?label=Maven%20Central" alt="Maven Central"></a>
  <a href="https://github.com/dokimos-dev/dokimos/actions"><img src="https://img.shields.io/github/actions/workflow/status/dokimos-dev/dokimos/ci.yml?branch=master" alt="Build Status"></a>
  <a href="https://opensource.org/licenses/MIT"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License"></a>
  <a href="https://www.oracle.com/java/"><img src="https://img.shields.io/badge/Java-17%2B-orange" alt="Java 17+"></a>
</p>

---

Dokimos is an open-source library for Java and Kotlin teams that build chatbots, RAG systems and agents. You give it example inputs and describe a good result. Dokimos runs your app on them, scores the answers and the tool calls, and fails the test if they are not good enough.

Use it to find out:

- **Is the answer right?** Compare it with an expected answer, or let a second model judge it by your criteria.
- **Does it stick to the sources?** Check that a RAG answer is supported by the documents you retrieved.
- **Did the agent do the right thing?** Check which tools it called, with which arguments, and whether it finished the task.
- **Did my change make it worse?** Compare a new prompt, model or version with a saved baseline, on your machine and in CI.

Your evals are ordinary JUnit tests, or a plain `main` method. You need no account, no server and no Python. Dokimos works with Spring AI, LangChain4j, Koog, Google ADK, Embabel and the OpenAI SDK, or with any other client you can call from Java or Kotlin.

## A first eval

This test asks a shop's support assistant two questions. A second model checks whether each answer has the right facts, because the wording can differ every time.

```java
class SupportAssistantTest {

    private final Evaluator sameFacts = LLMJudgeEvaluator.builder()
            .name("Same facts")
            .criteria("Does the actual output give the customer the same facts as the expected output? "
                    + "Other wording is fine. A wrong or missing fact is not.")
            .evaluationParams(List.of(INPUT, EXPECTED_OUTPUT, ACTUAL_OUTPUT))
            .judge(prompt -> judgeModel.chat(prompt)) // any model client: prompt in, text out
            .threshold(0.7)
            .build();

    @ParameterizedTest
    @DatasetSource(json = """
            {"examples": [
              {"input": "Can I return a lamp after six weeks?",
               "expectedOutput": "No, returns are only possible within 30 days."},
              {"input": "How long does a refund take?",
               "expectedOutput": "Five business days after we receive the item."}
            ]}
            """)
    void givesTheRightFacts(Example example) {
        String answer = assistant.answer(example.input()); // your app

        assertEval(example.toTestCase(answer), sameFacts);
    }
}
```

If an answer is wrong, the test fails and shows why:

```text
Evaluation 'Same facts' failed: score=0.00 (threshold=0.70), reason=The answer allows a return after 30 days.
  Input:    Can I return a lamp after six weeks?
  Expected: No, returns are only possible within 30 days.
  Actual:   Yes, you can return it within 60 days.
```

<details>
<summary>Imports</summary>

```java
import static dev.dokimos.core.Assertions.assertEval;
import static dev.dokimos.core.EvalTestCaseParam.*;

import dev.dokimos.core.Evaluator;
import dev.dokimos.core.Example;
import dev.dokimos.core.evaluators.LLMJudgeEvaluator;
import dev.dokimos.junit.DatasetSource;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
```

</details>

To try it without an API key, follow the [quickstart](https://dokimos.dev/getting-started/quickstart). It takes you from an empty folder to a test that fails when you break the app.

### In Kotlin

Kotlin has its own DSL in `dokimos-kotlin`. This version runs both questions as one experiment and compares the result with a baseline:

```kotlin
class SupportAssistantTest {

    @Test
    fun `answers did not get worse`() {
        experiment {
            name = "support-assistant"
            dataset {
                example {
                    input = "Can I return a lamp after six weeks?"
                    expected = "No, returns are only possible within 30 days."
                }
                example {
                    input = "How long does a refund take?"
                    expected = "Five business days after we receive the item."
                }
            }
            task { example -> mapOf("output" to assistant.answer(example.input())) }
            evaluators {
                llmJudge({ prompt -> judgeModel.chat(prompt) }) {
                    name = "Same facts"
                    criteria = "Does the actual output give the customer the same facts as the expected output?"
                    params(INPUT, EXPECTED_OUTPUT, ACTUAL_OUTPUT)
                    threshold = 0.7
                }
            }
        }.assertNoRegression()
    }
}
```

<details>
<summary>Imports</summary>

```kotlin
import dev.dokimos.core.EvalTestCaseParam.ACTUAL_OUTPUT
import dev.dokimos.core.EvalTestCaseParam.EXPECTED_OUTPUT
import dev.dokimos.core.EvalTestCaseParam.INPUT
import dev.dokimos.kotlin.core.assertNoRegression
import dev.dokimos.kotlin.dsl.experiment
import org.junit.jupiter.api.Test
```

</details>

## Evaluate an agent

An agent can give a good answer and still call the wrong tool. This test runs a Spring AI agent, records its tool calls, and checks them together with the answer:

```java
@Test
void agentDidNotGetWorse() {
    Example orderStatus = Example.builder()
            .input("input", "Where is order 1001?")
            .expectedOutput("toolCalls", List.of(ToolCall.of("orderStatus", Map.of("orderNumber", "1001"))))
            .build();

    Experiment experiment = Experiment.builder()
            .name("support-agent")
            .dataset(Dataset.builder().addExample(orderStatus).build())
            .task(SpringAiSupport.agentTask(chatClient))
            .evaluators(List.of(
                    ToolCorrectnessEvaluator.builder().build(),
                    LLMJudgeEvaluator.builder()
                            .name("Helpful")
                            .criteria("Does the answer tell the customer where the order is?")
                            .evaluationParams(List.of(INPUT, ACTUAL_OUTPUT))
                            .judge(SpringAiSupport.asJudge(chatModel))
                            .build()))
            .build();

    assertNoRegression(experiment);
}
```

The other integrations record tool calls too. See [agent evaluation](https://dokimos.dev/evaluation/agent-evaluation) for all checks and frameworks, with samples in Java and Kotlin.

## Catch regressions in CI

`assertNoRegression` is the regression gate. The first run on your machine saves the scores to a file, the baseline, which you commit. Later runs fail if the app got worse, and name the examples that did:

```text
Eval gate FAILED: pass rate 75% -> 50% (-25 pts).
Regressed cases: item-1 Exact Match 1->0 (Where is my package?)
```

Models do not answer the same way twice. So the gate saves ten runs of each example in the baseline, and runs an example again before it fails the build for a single drop.

We tested this with a small demo agent and 24 messages, in simulated builds that draw from recorded answers of real models. With the default settings, fewer than 2% of the builds failed although nothing had changed. The gate also has a weak spot: it misses many mistakes that happen only some of the time. The [benchmark](./benchmarks/regression-gate) has all results, and your app will give other numbers. Read [how the gate decides](https://dokimos.dev/evaluation/regression-gate#how-the-gate-decides) before you rely on it.

## What is included

- **Evaluators for answers**: exact match, regex, length, structured output, and an LLM judge with your own criteria
- **Evaluators for RAG**: faithfulness, hallucination, contextual relevance, precision and recall
- **Evaluators for agents**: tool choice, arguments, order, errors and efficiency, task completion, and the quality of tool names and descriptions
- **Your own evaluators**: extend `BaseEvaluator`
- **Datasets**: JSON, CSV, JSONL or code
- **Conversations**: [simulate users](https://dokimos.dev/evaluation/multi-turn-conversations) who talk to your app over several turns, and save the conversations as test data (experimental)
- **Reports**: HTML, JSON, Markdown and CSV, with [tokens, cost and latency](https://dokimos.dev/evaluation/cost-and-pricing) if your integration records them
- **Server**: an optional [web UI](https://dokimos.dev/server/overview) that you host yourself, to compare runs over time and score production traces

Dokimos has no ready-made checks for toxicity or bias, and no attack library for security tests. The [comparison](https://dokimos.dev/comparison) shows when another tool fits better.

## Installation

Dokimos needs Java 17 or later. For evals in JUnit, add one test dependency:

```xml
<dependency>
    <groupId>dev.dokimos</groupId>
    <artifactId>dokimos-junit</artifactId>
    <version>1.4.2</version>
    <scope>test</scope>
</dependency>
```

With Gradle (`build.gradle.kts`), and with the Kotlin DSL:

```kotlin
dependencies {
    testImplementation("dev.dokimos:dokimos-junit:1.4.2")
    testImplementation("dev.dokimos:dokimos-kotlin:1.4.2") // only for Kotlin
}
```

If you use several modules, the [installation guide](https://dokimos.dev/getting-started/installation) shows how to set the version once with the BOM.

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

## Use a coding agent

The docs have an [llms.txt](https://dokimos.dev/llms.txt), and every page has a Markdown version. There are also skills that teach a coding agent the Dokimos API:

```bash
npx skills add dokimos-dev/dokimos
```

## Get help and contribute

- Ask questions in [GitHub Discussions](https://github.com/dokimos-dev/dokimos/discussions).
- Report bugs in [GitHub Issues](https://github.com/dokimos-dev/dokimos/issues).
- To contribute, read [CONTRIBUTING.md](./CONTRIBUTING.md) and look for issues marked [contributions-welcome](https://github.com/dokimos-dev/dokimos/labels/contributions-welcome).

## License

MIT. See [LICENSE](./LICENSE).
