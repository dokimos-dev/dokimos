---
sidebar_position: 1
title: "Install Dokimos with Maven or Gradle"
sidebar_label: "Installation"
description: "Add Dokimos to a Java or Kotlin project with Maven or Gradle: the core library, the Kotlin DSL, JUnit, the BOM, and the modules for each AI framework."
---

# Setup Dokimos in Java / Kotlin

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

This page shows you how to add Dokimos to a Java or Kotlin project. To start from an empty folder, follow the [Quickstart](./quickstart) instead.

You only need one dependency to start: `dokimos-core`. Kotlin users add a second one for the DSL. Integrations (JUnit, LangChain4j, Spring AI, Spring AI Alibaba, Google ADK for Java, Google ADK for Kotlin, Koog, Embabel, OpenAI Java SDK) are extra dependencies you add when you want them.

## Step 1: Add the core dependency

Pick your build tool and DSL. Kotlin projects also add the `dokimos-kotlin` DSL.

<Tabs groupId="build-tool">
<TabItem value="maven" label="Maven" default>

Add this to your `pom.xml`:

```xml
<dependency>
    <groupId>dev.dokimos</groupId>
    <artifactId>dokimos-core</artifactId>
    <version>${dokimos.version}</version>
</dependency>
```

Kotlin projects also add the DSL:

```xml
<dependency>
    <groupId>dev.dokimos</groupId>
    <artifactId>dokimos-kotlin</artifactId>
    <version>${dokimos.version}</version>
</dependency>
```

</TabItem>
<TabItem value="gradle" label="Gradle (Groovy)">

Add this to your `build.gradle`:

```groovy
implementation "dev.dokimos:dokimos-core:${dokimosVersion}"
```

Kotlin projects also add the DSL:

```groovy
implementation "dev.dokimos:dokimos-kotlin:${dokimosVersion}"
```

</TabItem>
<TabItem value="gradle-kotlin" label="Gradle (Kotlin)">

Add this to your `build.gradle.kts`:

```kotlin
implementation("dev.dokimos:dokimos-core:${dokimosVersion}")
```

Kotlin projects also add the DSL:

```kotlin
implementation("dev.dokimos:dokimos-kotlin:${dokimosVersion}")
```

</TabItem>
</Tabs>

Dokimos is published to Maven Central under the `dev.dokimos` group. The snippets on dokimos.dev show the latest release. In the source files on GitHub, they contain a placeholder that you replace with it.

## Step 2: Add an integration (optional)

Dokimos ships separate dependencies for the tools you already use. Add one only when you need it.

| Integration           | Artifact                    | Docs                                                               |
| --------------------- | --------------------------- | ------------------------------------------------------------------ |
| JUnit 5 / 6           | `dokimos-junit`             | [JUnit Integration](../integrations/junit)                         |
| LangChain4j           | `dokimos-langchain4j`       | [LangChain4j Integration](../integrations/langchain4j)             |
| OpenAI Java SDK       | `dokimos-openai`            | [OpenAI Integration](../integrations/openai)                       |
| Spring AI             | `dokimos-spring-ai`         | [Spring AI Integration](../integrations/spring-ai)                 |
| Spring AI Agent       | `dokimos-spring-ai-agent`   | [Spring AI Agent Integration](../integrations/spring-ai-agent)     |
| Spring AI Alibaba     | `dokimos-spring-ai-alibaba` | [Spring AI Alibaba Integration](../integrations/spring-ai-alibaba) |
| Google ADK for Java   | `dokimos-adk-java`          | [Google ADK Integration](../integrations/adk)                      |
| Google ADK for Kotlin | `dokimos-adk-kotlin`        | [Google ADK Integration](../integrations/adk)                      |
| Koog                  | `dokimos-koog`              | [Koog Integration](../integrations/koog)                           |
| Embabel (Java 21+)    | `dokimos-embabel`           | [Embabel Integration](../integrations/embabel)                     |
| Langfuse              | `dokimos-langfuse`          | [Langfuse Integration](../integrations/langfuse)                   |
| MCP servers           | `dokimos-mcp-client`        | [Evaluate MCP servers](../integrations/evaluate-mcp-servers)       |

Each integration page lists its exact dependency block. For example, to run evaluations as JUnit tests:

<Tabs groupId="build-tool">
<TabItem value="maven" label="Maven" default>

```xml
<dependency>
    <groupId>dev.dokimos</groupId>
    <artifactId>dokimos-junit</artifactId>
    <version>${dokimos.version}</version>
</dependency>
```

</TabItem>
<TabItem value="gradle" label="Gradle (Groovy)">

```groovy
testImplementation "dev.dokimos:dokimos-junit:${dokimosVersion}"
```

</TabItem>
<TabItem value="gradle-kotlin" label="Gradle (Kotlin)">

```kotlin
testImplementation("dev.dokimos:dokimos-junit:${dokimosVersion}")
```

</TabItem>
</Tabs>

## Set the version once

If you use several Dokimos modules, import the BOM. Then you set the version in one place and leave it out everywhere else. The BOM is available from version 0.36.0.

<Tabs groupId="build-tool">
<TabItem value="maven" label="Maven" default>

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>dev.dokimos</groupId>
            <artifactId>dokimos-bom</artifactId>
            <version>${dokimos.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>
```

</TabItem>
<TabItem value="gradle" label="Gradle (Groovy)">

```groovy
testImplementation platform("dev.dokimos:dokimos-bom:${dokimosVersion}")
testImplementation 'dev.dokimos:dokimos-junit'
testImplementation 'dev.dokimos:dokimos-spring-ai'
```

</TabItem>
<TabItem value="gradle-kotlin" label="Gradle (Kotlin)">

```kotlin
testImplementation(platform("dev.dokimos:dokimos-bom:${dokimosVersion}"))
testImplementation("dev.dokimos:dokimos-junit")
testImplementation("dev.dokimos:dokimos-spring-ai")
```

</TabItem>
</Tabs>

See [API stability](../api-stability#version-numbers) for what a new version can change.

## Next steps

You are set up. Now write your first evaluation:

- [Your first evaluation](./evaluation) covers the core concepts: datasets, evaluators, tasks, and experiments.
- [JUnit Integration](../integrations/junit) walks through evaluating LLM output in a test.
- Read the integration page that matches your stack: [LangChain4j](../integrations/langchain4j), [Spring AI](../integrations/spring-ai), [Spring AI Agent](../integrations/spring-ai-agent), [Spring AI Alibaba](../integrations/spring-ai-alibaba), [Google ADK](../integrations/adk), [Koog](../integrations/koog), or [Embabel](../integrations/embabel).
