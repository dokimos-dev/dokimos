# Examples

This module contains various runnable examples, which aim to demonstrate the use of the evaluation framework in some
common real-world scenarios and applications.

## Examples Overview

### 1. Basic Evaluation Example

[dev.dokimos.examples.basic.BasicEvaluationExample](./src/main/java/dev/dokimos/examples/basic/BasicEvaluationExample.java)

An example that showcases a basic evaluation using the `dokimos-core` module by creating a dataset programmatically,
defining multiple LLM-based and non-LLM-based evaluators, and runs the experiments to analyze the eval results.

To see the example in action, run the following command:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.basic.BasicEvaluationExample"
```

### 2. Custom Evaluators

[dev.dokimos.examples.basic.CustomEvaluatorExample](./src/main/java/dev/dokimos/examples/basic/CustomEvaluatorExample.java)

Demonstrates how to create custom evaluators in two ways:

- **Building a custom keyword evaluator** by extending `BaseEvaluator`
- **Using LLMJudgeEvaluator** for semantic evaluation with LLM judges

This example is perfect for to implementing domain-specific or any custom evaluation logic.

To run the example:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.basic.CustomEvaluatorExample"
```

### 3. Server Reporter with OpenAI

[dev.dokimos.examples.basic.ServerReporterExample](./src/main/java/dev/dokimos/examples/basic/ServerReporterExample.java)

Demonstrates end-to-end evaluation with OpenAI and server reporting:

- Using the OpenAI API to generate responses
- Evaluating with exact match and pattern evaluators
- Reporting results to a Dokimos server

**Prerequisites**:

1. Start the Dokimos server:
```bash
cd dokimos-server
docker-compose up
```

2. Set OpenAI API key:
```bash
export OPENAI_API_KEY='your-api-key-here'
```

**Run**:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.basic.ServerReporterExample"
```

Once complete, view the results at http://localhost:8080

### 4. Langfuse Reporter

[dev.dokimos.examples.basic.LangfuseReporterExample](./src/main/java/dev/dokimos/examples/basic/LangfuseReporterExample.java)

Sends the results of an experiment to Langfuse. It needs no model, because the answers are fixed.

**Prerequisites**: Set the address and the keys of a Langfuse project:

```bash
export LANGFUSE_BASE_URL='https://cloud.langfuse.com'
export LANGFUSE_PUBLIC_KEY='pk-lf-...'
export LANGFUSE_SECRET_KEY='sk-lf-...'
```

**Run**:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.basic.LangfuseReporterExample"
```

### 5. JUnit Parameterized Testing

**Location**: `dev.dokimos.examples.junit5.QAParameterizedTest`

Shows how to integrate `dokimos` with JUnit:

- Using `@DatasetSource` annotation to load test cases
- Running parameterized tests for each dataset example
- Using `assertEval` for test assertions

**Run**:

To run the test:

```bash
mvn test -pl dokimos-examples -Dtest=QAParameterizedTest
```

### 6. LangChain4j RAG Evaluation

**Location**: `dev.dokimos.examples.langchain4j.LangChain4jRAGExample`

Demonstrates evaluation of a RAG (Retrieval Augmented Generation) system:

- Building a RAG assistant with LangChain4j
- Using `LangChain4jSupport` utilities
- Evaluating with LLM judges
- Tracking faithfulness and accuracy metrics

**Setup**:

```bash
export OPENAI_API_KEY='your-api-key-here'
```

**Run**:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.langchain4j.LangChain4jRAGExample"
```

### 7. Spring AI Evaluation Example

**Location**: `dev.dokimos.examples.springai.SpringAiEvaluationExample`

Shows how to use Spring AI with Dokimos for evaluating AI applications:

- Converting Spring AI `ChatModel` to a `JudgeLM` judge
- Evaluating customer support responses

**Setup**:

```bash
export OPENAI_API_KEY='your-api-key-here'
```

**Run**:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.springai.SpringAiEvaluationExample"
```

### 8. Spring AI RAG Evaluation

**Location**: `dev.dokimos.examples.springai.SpringAiRAGExample`

This example showcases the evaluation of a basic RAG system built with Spring AI:

- Building a RAG system with Spring AI's `SimpleVectorStore`
- Using `SpringAiSupport` for conversion utilities
- Evaluating faithfulness of responses to retrieved context
- Tracking retrieval and generation quality

**Setup**:

```bash
export OPENAI_API_KEY='your-api-key-here'
```

