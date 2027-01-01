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

This module is new, so its API may still change in a minor release. See [API stability](../api-stability).

## Add the dependency

The module needs Dokimos 1.2.0 or later. You also need the [MCP Java SDK](https://github.com/modelcontextprotocol/java-sdk), version 0.16.0 or later. If you use Spring AI or another framework with MCP support, leave out this dependency or use the version that the framework brings.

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
    void callsSucceed() {
        List<ToolCall> calls = List.of(
                server.callTool("get_weather", Map.of("city", "Paris")),
                server.callTool("get_weather", Map.of("city", "Zürich")));

        assertEval(EvalTestCase.builder().actualOutput("toolCalls", calls).build(),
                ToolErrorEvaluator.builder().threshold(1.0).build());
    }

    @Test
    void toolsAreWellDescribed() {
        EvalTestCase testCase = EvalTestCase.builder()
                .metadata("tools", server.toolDefinitions())
                .build();

        assertEval(testCase, ToolDescriptionReliabilityEvaluator.builder().threshold(0.75).build());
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
                ToolDescriptionReliabilityEvaluator.builder().threshold(0.75).build(),
                ToolErrorEvaluator.builder().threshold(1.0).build(),
            )
        }
    }
}
```

  </TabItem>
</Tabs>

Without a judge, `ToolDescriptionReliabilityEvaluator` applies four fixed rules to each tool: every argument has a description, every argument has a `type`, there are at most 5 arguments, and at most 3 of them are optional. The score is the share of rules that pass, averaged over all tools.

With a threshold of `0.75`, one rule per tool can fail. Raise it to `1.0` if your server can meet all of them. Some valid servers cannot, for example because a tool needs more than 5 arguments. An argument that is defined with `$ref` has a `type` if the target has one. With `anyOf`, which many libraries generate for optional arguments, each branch other than `null` needs a `type`. Dokimos 1.2.0 does not follow `$ref` and `anyOf`, so the rule fails there.

A tool without a description of its own scores 0, and the reason names it. If your server has many tools, a single one lowers the average only a little, so the test can still pass with a lower threshold than `1.0`. Dokimos 1.2.0 does not notice a missing description.

Add a judge to also check how clear the descriptions are:

```java
ToolDescriptionReliabilityEvaluator.builder()
    .judge(judge)
    .build();
```

`ToolNameReliabilityEvaluator` checks the names. It expects `snake_case`, so a tool called `getWeather` or `get-weather` loses points although MCP allows both. Use it if you follow that convention.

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

### If the server does not start

On Windows, Java cannot start `npx` directly. Use `stdio("cmd.exe", "/c", "npx", "-y", "my-weather-server")`.

The exception contains the last lines that the server printed to standard error. A common cause is a server that prints a banner or logs to standard output, which only protocol messages may use. `McpServerConnection` then throws and shows the line. The same happens when a tool prints during a call.

### Servers that use HTTP

Create a client with the MCP Java SDK and pass it to `McpSupport`. You close this client yourself. For a server that uses standard input and output, prefer `McpServerConnection`, because the transport of the SDK reports a broken connection only as timeouts.

```java
McpSyncClient client = McpClient.sync(
    HttpClientStreamableHttpTransport.builder("https://weather.example.com").build()).build();

List<ToolDefinition> tools = McpSupport.toToolDefinitions(client);
ToolCall call = McpSupport.callTool(client, "get_weather", Map.of("city", "Paris"));
```

## What a recorded call contains

The result of a `ToolCall` is the text that the tool returned. Content that is not text becomes a placeholder, such as `[image]`. If the tool returned no text, the result is the structured content as JSON, or `[no content]` if there is none.

A failed call has `error: true` in its metadata, so `ToolErrorEvaluator` counts it. `errorType` says what went wrong:

| `errorType` | Meaning |
|---|---|
| `tool` | The tool reported an error with `isError`. A model can read it and try again. |
| `protocol` | The server answered with a protocol error, for example because it does not know the tool. `errorCode` has the code. |
| `timeout` | The server did not answer in time. |
| `crash` | The server process ended during the call. Only `McpServerConnection` can report this. |

If the connection to the server fails or breaks, the call throws an exception instead. This keeps an outage from looking like a bad tool. With `McpServerConnection`, every later call then throws too. A result that does not follow the protocol, such as an unknown content type, also throws, but the connection keeps working.

Some servers report a failure as a normal result. `ToolErrorEvaluator` therefore also counts a result that is a JSON object with an `error` field that is not empty, even if the server did not set `isError`. If `error` is a regular value in your results, such as an error rate, turn this off with `detectJsonErrorField(false)`. To find failures in other texts, set an `errorDetector`.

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
- SDK versions before 2.0 read only a few fields of an input schema, such as `properties` and `required`. They reject some valid schemas, for example with an object in `additionalProperties`. One such tool makes loading all tools fail, so use version 2.0 or later for these servers.
- If a server ends by itself, processes that it started may keep running.
