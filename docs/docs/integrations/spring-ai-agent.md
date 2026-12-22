---
sidebar_position: 4
---

# Spring AI Agent Integration

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

This page shows you how to evaluate an agent built with [Spring AI Agent](https://github.com/spring-projects-experimental/spring-ai-agent). Dokimos runs the agent, records its tool calls and answer as an `AgentTrace`, and scores them with the [agent evaluators](../evaluation/agent-evaluation).

If your agent is a plain Spring AI `ChatClient`, use the [Spring AI integration](./spring-ai#evaluate-tool-calling-agents) instead.

:::caution Experimental
Spring AI Agent is still incubating and its API may change. This integration may change with it in any Dokimos release.
:::

## Add the dependency

The integration needs Spring AI Agent 0.8.1 or later, which needs Spring AI 2.1. You bring your own version of both.

### Maven

```xml
<dependency>
    <groupId>dev.dokimos</groupId>
    <artifactId>dokimos-spring-ai-agent</artifactId>
    <version>${dokimos.version}</version>
</dependency>
<dependency>
    <groupId>org.springframework.experimental.ai</groupId>
    <artifactId>spring-ai-agent</artifactId>
    <version>0.8.1</version>
</dependency>
```

### Gradle (Groovy DSL)

```groovy
implementation 'dev.dokimos:dokimos-spring-ai-agent:${dokimosVersion}'
implementation 'org.springframework.experimental.ai:spring-ai-agent:0.8.1'
```

## Evaluate an agent on a dataset

`SpringAiAgentSupport.agentTask(agent)` runs the agent for each example. It works with every `Agent` that takes a string, such as a `ChatClientAgent` or a `ModelGraphAgent`.

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java
import dev.dokimos.core.*;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator;
import dev.dokimos.springai.agent.SpringAiAgentSupport;
import java.util.List;
import java.util.Map;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.graph.ModelGraphAgent;
import org.springframework.ai.agent.graph.builtins.ToolCallLoop;

Agent<String, String> agent = ModelGraphAgent.builder(ToolCallLoop.create(), chatModel)
    .tools(new WeatherTools())
    .build();

Dataset dataset = Dataset.builder()
    .name("weather-questions")
    .addExample(Example.builder()
        .input("input", "What's the weather in Paris?")
        .expectedOutput("toolCalls", List.of(ToolCall.of("weather", Map.of())))
        .build())
    .build();

ExperimentResult result = Experiment.builder()
    .name("weather-agent")
    .dataset(dataset)
    .task(SpringAiAgentSupport.agentTask(agent))
    .evaluators(List.of(ToolCorrectnessEvaluator.builder().build()))
    .build()
    .run();
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
import dev.dokimos.core.Dataset
import dev.dokimos.core.Example
import dev.dokimos.core.Experiment
import dev.dokimos.core.agents.ToolCall
import dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator
import dev.dokimos.springai.agent.SpringAiAgentSupport
import org.springframework.ai.agent.Agent
import org.springframework.ai.agent.graph.ModelGraphAgent
import org.springframework.ai.agent.graph.builtins.ToolCallLoop

val agent: Agent<String, String> = ModelGraphAgent.builder(ToolCallLoop.create(), chatModel)
    .tools(WeatherTools())
    .build()

val dataset = Dataset.builder()
    .name("weather-questions")
    .addExample(
        Example.builder()
            .input("input", "What's the weather in Paris?")
            .expectedOutput("toolCalls", listOf(ToolCall.of("weather", mapOf())))
            .build()
    )
    .build()

val result = Experiment.builder()
    .name("weather-agent")
    .dataset(dataset)
    .task(SpringAiAgentSupport.agentTask(agent))
    .evaluators(listOf(ToolCorrectnessEvaluator.builder().build()))
    .build()
    .run()
```

  </TabItem>
</Tabs>

To also record tokens, latency and cost, pass `SpringAiAgentSupport.measuredAgentTask(agent, modelId, prices)` to `.measuredTask(...)`. The tokens include the model calls of subagents.

## Record a single run

`toAgentTrace` runs the agent once. Use it when the agent's input is not a string.

```java
AgentTrace trace = SpringAiAgentSupport.toAgentTrace(agent, "What's the weather in Paris?");
```

## The recorded trace

Tool calls are recorded in the order they finish. A tool call made by a subagent is part of the trace, and its metadata entry `path` names the subagent, for example `forecaster/`. When a tool throws, its call is recorded with the result `{"error": "<message>"}`, and `ToolErrorEvaluator` counts it as failed.

An answer that is not a string is recorded as JSON.

Each run starts a new session, so examples do not share a conversation. If the agent fails or stops to wait for human input, the call throws an exception and returns no trace.