**Run**:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.springai.SpringAiRAGExample"
```

### 9. Spring AI Agent Evaluation Tutorial

**Location**: `dev.dokimos.examples.springai.tutorial`

A complete example from the [Spring AI Agent Evaluation Tutorial](https://dokimos.dev/tutorials/spring-ai-agent-evaluation). Includes:

- REST API for the Knowledge Assistant (`POST /api/chat`)
- RAG implementation with Spring AI
- Reusable evaluator factory (`QAEvaluators`)
- JUnit integration with `@DatasetSource`

**Run the app**:

```bash
export OPENAI_API_KEY='your-api-key-here'
mvn spring-boot:run -pl dokimos-examples
```

**Test the API**:

```bash
curl -X POST http://localhost:8080/api/chat \
  -H "Content-Type: application/json" \
  -d '{"question": "What is your return policy?"}'
```

**Run evaluations** (skipped by default):

```bash
RUN_EVAL_TESTS=true OPENAI_API_KEY='your-api-key' mvn test -pl dokimos-examples -Dtest=KnowledgeAssistantEvaluationTest
```

### 10. Spring AI Alibaba Agent Evaluation

**Location**: `dev.dokimos.examples.springai.alibaba.SpringAiAlibabaAgentEvalExample`

Runs a Spring AI Alibaba `ReactAgent` over a tool, captures the whole run as an `AgentTrace`, and scores its tool calls with the agent evaluators. Requires `OPENAI_API_KEY` at runtime.

> The Embabel adapter has an integration test rather than a runnable example here, because Embabel requires Java 21 while this examples module targets the Java 17 baseline. See the [Embabel integration guide](https://dokimos.dev/integrations/embabel).

### 11. Cost, Token, and Latency Metrics

**Location**: `dev.dokimos.examples.langchain4j.CostMetricsExample`

Lights up the run-detail Total Tokens, Total Cost, and Avg Latency cards end to end:

- Switches a plain `.task(...)` to `.measuredTask(...)` so `CallMetrics` flow through to the server
- Reads token usage and times the call via `LangChain4jSupport.measuredTask(...)`
- Composes cost from a copyable, **illustrative** `PriceTable` reference map (you pin your own rates)
- Reports to a running Dokimos server

**Prerequisites**: a running server (`cd dokimos-server && docker-compose up`) and `OPENAI_API_KEY`.

**Run**:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.langchain4j.CostMetricsExample"
```

