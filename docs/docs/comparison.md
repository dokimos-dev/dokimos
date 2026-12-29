---
sidebar_position: 6.5
title: "LLM evaluation for Java and Kotlin: the options compared"
sidebar_label: "Comparison"
description: "Which LLM evaluation tool fits a Java or Kotlin project? Dokimos next to evals4j, AgentEval, Rage4J, Quarkus LangChain4j, Spring AI, DeepEval, Ragas and promptfoo."
---

# LLM evaluation for Java and Kotlin: the options compared

This page helps you pick a tool to evaluate an LLM app that is written in Java or Kotlin. It covers libraries for the JVM, the tests that come with Spring AI, LangChain4j and Quarkus, and tools from Python and Node.js.

We maintain Dokimos, so read this page with that in mind. We checked the documentation and the public code of the other projects on 28 December 2026, but we did not run or benchmark them. If something is wrong or out of date, please [open an issue](https://github.com/dokimos-dev/dokimos/issues).

## Which one should I choose?

| Your situation | Look at |
|---|---|
| You want evals in JUnit that work the same way for several AI frameworks | Dokimos, [evals4j](https://github.com/dvarahq/evals4j) or [AgentEval](https://github.com/ByteVeda/agenteval) |
| You write Kotlin, or use Koog, Google ADK or Embabel | Dokimos |
| You use Quarkus | [Quarkus LangChain4j](https://docs.quarkiverse.io/quarkus-langchain4j/dev/testing.html), which has its own evaluation support |
| You use LangChain4j and want to check single answers and tool calls in tests | [`langchain4j-test`](https://docs.langchain4j.dev/tutorials/testing) |
| You use Spring AI and only need to check whether an answer is relevant or supported by the context | [Spring AI's evaluators](https://docs.spring.io/spring-ai/reference/evaluation/evaluators.html) |
| You want to measure how well your judge agrees with people, or record scores on OpenTelemetry traces | [evals4j](https://github.com/dvarahq/evals4j) for both. The [Dokimos server](./server/llm-judge) shows simple agreement with human labels |
| You want to judge images or audio in Java | [evals4j](https://github.com/dvarahq/evals4j) |
| You want ready-made checks for toxicity and bias in Java | [AgentEval](https://github.com/ByteVeda/agenteval) or [evals4j](https://github.com/dvarahq/evals4j). [Tiberius](https://github.com/tiberius-security/tiberius) tests for bias |
| You want to test your app against attacks such as prompt injection | [Tiberius](https://github.com/tiberius-security/tiberius) (Java 21+) or [AgentEval](https://github.com/ByteVeda/agenteval) for Java, or [promptfoo](https://www.promptfoo.dev/docs/red-team/) |
| Your team already works in Python, or you need the widest choice of metrics | [DeepEval](https://github.com/confident-ai/deepeval) or [Ragas](https://github.com/vibrantlabsai/ragas) |
| You want a hosted platform where the whole team looks at results | [LangSmith](https://github.com/langchain-ai/langsmith-java) or [Braintrust](https://github.com/braintrustdata/braintrust-sdk-java), which both have a Java SDK with evals. Both SDKs are in beta |

## JVM libraries side by side

All of these are open source and can be used from a JUnit test. "Not described" means that we did not find it in the project's documentation.

| | Works with | Checks tool calls | Compares with a baseline | Java |
|---|---|---|---|---|
| **Dokimos** | Spring AI, Spring AI Alibaba, LangChain4j, Koog, Google ADK, Embabel, OpenAI SDK, or any client | Yes | Yes, and repeats an example before it fails the build for a single drop | 17+ |
| [evals4j](https://github.com/dvarahq/evals4j) | Spring AI, LangChain4j, or your own `JudgeModel` | Yes | Yes, with a tolerance for the average of each scorer | 17+ |
| [AgentEval](https://github.com/ByteVeda/agenteval) | Spring AI, LangChain4j, LangGraph4j, MCP, or your own code | Yes | Yes, with score snapshots | 21+ |
| [Rage4J](https://github.com/explore-de/rage4j) | LangChain4j | Yes | Not described. It saves results as JSONL and HTML | 21 |
| [Spring AI RAGAS](https://github.com/ai-qa-solutions/spring-ai-ragas) | Spring AI 1.1 | Yes | Not described | 17+ |
| [Quarkus LangChain4j](https://docs.quarkiverse.io/quarkus-langchain4j/dev/testing.html) | Quarkus | Not described as a built-in check | Not in a release yet. A [pull request](https://github.com/quarkiverse/quarkus-langchain4j/pull/3227) is open | 21+ (2.1.0.CR1) |
| [`langchain4j-test`](https://docs.langchain4j.dev/tutorials/testing) | LangChain4j | Yes, as assertions on the tools that an AI Service ran | Not described | 17+ |
| [Spring AI evaluators](https://docs.spring.io/spring-ai/reference/evaluation/evaluators.html) | Spring AI | Not described | Not described | 17+ |

Dokimos also has a [Kotlin DSL](./getting-started/installation), an optional [server](./server/overview) that you host yourself, and a module to [test MCP servers](./integrations/evaluate-mcp-servers). You can call the other libraries from Kotlin through their Java API.

## Is there a DeepEval for Java?

DeepEval has SDKs for Python and TypeScript, but not for Java or Kotlin. You have two options:

1. Use a JVM library. Dokimos, evals4j and AgentEval cover the same basic idea: test cases, metrics, a model as the judge, and a test that fails.
2. Keep DeepEval and call your Java app from Python, for example over HTTP. You then maintain a second language and a running copy of your app in CI, but you get all metrics of DeepEval.

These parts of DeepEval have a counterpart in Dokimos. The prompts and formulas differ, so do not expect the same scores:

| DeepEval | Dokimos |
|---|---|
| `LLMTestCase` | `EvalTestCase` |
| `assert_test` | `Assertions.assertEval` |
| G-Eval | `LLMJudgeEvaluator` |
| Faithfulness | `FaithfulnessEvaluator` |
| Hallucination | `HallucinationEvaluator` |
| Contextual Relevancy | `ContextualRelevanceEvaluator` |
| Tool Correctness | `ToolCorrectnessEvaluator` |
| Task Completion | `TaskCompletionEvaluator` |
| Conversation simulator | `ConversationSimulator` (experimental) |

DeepEval has many metrics that Dokimos does not have, for example for bias, toxicity, summaries, images and voice agents.

## Is there a Ragas for Java?

Ragas is a Python library. Two JVM projects say that it inspired them: [Spring AI RAGAS](https://github.com/ai-qa-solutions/spring-ai-ragas), which follows the metrics of Ragas closely and needs Spring AI, and [Rage4J](https://github.com/explore-de/rage4j). Spring AI RAGAS had its last release in April 2026.

For RAG, Dokimos has these evaluators:

- `FaithfulnessEvaluator` splits the answer into claims and checks each one against the retrieved context.
- `HallucinationEvaluator` measures the share of the answer that the context does not support.
- `ContextualRelevanceEvaluator` scores how relevant each retrieved text is to the question.
- `PrecisionEvaluator` and `RecallEvaluator` compare the retrieved documents with a list of the right ones that you provide. They do not weigh the order of the results.

If you need context precision that takes the ranking into account, evals4j, AgentEval and Spring AI RAGAS have it.

## How do I evaluate a Spring AI application?

Spring AI has an `Evaluator` interface with two implementations. `RelevancyEvaluator` checks whether an answer fits the question and the retrieved context. `FactCheckingEvaluator` checks whether the context supports a claim. Both take one answer at a time, and you call them from your own tests. If that is all you need, you do not need another library.

Dokimos adds datasets, more evaluators, checks of the tool calls of an agent, and a comparison with a baseline. It uses your `ChatClient` and `ChatModel`. See the [Spring AI integration](./integrations/spring-ai).

evals4j, AgentEval and Spring AI RAGAS support Spring AI too.

## How do I evaluate a LangChain4j application?

`langchain4j-test` belongs to LangChain4j. It has mock models, assertions on the tool calls of an AI Service, and a judge for criteria in plain language. The module is experimental. Its [evaluation page](https://docs.langchain4j.dev/tutorials/evaluation) says when a test is enough and when you need an evaluation over many inputs.

Dokimos adds datasets, RAG evaluators and a comparison with a baseline. See the [LangChain4j integration](./integrations/langchain4j). You can use both: `langchain4j-test` for unit tests with a mock model, and Dokimos for evals with a real one.

## How do I evaluate a Quarkus application?

Start with the evaluation support in Quarkus LangChain4j. It loads samples from YAML or JSON, scores them by semantic similarity or with a judge, repeats each sample if you ask for it, and reports a confidence interval.

Dokimos has no Quarkus extension. It can still test a Quarkus app from JUnit, because the task is a function that calls your code. This makes sense if you need its checks of tool calls or its baseline today.

## How do I evaluate a Koog, ADK or Embabel agent?

Dokimos has modules for [Koog](./integrations/koog), [Google ADK for Java and Kotlin](./integrations/adk) and [Embabel](./integrations/embabel). They record the tool calls of an agent, so that the [agent evaluators](./evaluation/agent-evaluation) can check them.

Koog has a test module of its own, which mocks models and tools and checks the graph of an agent. The [evaluation guide of ADK](https://adk.dev/evaluate/) covers ADK for Python.

## Can I use promptfoo with a Java app?

Yes. [promptfoo](https://www.promptfoo.dev/docs/providers/http/) runs on Node.js, reads its test cases from YAML, and can call any app over HTTP. This works well if your app has an HTTP endpoint and you only want to check what goes in and what comes out. It also has red teaming, which Dokimos does not have.

A library on the JVM has an advantage when the test needs to see inside the app: which tools the agent called, which documents it retrieved, or how it behaves with a mocked service. You can also write your own metrics in Java or Kotlin, and debug them in your IDE.

## What Dokimos does not do

- It has no ready-made evaluators for toxicity, bias or personal data. You can describe such a check to the LLM judge in your own words, but you have to test it yourself.
- It has no attack library for security tests.
- It has no built-in evaluator for the similarity of embeddings.
- It does not evaluate images or audio.
- The library does not measure how well a judge agrees with human labels. The optional [server](./server/llm-judge) shows the share of labelled items where both agree.
- It does not write scores to OpenTelemetry traces. It can [send experiments to Langfuse](./integrations/langfuse).
- There is no hosted version. You run the optional server yourself.
- Its regression gate misses many mistakes that happen only some of the time. The [regression gate page](./evaluation/regression-gate#how-often-it-is-wrong) has the numbers.

## Next steps

Try Dokimos with the [quickstart](./getting-started/quickstart). The first three steps need no API key.
