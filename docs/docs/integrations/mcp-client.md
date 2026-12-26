---
sidebar_position: 9
sidebar_label: MCP servers
description: Check the tools of an MCP server from a Java or Kotlin test, and record calls to them.
---

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

# Evaluate MCP servers

This page shows you how to test a server that you built with the [Model Context Protocol](https://modelcontextprotocol.io). `dokimos-mcp-client` connects to the server, loads its tools and records calls to them. The [agent evaluators](../evaluation/agent-evaluation) then answer two questions:

- Are the tools named and described well enough for a model to use them?
- Do the calls succeed?

The server can be written in any language. If you want to run Dokimos evaluations from an AI agent instead, use the [Dokimos MCP server](../mcp-server).

:::caution Experimental
This module is new and may change in any minor release.
:::

## Add the dependency

The module needs Dokimos 1.2.0 or later. You also need the [MCP Java SDK](https://github.com/modelcontextprotocol/java-sdk), version 0.17.0 or later. If you use Spring AI or another framework with MCP support, leave out this dependency or use the version that the framework brings.

### Maven

```xml title="pom.xml"
        <dependency>
            <groupId>dev.dokimos</groupId>
            <artifactId>dokimos-mcp-client</artifactId>
            <version>${dokimos.version}</version>
            <scope>test</scope>
        </dependency>
        <dependency>
            <groupId>io.modelcontextprotocol.sdk</groupId>
            <artifactId>mcp</artifactId>
            <version>2.2.1</version>
            <scope>test</scope>
        </dependency>
```

### Gradle (Groovy DSL)

```groovy title="build.gradle"
    testImplementation "dev.dokimos:dokimos-mcp-client:${dokimosVersion}"
    testImplementation 'io.modelcontextprotocol.sdk:mcp:2.2.1'
```

## Test a server

`McpServerConnection.stdio` starts a local server with the given command and stops it when you close the connection. This test runs without a model, so it needs no API key. Replace the command, the tool and its arguments with your own.

<Tabs groupId="lang" defaultValue="java">
  <TabItem value="java" label="Java">

```java title="src/test/java/McpServerTest.java"
import static dev.dokimos.core.Assertions.assertEval;

import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.evaluators.agents.ToolDescriptionReliabilityEvaluator;
import dev.dokimos.core.evaluators.agents.ToolErrorEvaluator;
import dev.dokimos.core.evaluators.agents.ToolNameReliabilityEvaluator;
import dev.dokimos.mcp.client.McpServerConnection;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class McpServerTest {

    private static McpServerConnection server;

    @BeforeAll
    static void startServer() {
        server = McpServerConnection.stdio("npx", "-y", "my-weather-server");
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void toolsAreWellDescribed() {
        EvalTestCase testCase = EvalTestCase.builder()
                .metadata("tools", server.toolDefinitions())
                .build();

        assertEval(testCase,
                ToolNameReliabilityEvaluator.builder().threshold(1.0).build(),
                ToolDescriptionReliabilityEvaluator.builder().threshold(1.0).build());
    }

    @Test
    void callsSucceed() {
        List<ToolCall> calls = List.of(
                server.callTool("get_weather", Map.of("city", "Paris")),
                server.callTool("get_weather", Map.of("city", "Zürich")));

        assertEval(EvalTestCase.builder().actualOutput("toolCalls", calls).build(),
                ToolErrorEvaluator.builder().threshold(1.0).build());
    }
}
```

  </TabItem>
  <TabItem value="kotlin" label="Kotlin">

```kotlin
import dev.dokimos.core.Assertions.assertEval
import dev.dokimos.core.EvalTestCase
import dev.dokimos.core.evaluators.agents.ToolDescriptionReliabilityEvaluator
import dev.dokimos.core.evaluators.agents.ToolErrorEvaluator
import dev.dokimos.mcp.client.McpServerConnection
import org.junit.jupiter.api.Test

class McpServerTest {
    @Test
    fun `tools are described and work`() {
        McpServerConnection.stdio("npx", "-y", "my-weather-server").use { server ->
            val testCase = EvalTestCase.builder()
                .metadata("tools", server.toolDefinitions())
                .actualOutput("toolCalls", listOf(server.callTool("get_weather", mapOf("city" to "Paris"))))
                .build()

            assertEval(
                testCase,
                ToolDescriptionReliabilityEvaluator.builder().threshold(1.0).build(),
                ToolErrorEvaluator.builder().threshold(1.0).build(),
            )
        }
    }
}
```

  </TabItem>
</Tabs>

Without a judge, the evaluators apply only their fixed rules. For example, they check that every argument has a type and a description. They do not notice a tool without a description of its own. Add a judge to also check how clear the names and descriptions are:

```java
ToolDescriptionReliabilityEvaluator.builder()
    .judge(judge)
    .build();
```

A runnable version with a small server is in [the examples](https://github.com/dokimos-dev/dokimos/tree/master/dokimos-examples#15-mcp-server-evaluation).

### Timeouts and environment

The start and each call may take 30 seconds. To change that, or to set environment variables, pass the `ServerParameters` of the SDK:

```java
ServerParameters parameters = ServerParameters.builder("uvx")
    .args("my-weather-server")
    .addEnvVar("WEATHER_API_KEY", "test")
    .build();

McpServerConnection server = McpServerConnection.stdio(parameters, Duration.ofMinutes(1));
```

The server gets only basic variables of your test environment, such as `PATH` and `HOME`, so your API keys stay private. Add every other variable that it needs, as above.

### Servers that use HTTP

Create a client with the MCP Java SDK and pass it to `McpSupport`. You close this client yourself.

```java
McpSyncClient client = McpClient.sync(
    HttpClientStreamableHttpTransport.builder("https://weather.example.com").build()).build();

List<ToolDefinition> tools = McpSupport.toToolDefinitions(client);
ToolCall call = McpSupport.callTool(client, "get_weather", Map.of("city", "Paris"));
```

## What a recorded call contains

The result of a `ToolCall` is the text that the tool returned. Content that is not text becomes a placeholder, such as `[image]`. If the tool returned nothing, the result is `[no content]`, or the structured content as JSON if there is some.

A failed call has `error: true` in its metadata, so `ToolErrorEvaluator` counts it. `errorType` says what went wrong:

| `errorType` | Meaning |
|---|---|
| `tool` | The tool reported an error with `isError`. A model can read it and try again. |
| `protocol` | The server answered with a protocol error, for example because it does not know the tool. `errorCode` has the code. |
| `timeout` | The server did not answer in time. |
| `crash` | The server process ended during the call. Only `McpServerConnection` can report this. |

If the client cannot reach the server at all, the call throws an exception instead. This keeps an outage from looking like a bad tool.

Some servers report a failure as a normal text. `ToolErrorEvaluator` finds it if the text is a JSON object with an `error` field. For everything else, give it an `errorDetector`.

## Score the calls of an agent

If your agent already uses the MCP Java SDK, convert its calls with `McpSupport.toToolCall` and build an `AgentTrace`. The other agent evaluators, such as `ToolCorrectnessEvaluator`, can then compare them with the calls you expect:

```java
CallToolResult result = client.callTool(request);

AgentTrace trace = AgentTrace.builder()
    .addToolCall(McpSupport.toToolCall(request.name(), request.arguments(), result))
    .build();
EvalTestCase testCase = trace.toTestCase(userInput, McpSupport.toToolDefinitions(client));
```

If you use an agent framework, its [integration](../evaluation/agent-evaluation#extracting-traces-from-your-framework) records these calls for you.

## Limits

- The module uses the clients in `io.modelcontextprotocol.client`, which support protocol versions up to 2025-11-25. It does not support the clients in `io.modelcontextprotocol.modern`.
- With SDK versions before 2.0, the input schema of a tool contains only the fields that those versions know, such as `properties` and `required`.