See the [Cost and Pricing](https://dokimos.dev/evaluation/cost-and-pricing) guide for the `PriceTable` seam and the partial-coverage signal.

### 12. Multi-Turn Tool-Call Evaluation

**Location**: `dev.dokimos.examples.conversation.MultiTurnToolCallExample`

Scores an agent's tool use across a multi-turn conversation, deterministically and with no API key:

- Builds a `ConversationTrajectory` whose assistant turns carry a typed `List<ToolCall>`
- Reads the calls back per turn with `toolCallsByTurn()` and scores each turn with the deterministic agent evaluators (validity, correctness, trajectory order, efficiency)
- Shows the whole-conversation shortcut `toTestCase(tools)` and points to the `toTestCase(tools, tasks)` judge path

**Run**:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.conversation.MultiTurnToolCallExample"
```

See the [Multi-Turn Conversations](https://dokimos.dev/evaluation/multi-turn-conversations) guide for the per-turn and judge paths.

### 13. Multi-Turn Golden Generation

**Location**: `dev.dokimos.examples.conversation.MultiTurnGoldenGenerationExample`

Synthesizes a multi-turn dataset from scenario seeds, with no API key:

- Builds scripted `ScenarioSeed`s whose user turns are replayed verbatim
- Runs them through `GoldenGenerator` against the application under test
- Writes JSON and JSONL files and loads them back with `Dataset`, the shape `@DatasetSource` reads

**Run**:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.conversation.MultiTurnGoldenGenerationExample"
```

See the [Multi-Turn Conversations](https://dokimos.dev/evaluation/multi-turn-conversations) guide for persona-driven seeds.

### 14. Generated Conversation Test Data

**Location**: `dev.dokimos.examples.conversation.goldens.GenerateSupportGoldens`

Records a committed multi-turn regression suite against a support desk that runs on a real chat model (requires `OPENAI_API_KEY`):

- Describes two scripted seeds and one persona-driven seed, each carrying an `expectedOutcome`
- Runs them through `GoldenGenerator` and writes `src/test/resources/datasets/support-goldens.json`
- Replays each recorded conversation in `SupportGoldenReplayTest`, feeding the user turns back to the desk and grading the fresh answers with `TaskCompletionEvaluator`

**Run**:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.conversation.goldens.GenerateSupportGoldens"
```

See the [Generate Conversation Test Data](https://dokimos.dev/tutorials/generate-conversation-test-data) tutorial for the walkthrough from seeds to a CI-gated suite.

### 15. Spring AI Tool-Calling Agent

**Location**: `dev.dokimos.examples.springai.agent.WhiskyAgentExample`

Runs a Spring AI `ChatClient` with a tool over a small dataset and checks which tools it calls (requires
`OPENAI_API_KEY`):

- Records the tool calls with `SpringAiSupport.agentTask(...)`, without changing the agent
- Scores them with `ToolCorrectnessEvaluator` and `ToolErrorEvaluator`

**Run**:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.springai.agent.WhiskyAgentExample"
```

`WhiskyAgentEvaluationTest` runs the same experiment with a scripted model, so it needs no API key:

```bash
mvn test -pl dokimos-examples -Dtest=WhiskyAgentEvaluationTest
```

### 16. MCP Server Evaluation

[dev.dokimos.examples.mcp.McpServerExample](./src/main/java/dev/dokimos/examples/mcp/McpServerExample.java)

Starts a small MCP server, loads its tools and calls them. It scores the names and descriptions of the tools, and
whether the calls failed. [McpServerExampleTest](./src/test/java/dev/dokimos/examples/mcp/McpServerExampleTest.java) does the
same in JUnit. No API key is needed.

```bash
mvn exec:exec -pl dokimos-examples -Dexec.executable=java \
  -Dexec.args="-cp %classpath dev.dokimos.examples.mcp.McpServerExample"
```

### 17. Koog Evaluation Example

[dev.dokimos.examples.koog.KoogEvaluationExample](./src/main/kotlin/dev/dokimos/examples/koog/KoogEvaluationExample.kt)

Evaluates a Koog `AIAgent` with the Dokimos Kotlin DSL:

- Creates a generation agent and a separate judge agent, and wraps the judge with `asJudge`
- Scores answers to customer-support questions with `exactMatch` and two LLM judges (`Answer Quality` and `Conciseness`)

**Setup**:

```bash
export OPENAI_API_KEY='your-api-key-here'
```

**Run**:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.koog.KoogEvaluationExampleKt"
```

### 18. Koog RAG Evaluation

[dev.dokimos.examples.koog.KoogRagExample](./src/main/kotlin/dev/dokimos/examples/koog/KoogRagExample.kt)

Evaluates a RAG pipeline that uses Koog's in-memory embedding storage:

- Embeds and stores documents with `InMemoryDocumentEmbeddingStorage` and `LLMEmbedder`
- Retrieves the two most relevant documents per question and answers with a Koog `AIAgent`
- Scores the answer with an LLM judge and `faithfulness`, using the retrieved documents as the `context`

**Setup**:

```bash
export OPENAI_API_KEY='your-api-key-here'
```

**Run**:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.koog.KoogRagExampleKt"
```

See the [Koog integration guide](https://dokimos.dev/integrations/koog) for the adapter API.

### 19. HTTP Dataset Resolver

[dev.dokimos.examples.dataset.HttpDatasetExample](./src/main/java/dev/dokimos/examples/dataset/HttpDatasetExample.java)

Loads a dataset from an `http://` or `https://` URL through a custom `DatasetResolver`, for example a file on a CDN or the response of a REST API:

- Reads JSON, JSONL, and CSV. The URL extension picks the format. Without one, as is common for REST APIs, the `Content-Type` header does.
- Sends headers, such as `Authorization: Bearer <token>`, and follows redirects.
- Reports a status outside 2xx, a network problem, and an invalid body as a `DatasetResolutionException`.

Without arguments, it serves the bundled QA dataset from a local HTTP server, so it needs no network and no API key. Pass a URL to load that dataset instead, and set `DATASET_API_TOKEN` when the API needs a bearer token.

**Run**:

```bash
mvn exec:java -pl dokimos-examples \
  -Dexec.mainClass="dev.dokimos.examples.dataset.HttpDatasetExample"
```

[HttpDatasetResolverTest](./src/test/java/dev/dokimos/examples/dataset/HttpDatasetResolverTest.java) runs the resolver against a local HTTP server, so it needs no network either:

```bash
mvn test -pl dokimos-examples -Dtest=HttpDatasetResolverTest
```

## Building the Examples

Build all examples:

```bash
mvn clean install -pl dokimos-examples
```

## Common Issues

### Missing API Key

```
Error: OPENAI_API_KEY environment variable not set
```

**Solution**: Set the environment variable:

```bash
export OPENAI_API_KEY='your-api-key'
```

### Build Failures

If you encounter build issues, ensure all parent modules are installed:

```bash
mvn clean install
```

## Further Resources

- [Main Dokimos Documentation](../README.md)
- [API Documentation](https://dokimos-dev.github.io/dokimos/)
