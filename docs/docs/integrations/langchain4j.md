---
sidebar_position: 2
title: "Evaluate LangChain4j applications"
sidebar_label: "LangChain4j Integration"
description: "Evaluate LangChain4j AI Services, RAG pipelines and tool calls with Dokimos in Java or Kotlin, and use a LangChain4j ChatModel as the judge."
---

# LangChain4j Integration

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

This page shows you how to evaluate your [LangChain4j](https://github.com/langchain4j/langchain4j) AI Services and RAG pipelines with Dokimos. You write less glue code because Dokimos reads the retrieved documents straight out of LangChain4j's results.

## Why use this integration

**Automatic context extraction**: A LangChain4j `Result<T>` already holds the retrieved documents. Dokimos pulls them out for you, so you never track context by hand.

**One-line conversion**: Turn a `ChatModel` or an AI Service into a Dokimos `Task` with a single call.

**Ready for RAG**: Use `FaithfulnessEvaluator` to check that answers stay grounded in the retrieved documents.

## Setup

Add the integration dependency to your build.

Maven:

```xml
<dependency>
    <groupId>dev.dokimos</groupId>
    <artifactId>dokimos-langchain4j</artifactId>
    <version>${dokimos.version}</version>
</dependency>
```

Gradle:

```groovy
implementation "dev.dokimos:dokimos-langchain4j:${dokimosVersion}"
```

## Basic usage

### Evaluate a simple ChatModel

Wrap a LangChain4j `ChatModel` in a `Task` and run an experiment:

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
import dev.dokimos.langchain4j.LangChain4jSupport;
import dev.langchain4j.model.openai.OpenAiChatModel;

ChatModel model = OpenAiChatModel.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName("gpt-5.2")
    .build();

// Convert to Task
Task task = LangChain4jSupport.simpleTask(model);

// Run experiment
ExperimentResult result = Experiment.builder()
    .name("ChatModel Evaluation")
    .dataset(dataset)
    .task(task)
    .evaluators(evaluators)
    .build()
    .run();
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
import dev.dokimos.langchain4j.LangChain4jSupport
import dev.dokimos.kotlin.dsl.experiment
import dev.langchain4j.model.openai.OpenAiChatModel

val model = OpenAiChatModel.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName("gpt-5.2")
    .build()

// Convert to Task
val task = LangChain4jSupport.simpleTask(model)

// Run experiment
val result = experiment {
    name = "ChatModel Evaluation"
    dataset(dataset)
    task(task)
    evaluators { evaluators.forEach { evaluator(it) } }
}.run()
```

  </TabItem>
</Tabs>

`simpleTask(model)` writes the response under the default `"output"` key. To use a different key, pass it as the second argument:

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
// Writes the response under "answer" instead of "output"
Task task = LangChain4jSupport.simpleTask(model, "answer");
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
// Writes the response under "answer" instead of "output"
val task = LangChain4jSupport.simpleTask(model, "answer")
```

  </TabItem>
</Tabs>

### Use a ChatModel as an LLM judge

Turn a `ChatModel` into a `JudgeLM` so an evaluator can use it to score answers:

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
import dev.dokimos.langchain4j.LangChain4jSupport;

ChatModel judgeModel = OpenAiChatModel.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName("gpt-5.2")
    .build();

// Convert to JudgeLM
JudgeLM judge = LangChain4jSupport.asJudge(judgeModel);

// Use in evaluators
Evaluator correctness = LLMJudgeEvaluator.builder()
    .name("Answer Correctness")
    .criteria("Is the answer factually correct?")
    .judge(judge)
    .threshold(0.8)
    .build();
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
import dev.dokimos.langchain4j.LangChain4jSupport
import dev.dokimos.kotlin.dsl.llmJudge
import dev.langchain4j.model.openai.OpenAiChatModel

val judgeModel = OpenAiChatModel.builder()
    .apiKey(System.getenv("OPENAI_API_KEY"))
    .modelName("gpt-5.2")
    .build()

// Convert to JudgeLM
val judge = LangChain4jSupport.asJudge(judgeModel)

// Use in evaluators
val correctness = llmJudge(judge) {
    name = "Answer Correctness"
    criteria = "Is the answer factually correct?"
    threshold = 0.8
}
```

  </TabItem>
</Tabs>

## Evaluate RAG systems

Evaluating RAG is the main reason to reach for this integration. Here is a full example you can copy and adapt:

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
import dev.dokimos.langchain4j.LangChain4jSupport;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;

// 1. Define your AI Service interface (must return Result<String>)
interface Assistant {
    Result<String> chat(String userMessage);
}

// 2. Build your RAG pipeline
Assistant assistant = AiServices.builder(Assistant.class)
    .chatLanguageModel(chatModel)
    .contentRetriever(EmbeddingStoreContentRetriever.builder()
        .embeddingStore(embeddingStore)
        .embeddingModel(embeddingModel)
        .maxResults(3)
        .build())
    .build();

// 3. Create dataset
Dataset dataset = Dataset.builder()
    .name("customer-qa")
    .addExample(Example.of("What is the refund policy?", "30-day money-back guarantee"))
    .addExample(Example.of("How long does shipping take?", "5-7 business days"))
    .build();

// 4. Create Task (automatically extracts context from Result)
Task task = LangChain4jSupport.ragTask(assistant::chat);

// 5. Set up evaluators
JudgeLM judge = LangChain4jSupport.asJudge(judgeModel);

List<Evaluator> evaluators = List.of(
    // Check answer correctness
    LLMJudgeEvaluator.builder()
        .name("Answer Correctness")
        .criteria("Is the answer accurate and complete?")
        .judge(judge)
        .threshold(0.8)
        .build(),
    
    // Check faithfulness to retrieved context
    FaithfulnessEvaluator.builder()
        .threshold(0.7)
        .judge(judge)
        .build()
);

// 6. Run experiment
ExperimentResult result = Experiment.builder()
    .name("RAG Evaluation")
    .dataset(dataset)
    .task(task)
    .evaluators(evaluators)
    .build()
    .run();

// 7. Analyze results
System.out.println("Pass rate: " + result.passRate() * 100 + "%");
System.out.println("Faithfulness: " + result.averageScore("Faithfulness"));
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
import dev.dokimos.langchain4j.LangChain4jSupport
import dev.dokimos.kotlin.dsl.dataset
import dev.dokimos.kotlin.dsl.experiment
import dev.dokimos.kotlin.dsl.faithfulness
import dev.dokimos.kotlin.dsl.llmJudge
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever
import dev.langchain4j.service.AiServices
import dev.langchain4j.service.Result

// 1. Define your AI Service interface (must return Result<String>)
interface Assistant {
    fun chat(userMessage: String): Result<String>
}

// 2. Build your RAG pipeline
val assistant = AiServices.builder(Assistant::class.java)
    .chatLanguageModel(chatModel)
    .contentRetriever(
        EmbeddingStoreContentRetriever.builder()
            .embeddingStore(embeddingStore)
            .embeddingModel(embeddingModel)
            .maxResults(3)
            .build()
    )
    .build()

// 3. Create dataset
val dataset = dataset {
    name = "customer-qa"
    example { 
        input = "What is the refund policy?"
        expected = "30-day money-back guarantee" 
    }
    example { 
        input = "How long does shipping take?"
        expected = "5-7 business days" 
    }
}

// 4. Create Task (automatically extracts context from Result)
val task = LangChain4jSupport.ragTask(assistant::chat)

// 5. Set up evaluators
val judge = LangChain4jSupport.asJudge(judgeModel)

val result = experiment {
    name = "RAG Evaluation"
    dataset(dataset)
    task(task)
    evaluators {
        llmJudge(judge) {
            name = "Answer Correctness"
            criteria = "Is the answer accurate and complete?"
            threshold = 0.8
        }
        faithfulness(judge) {
            threshold = 0.7
        }
    }
}.run()

println("Pass rate: ${result.passRate() * 100}%")
println("Faithfulness: ${result.averageScore("Faithfulness")}")
```

  </TabItem>
</Tabs>

### How it works

`ragTask()` reads the input, calls your AI Service, and pulls the retrieved context from `Result.sources()`. The output map holds both the answer and the context:

```java
{
    "output": "We offer a 30-day money-back guarantee",
    "context": [
        "Refund policy: 30-day guarantee...",
        "Contact support to process refunds..."
    ]
}
```

`FaithfulnessEvaluator` then checks the answer against what was actually retrieved.

## Record tool calls

If your AI Service returns a `Result`, `toAgentTrace` turns its tool calls into a trace for the [agent evaluators](../evaluation/agent-evaluation):

```java
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.agents.AgentTrace;
import dev.dokimos.core.evaluators.agents.ToolErrorEvaluator;
import dev.dokimos.langchain4j.LangChain4jSupport;
import dev.langchain4j.service.Result;

Result<String> answer = assistant.chat(question);
AgentTrace trace = LangChain4jSupport.toAgentTrace(answer);

EvalResult result = ToolErrorEvaluator.builder().build().evaluate(trace.toTestCase(question));
```

For a streaming service, convert each call in `onToolExecuted` with `LangChain4jSupport.toToolCall(execution)`.

A call counts as failed when LangChain4j reports a failure, also if your own error handler wrote the message for the model. Calls that a policy or a person rejected never ran, so they are not in the trace.

By default, LangChain4j stops with an exception when the model calls a tool that does not exist. If you set a `hallucinatedToolNameStrategy`, such a call counts as successful unless the strategy marks its message as an error. This needs LangChain4j 1.23 or later:

```java
import dev.langchain4j.data.message.ToolExecutionResultMessage;

.hallucinatedToolNameStrategy(request -> ToolExecutionResultMessage.builder()
    .id(request.id())
    .toolName(request.name())
    .text("There is no tool with this name")
    .isError(true)
    .build())
```

## Async tasks

Each RAG example is an independent, blocking model or assistant call. Async tasks let the experiment keep many of those calls in flight at once instead of blocking one thread per example. Wire them with `Experiment.builder().asyncTask(...)` and cap how many run at once with `parallelism(...)`.

`asyncTask(model)` is the async version of `simpleTask(model)`. `asyncRagTask(assistantCall)` is the async version of `ragTask(...)`, and it still extracts the retrieved context from `Result.sources()` into the `"context"` key. Both run the blocking call on the common `ForkJoinPool` via `CompletableFuture.supplyAsync(...)`.

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
import dev.dokimos.core.*;
import dev.dokimos.langchain4j.LangChain4jSupport;

// Simple Q&A
AsyncTask task = LangChain4jSupport.asyncTask(model);

// RAG (extracts context from Result.sources())
AsyncTask ragTask = LangChain4jSupport.asyncRagTask(assistant::chat);

ExperimentResult result = Experiment.builder()
    .name("LangChain4j Async RAG")
    .dataset(dataset)
    .asyncTask(ragTask)
    .parallelism(8)
    .evaluators(List.of(faithfulness, contextRelevancy))
    .build()
    .run();
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
import dev.dokimos.core.AsyncTask
import dev.dokimos.kotlin.dsl.experiment
import dev.dokimos.langchain4j.LangChain4jSupport

// Simple Q&A
val task: AsyncTask = LangChain4jSupport.asyncTask(model)

// RAG (extracts context from Result.sources())
val ragTask: AsyncTask = LangChain4jSupport.asyncRagTask(assistant::chat)

val result = experiment {
    name = "LangChain4j Async RAG"
    dataset(dataset)
    asyncTask(ragTask)
    parallelism = 8
    evaluators {
        faithfulness(judge) { threshold = 0.7 }
    }
}.run()
```

  </TabItem>
</Tabs>

To write under a different output key, use `asyncTask(model, outputKey)`. For custom dataset keys, `asyncRagTask` has a four-argument overload: `asyncRagTask(assistantCall, inputKey, outputKey, contextKey)`.

:::note

The common pool is shared across the whole process, and its effective parallelism is about one less than your CPU count. So it caps how many blocking calls actually run at once, even when you set `parallelism` higher. For controlled, isolated concurrency, pass an `Executor` sized to the throughput you want: `asyncTask(model, executor)` or `asyncRagTask(assistantCall, executor)`.

:::

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

// A pool sized to match your desired concurrency
Executor executor = Executors.newFixedThreadPool(16);

AsyncTask ragTask = LangChain4jSupport.asyncRagTask(assistant::chat, executor);

Experiment.builder()
    .dataset(dataset)
    .asyncTask(ragTask)
    .parallelism(16)
    .evaluators(List.of(faithfulness))
    .build()
    .run();
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
import java.util.concurrent.Executors

// A pool sized to match your desired concurrency
val executor = Executors.newFixedThreadPool(16)

val ragTask = LangChain4jSupport.asyncRagTask(assistant::chat, executor)

experiment {
    dataset(dataset)
    asyncTask(ragTask)
    parallelism = 16
    evaluators {
        faithfulness(judge) { threshold = 0.7 }
    }
}.run()
```

  </TabItem>
</Tabs>

## Advanced usage

### Custom dataset keys

When your dataset uses different key names, map them in the `ragTask` call:

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
// Dataset with custom keys
Dataset dataset = Dataset.builder()
    .addExample(Example.builder()
        .input("question", "What is the refund policy?")
        .expectedOutput("answer", "30-day money-back guarantee")
        .build())
    .build();

// Map keys accordingly
Task task = LangChain4jSupport.ragTask(
    assistant::chat,
    "question",         // input key
    "answer",           // output key
    "retrievedContext"  // context key
);
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
// Dataset with custom keys
val dataset = dataset {
    example {
        input("question", "What is the refund policy?")
        expected("answer", "30-day money-back guarantee")
    }
}

// Map keys accordingly
val task = LangChain4jSupport.ragTask(
    assistant::chat,
    "question",         // input key
    "answer",           // output key
    "retrievedContext"  // context key
)
```

  </TabItem>
</Tabs>

### Track extra metrics

Use `customTask()` when you want to record latency, source counts, or other metrics alongside the answer:

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
Task task = LangChain4jSupport.customTask(example -> {
    long start = System.currentTimeMillis();
    Result<String> result = assistant.chat(example.input());
    long latency = System.currentTimeMillis() - start;
    
    return Map.of(
        "output", result.content(),
        "context", LangChain4jSupport.extractTexts(result.sources()),
        "latencyMs", latency,
        "numSources", result.sources().size()
    );
});
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
val task = LangChain4jSupport.customTask { example ->
    val start = System.currentTimeMillis()
    val result = assistant.chat(example.input())
    val latency = System.currentTimeMillis() - start

    mapOf(
        "output" to result.content(),
        "context" to LangChain4jSupport.extractTexts(result.sources()),
        "latencyMs" to latency,
        "numSources" to result.sources().size
    )
}
```

  </TabItem>
</Tabs>


### Context extraction utilities

Pull retrieved context out of a `Result` in two formats:

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
// Simple text extraction
List<String> contextTexts = LangChain4jSupport.extractTexts(result.sources());
// ["Text from doc 1", "Text from doc 2"]

// With metadata (for source attribution)
List<Map<String, Object>> contextsWithMeta = 
    LangChain4jSupport.extractTextsWithMetadata(result.sources());
// [
//   {"text": "...", "metadata": {"source": "doc1.pdf", "page": 5}},
//   {"text": "...", "metadata": {"source": "doc2.pdf", "page": 12}}
// ]
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
// Simple text extraction
val contextTexts = LangChain4jSupport.extractTexts(result.sources())
// ["Text from doc 1", "Text from doc 2"]

// With metadata (for source attribution)
val contextsWithMeta = LangChain4jSupport.extractTextsWithMetadata(result.sources())
// [
//   {"text": "...", "metadata": {"source": "doc1.pdf", "page": 5}},
//   {"text": "...", "metadata": {"source": "doc2.pdf", "page": 12}}
// ]
```

  </TabItem>
</Tabs>

## RAG-specific evaluators

### Faithfulness evaluation

Check that the output stays grounded in the retrieved context:

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
Evaluator faithfulness = FaithfulnessEvaluator.builder()
    .threshold(0.8)
    .judge(judge)
    .contextKey("context")  // Must match Task's context key
    .includeReason(true)
    .build();
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
val faithfulness = faithfulness(judge) {
    threshold = 0.8
    contextKey = "context"  // Must match Task's context key
    includeReason = true
}
```

  </TabItem>
</Tabs>

The evaluator runs three steps:
1. Extracts claims from the actual output.
2. Verifies each claim against the retrieved context.
3. Computes score = (supported claims) / (total claims).

### Multi-dimensional RAG evaluation

Score several quality aspects in one experiment:

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
List<Evaluator> evaluators = List.of(
    // Answer quality
    LLMJudgeEvaluator.builder()
        .name("Answer Quality")
        .criteria("Is the answer helpful and accurate?")
        .evaluationParams(List.of(
            EvalTestCaseParam.INPUT,
            EvalTestCaseParam.ACTUAL_OUTPUT
        ))
        .judge(judge)
        .threshold(0.8)
        .build(),
    
    // Faithfulness to sources
    FaithfulnessEvaluator.builder()
        .name("Faithfulness")
        .threshold(0.85)
        .judge(judge)
        .build(),
    
    // Context relevance
    LLMJudgeEvaluator.builder()
        .name("Context Relevance")
        .criteria("Is the retrieved context relevant to answering the question?")
        .evaluationParams(List.of(
            EvalTestCaseParam.INPUT,
            EvalTestCaseParam.METADATA  // Contains context
        ))
        .judge(judge)
        .threshold(0.75)
        .build()
);
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
val evaluators = evaluators {
    // Answer quality
    llmJudge(judge) {
        name = "Answer Quality"
        criteria = "Is the answer helpful and accurate?"
        params(EvalTestCaseParam.INPUT, EvalTestCaseParam.ACTUAL_OUTPUT)
        threshold = 0.8
    }

    // Faithfulness to sources
    faithfulness(judge) {
        name = "Faithfulness"
        threshold = 0.85
    }

    // Context relevance
    llmJudge(judge) {
        name = "Context Relevance"
        criteria = "Is the retrieved context relevant to answering the question?"
        params(EvalTestCaseParam.INPUT, EvalTestCaseParam.METADATA)
        threshold = 0.75
    }
}
```

  </TabItem>
</Tabs>

## Complete working example

This example sets up an in-memory RAG pipeline, builds a dataset, and runs two evaluators end to end:

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
import dev.dokimos.core.*;
import dev.dokimos.langchain4j.LangChain4jSupport;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.model.embedding.onnx.bgesmallenv15q.BgeSmallEnV15QuantizedEmbeddingModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.Result;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;

public class RAGEvaluation {
    
    public static void main(String[] args) {
        // 1. Set up RAG components
        var embeddingModel = new BgeSmallEnV15QuantizedEmbeddingModel();
        var embeddingStore = new InMemoryEmbeddingStore<TextSegment>();
        
        // Ingest documents
        var documents = List.of(
            Document.from("We offer a 30-day money-back guarantee."),
            Document.from("Standard shipping takes 5-7 business days.")
        );
        
        EmbeddingStoreIngestor.builder()
            .embeddingModel(embeddingModel)
            .embeddingStore(embeddingStore)
            .build()
            .ingest(documents);
        
        // 2. Build AI Service
        interface Assistant {
            Result<String> chat(String userMessage);
        }
        
        Assistant assistant = AiServices.builder(Assistant.class)
            .chatLanguageModel(OpenAiChatModel.builder()
                .apiKey(System.getenv("OPENAI_API_KEY"))
                .modelName("gpt-5.2")
                .build())
            .contentRetriever(EmbeddingStoreContentRetriever.builder()
                .embeddingStore(embeddingStore)
                .embeddingModel(embeddingModel)
                .maxResults(2)
                .build())
            .build();
        
        // 3. Create dataset
        Dataset dataset = Dataset.builder()
            .name("customer-qa")
            .addExample(Example.of(
                "What is the refund policy?", 
                "30-day money-back guarantee"
            ))
            .addExample(Example.of(
                "How long does shipping take?", 
                "5-7 business days"
            ))
            .build();
        
        // 4. Set up evaluation
        var judgeModel = OpenAiChatModel.builder()
            .apiKey(System.getenv("OPENAI_API_KEY"))
            .modelName("gpt-5.2")
            .build();
        
        JudgeLM judge = LangChain4jSupport.asJudge(judgeModel);
        
        List<Evaluator> evaluators = List.of(
            LLMJudgeEvaluator.builder()
                .name("Answer Quality")
                .criteria("Is the answer accurate?")
                .judge(judge)
                .threshold(0.8)
                .build(),
            FaithfulnessEvaluator.builder()
                .threshold(0.7)
                .judge(judge)
                .build()
        );
        
        // 5. Run experiment
        ExperimentResult result = Experiment.builder()
            .name("RAG Evaluation")
            .dataset(dataset)
            .task(LangChain4jSupport.ragTask(assistant::chat))
            .evaluators(evaluators)
            .build()
            .run();
        
        // 6. Display results
        System.out.println("Pass rate: " + 
            String.format("%.0f%%", result.passRate() * 100));
        System.out.println("Answer Quality: " + 
            String.format("%.2f", result.averageScore("Answer Quality")));
        System.out.println("Faithfulness: " + 
            String.format("%.2f", result.averageScore("Faithfulness")));
    }
}
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
import dev.dokimos.kotlin.dsl.dataset
import dev.dokimos.kotlin.dsl.experiment
import dev.dokimos.kotlin.dsl.faithfulness
import dev.dokimos.kotlin.dsl.llmJudge
import dev.dokimos.langchain4j.LangChain4jSupport
import dev.langchain4j.data.document.Document
import dev.langchain4j.model.embedding.onnx.bgesmallenv15q.BgeSmallEnV15QuantizedEmbeddingModel
import dev.langchain4j.model.openai.OpenAiChatModel
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever
import dev.langchain4j.service.AiServices
import dev.langchain4j.service.Result
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore

object RAGEvaluation {
    @JvmStatic
    fun main(args: Array<String>) {
        // 1. Set up RAG components
        val embeddingModel = BgeSmallEnV15QuantizedEmbeddingModel()
        val embeddingStore = InMemoryEmbeddingStore<TextSegment>()

        // Ingest documents
        val documents = listOf(
            Document.from("We offer a 30-day money-back guarantee."),
            Document.from("Standard shipping takes 5-7 business days.")
        )

        EmbeddingStoreIngestor.builder()
            .embeddingModel(embeddingModel)
            .embeddingStore(embeddingStore)
            .build()
            .ingest(documents)

        // 2. Build AI Service
        interface Assistant {
            fun chat(userMessage: String): Result<String>
        }

        val assistant = AiServices.builder(Assistant::class.java)
            .chatLanguageModel(
                OpenAiChatModel.builder()
                    .apiKey(System.getenv("OPENAI_API_KEY"))
                    .modelName("gpt-5.2")
                    .build()
            )
            .contentRetriever(
                EmbeddingStoreContentRetriever.builder()
                    .embeddingStore(embeddingStore)
                    .embeddingModel(embeddingModel)
                    .maxResults(2)
                    .build()
            )
            .build()

        // 3. Create dataset
        val dataset = dataset {
            name = "customer-qa"
            example { 
                input = "What is the refund policy?"
                expected = "30-day money-back guarantee" 
            }
            example { 
                input = "How long does shipping take?"
                expected = "5-7 business days" 
            }
        }

        // 4. Set up evaluation
        val judgeModel = OpenAiChatModel.builder()
            .apiKey(System.getenv("OPENAI_API_KEY"))
            .modelName("gpt-5.2")
            .build()

        val judge = LangChain4jSupport.asJudge(judgeModel)

        val result = experiment {
            name = "RAG Evaluation"
            dataset(dataset)
            task(LangChain4jSupport.ragTask(assistant::chat))
            evaluators {
                llmJudge(judge) {
                    name = "Answer Quality"
                    criteria = "Is the answer accurate?"
                    threshold = 0.8
                }
                faithfulness(judge) {
                    threshold = 0.7
                }
            }
        }.run()

        // 6. Display results
        println("Pass rate: ${"%.0f".format(result.passRate() * 100)}%")
        println("Answer Quality: ${"%.2f".format(result.averageScore("Answer Quality"))}")
        println("Faithfulness: ${"%.2f".format(result.averageScore("Faithfulness"))}")
    }
}
```

  </TabItem>
</Tabs>

## Structured / typed output

When your AI Service returns structured data, such as a record from a typed AI Service method, return that object under `"output"` instead of a string. Compare it with `StructuralMatchEvaluator` (numbers compare by value, so formatting and key order do not count), and read it back type-safely with `actualOutputAs(Record.class)`.

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
record Invoice(String id, double total, List<String> items) {}

// A LangChain4j AI Service can return a typed value directly
interface Extractor {
    Invoice extract(String text);
}

Task task = Task.typed(example -> extractor.extract(example.input()));

Evaluator structural = StructuralMatchEvaluator.builder()
    .name("Invoice Match")
    .threshold(1.0)
    .build();

// In a custom evaluator, read the structured value back
Invoice actual = testCase.actualOutputAs(Invoice.class);
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
data class Invoice(val id: String, val total: Double, val items: List<String>)

// A LangChain4j AI Service can return a typed value directly
interface Extractor {
    fun extract(text: String): Invoice
}

val task = typedTask<Invoice> { example -> extractor.extract(example.input()) }

val structural: Evaluator = StructuralMatchEvaluator.builder()
    .name("Invoice Match")
    .threshold(1.0)
    .build()

// In a custom evaluator, read the structured value back
val actual = testCase.actualOutputAs(Invoice::class.java)
```

  </TabItem>
</Tabs>

See the [Structured & Typed Data](../evaluation/structured-typed-data.md) hub for the full pipeline.

## JUnit integration

Combine this with [JUnit](./junit) to run evaluations as tests:

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
import dev.dokimos.junit.DatasetSource;
import org.junit.jupiter.params.ParameterizedTest;

@ParameterizedTest
@DatasetSource("classpath:datasets/rag-qa.json")
void ragSystemShouldAnswerCorrectly(Example example) {
    // Call your RAG system
    Result<String> result = assistant.chat(example.input());
    
    // Create test case with context
    Map<String, Object> outputs = Map.of(
        "output", result.content(),
        "context", LangChain4jSupport.extractTexts(result.sources())
    );
    EvalTestCase testCase = example.toTestCase(outputs);
    
    // Assert faithfulness
    Assertions.assertEval(testCase, faithfulnessEvaluator);
}
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
import dev.dokimos.junit.DatasetSource
import org.junit.jupiter.params.ParameterizedTest

class RagJUnitTests {
    @ParameterizedTest
    @DatasetSource("classpath:datasets/rag-qa.json")
    fun ragSystemShouldAnswerCorrectly(example: Example) {
        // Call your RAG system
        val result = assistant.chat(example.input())

        // Create test case with context
        val outputs = mapOf(
            "output" to result.content(),
            "context" to LangChain4jSupport.extractTexts(result.sources())
        )
        val testCase = example.toTestCase(outputs)

        // Assert faithfulness
        Assertions.assertEval(testCase, faithfulnessEvaluator)
    }
}
```

  </TabItem>
</Tabs>

## Best practices

**Always return `Result<String>`**: Your AI Service interface must return `Result<String>`, not just `String`. That return type is how LangChain4j hands back the retrieved context.

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
// Good
interface Assistant {
    Result<String> chat(String message);
}

// Will not work (cannot extract context)
interface Assistant {
    String chat(String message);
}
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
// Good
interface Assistant {
    fun chat(message: String): Result<String>
}

// Will not work (cannot extract context)
interface BadAssistant {
    fun chat(message: String): String
}
```

  </TabItem>
</Tabs>

**Use a stronger model for judging**: Judge with GPT-5.2 or similar, even when your application generates answers with a smaller model.

**Track retrieval quality**: Watch how many documents you retrieve and whether they are relevant. Add those metrics with `customTask()`.

**Test different retrieval settings**: Run experiments that compare different `maxResults` values, embedding models, or reranking strategies.
