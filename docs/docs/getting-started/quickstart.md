---
sidebar_position: 0
title: Quickstart
description: "Write a first LLM eval in Java with JUnit, from an empty folder to a test that fails when the app gets worse. The first three steps need no API key."
---

# Quickstart

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

Write your first eval, watch it fail when the app gets worse, and then do the same with a real agent. The first three steps need no API key and no Spring. You need Java 17 or newer, and Maven or Gradle.

The example is a support app that sends each message to the right team.

## Step 1: Write an eval

Create an empty folder with these files. If you already have a project, add only the `dokimos-junit` dependency, and see the [JUnit page](../integrations/junit#quick-start) for projects on JUnit 5.

<Tabs groupId="build-tool">
<TabItem value="maven" label="Maven" default>

```xml title="pom.xml"
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
    <modelVersion>4.0.0</modelVersion>
    <groupId>com.example</groupId>
    <artifactId>first-eval</artifactId>
    <version>1.0</version>

    <properties>
        <maven.compiler.release>17</maven.compiler.release>
        <maven.compiler.parameters>true</maven.compiler.parameters>
    </properties>

    <dependencies>
        <dependency>
            <groupId>dev.dokimos</groupId>
            <artifactId>dokimos-junit</artifactId>
            <version>${dokimos.version}</version>
            <scope>test</scope>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <artifactId>maven-surefire-plugin</artifactId>
                <version>3.5.4</version>
            </plugin>
        </plugins>
    </build>
</project>
```

</TabItem>
<TabItem value="gradle" label="Gradle">

```groovy title="build.gradle"
plugins {
    id 'java'
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation "dev.dokimos:dokimos-junit:${dokimosVersion}"
    testImplementation 'org.junit.jupiter:junit-jupiter:6.0.1'
    testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
}

tasks.withType(JavaCompile) {
    options.compilerArgs << '-parameters'
}

test {
    useJUnitPlatform()
    testLogging {
        exceptionFormat = 'full'
    }
}
```

</TabItem>
</Tabs>

This class stands in for your app. In a real app, a model would pick the team.

```java title="src/main/java/TicketRouter.java"
public class TicketRouter {

    public String route(String message) {
        String text = message.toLowerCase();
        if (text.contains("refund") || text.contains("charged")) {
            return "billing";
        }
        if (text.contains("package") || text.contains("delivery") ) {
            return "shipping";
        }
        return "account";
    }
}
```

The eval runs the app on four messages and compares each answer with the expected one.

```java title="src/test/java/TicketRouterTest.java"
import static dev.dokimos.core.Assertions.assertEval;

import dev.dokimos.core.Example;
import dev.dokimos.core.evaluators.ExactMatchEvaluator;
import dev.dokimos.junit.DatasetSource;
import org.junit.jupiter.params.ParameterizedTest;

class TicketRouterTest {

    private final TicketRouter router = new TicketRouter();

    @ParameterizedTest
    @DatasetSource(json = """
            {
              "examples": [
                {"input": "I was charged twice", "expectedOutput": "billing"},
                {"input": "Can I get a refund?", "expectedOutput": "billing"},
                {"input": "Where is my package?", "expectedOutput": "shipping"},
                {"input": "I forgot my password", "expectedOutput": "account"}
              ]
            }
            """)
    void routesTickets(Example example) {
        String team = router.route(example.input());

        assertEval(example.toTestCase(team), ExactMatchEvaluator.builder().build());
    }
}
```

Run it with `mvn test`, or with `gradle test`. All four examples pass.

## Step 2: Break the app

An eval is only useful if it fails when the app gets worse. In `TicketRouter`, change the shipping rule so that it no longer knows the word "package":

```java title="TicketRouter.java, broken on purpose"
if (text.contains("parcel") || text.contains("delivery")) {
```

Run the tests again. The build fails and shows what went wrong:

```text title="Output"
Evaluation 'Exact Match' failed: score=0.00 (threshold=1.00), reason=The actual and expected outputs are different.
  Input:    Where is my package?
  Expected: shipping
  Actual:   account
```

Change the word back before you go on.

## Step 3: Allow known mistakes, but no new ones

The first test expects every answer to be right. An app that uses a model rarely gets there. A regression gate asks a different question: is the app worse than before?

The last example below goes wrong today, because the app sees "refund" first. The gate accepts that and still catches new mistakes.

```java title="src/test/java/TicketRouterGateTest.java"
import static dev.dokimos.core.Assertions.assertNoRegression;

import dev.dokimos.core.Dataset;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.evaluators.ExactMatchEvaluator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TicketRouterGateTest {

    private final TicketRouter router = new TicketRouter();

    @Test
    void routingDidNotGetWorse() {
        Experiment experiment = Experiment.builder()
                .name("ticket-router")
                .dataset(Dataset.builder()
                        .addExample(Example.of("I was charged twice", "billing"))
                        .addExample(Example.of("Where is my package?", "shipping"))
                        .addExample(Example.of("I forgot my password", "account"))
                        .addExample(Example.of("Cancel the delivery and refund me", "shipping"))
                        .build())
                .task(example -> Map.of("output", router.route(example.input())))
                .evaluators(List.of(ExactMatchEvaluator.builder().build()))
                .build();

        assertNoRegression(experiment);
    }
}
```

The first run on your machine passes and writes `src/test/resources/dokimos/baselines/ticket-router.json`. Commit this file. It holds the scores that later runs are compared with.

Now break the app as in step 2 and run the tests again. The gate names the example that got worse:

```text title="Output"
Eval gate FAILED: pass rate 75% -> 50% (-25 pts).
Regressed cases: item-1 Exact Match 1->0 (Where is my package?)
```

The gate runs in CI like any other test. Change the word back before you go on.

## Step 4: Test a real agent

The same gate works for an agent that calls a model and uses tools. This step uses Spring AI and an OpenAI key. For other frameworks, see the pages under Integrations.

Add these dependencies:

<Tabs groupId="build-tool">
<TabItem value="maven" label="Maven" default>

```xml title="pom.xml (dependencies)"
<dependency>
    <groupId>dev.dokimos</groupId>
    <artifactId>dokimos-spring-ai</artifactId>
    <version>${dokimos.version}</version>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-openai</artifactId>
    <version>1.1.6</version>
</dependency>
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-client-chat</artifactId>
    <version>1.1.6</version>
</dependency>
```

</TabItem>
<TabItem value="gradle" label="Gradle">

```groovy title="build.gradle (dependencies)"
implementation 'org.springframework.ai:spring-ai-openai:1.1.6'
implementation 'org.springframework.ai:spring-ai-client-chat:1.1.6'
testImplementation "dev.dokimos:dokimos-spring-ai:${dokimosVersion}"
```

</TabItem>
</Tabs>

The agent can look up orders. The build files above compile with `-parameters`. If yours does not, add that option, because the model otherwise sees the tool's argument as `arg0`.

```java title="src/main/java/SupportAgent.java"
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.annotation.Tool;

public class SupportAgent {

    static class OrderTools {

        @Tool(description = "Looks up the status of an order by its number")
        String orderStatus(String orderNumber) {
            return "1001".equals(orderNumber) ? "Ships tomorrow" : "Unknown order";
        }
    }

    public static ChatClient create(ChatModel model) {
        return ChatClient.builder(model)
                .defaultSystem("You are a support agent. Look up orders before you talk about them.")
                .defaultTools(new OrderTools())
                .build();
    }
}
```

The test checks two things: whether the agent called the right tool, and whether a second model finds the answer helpful. `SpringAiSupport.agentTask(...)` runs the agent and records its tool calls.

```java title="src/test/java/SupportAgentTest.java"
import static dev.dokimos.core.Assertions.assertNoRegression;

import dev.dokimos.core.Dataset;
import dev.dokimos.core.EvalTestCaseParam;
import dev.dokimos.core.Example;
import dev.dokimos.core.Experiment;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.evaluators.LLMJudgeEvaluator;
import dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator;
import dev.dokimos.springai.SpringAiSupport;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;

@EnabledIfEnvironmentVariable(named = "OPENAI_API_KEY", matches = ".+")
class SupportAgentTest {

    private final ChatModel model = OpenAiChatModel.builder()
            .openAiApi(OpenAiApi.builder().apiKey(System.getenv("OPENAI_API_KEY")).build())
            .defaultOptions(OpenAiChatOptions.builder().model("gpt-5.4-mini").build())
            .build();

    @Test
    void agentDidNotGetWorse() {
        Experiment experiment = Experiment.builder()
                .name("support-agent")
                .dataset(Dataset.builder()
                        .addExample(example("Where is order 1001?", ToolCall.of("orderStatus", Map.of())))
                        .addExample(example("Has order 1001 shipped yet?", ToolCall.of("orderStatus", Map.of())))
                        .addExample(example("Thanks, that is all!"))
                        .build())
                .task(SpringAiSupport.agentTask(SupportAgent.create(model)))
                .evaluators(List.of(
                        ToolCorrectnessEvaluator.builder().build(),
                        LLMJudgeEvaluator.builder()
                                .name("Helpful")
                                .criteria("Is the answer polite and does it fit the message?")
                                .evaluationParams(List.of(EvalTestCaseParam.INPUT, EvalTestCaseParam.ACTUAL_OUTPUT))
                                .judge(SpringAiSupport.asJudge(model))
                                .build()))
                .build();

        assertNoRegression(experiment);
    }

    private static Example example(String message, ToolCall... expectedCalls) {
        return Example.builder()
                .input("input", message)
                .expectedOutput("toolCalls", List.of(expectedCalls))
                .build();
    }
}
```

Set `OPENAI_API_KEY` and run the tests. With Gradle, use `gradle test --rerun`, because Gradle skips tests when no file changed. The first run writes the baseline and calls the agent ten times for each example, so that the gate learns how much the scores vary without a change.

To see the gate catch a real problem, remove the `.defaultTools(...)` line from the agent. It can no longer look up orders, so the gate fails:

```text title="Output"
Regressed cases: item-0 Tool Correctness 1->0 (Where is order 1001?), item-1 Tool Correctness 1->0 (Has order 1001 shipped yet?)
```

Without the key, JUnit skips this test. To run it in CI, add the key as a secret.

## Next steps

- [Regression gate](../evaluation/regression-gate) explains how the gate separates a real drop from noise, and how to show the result on a pull request.
- [Evaluators](../evaluation/evaluators) lists the built-in checks for answers, retrieval and agents.
- [JUnit integration](../integrations/junit) shows how to load examples from a file, and has Kotlin samples.
