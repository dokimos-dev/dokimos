---
sidebar_position: 8
---

# API stability

This page shows which parts of Dokimos you can rely on, which may still change, and what to expect from a new version.

## Three levels

| Level | What it covers | What to expect |
|---|---|---|
| Stable | Every public type that is not listed below | Breaking changes come only in a [major release](#version-numbers), and the release notes say how to migrate. CI compares the public API of these modules with the last release. |
| Experimental | Types and methods marked `@Experimental` | They are supported, but may change or be removed in any minor release. The release notes say so. |
| Internal | Packages with `internal` in their name | They may change at any time. Do not use them. |

## Experimental parts

- The simulation and generation of conversations: `ConversationSimulator`, `ConversationalApplication`, `SimulatedUser`, `LLMSimulatedUser`, `UserPersonas`, `ScenarioSeed` and `GoldenGenerator`
- `PlanQualityEvaluator` and `PlanAdherenceEvaluator`
- The modules `dokimos-adk-java`, `dokimos-adk-kotlin`, `dokimos-embabel`, `dokimos-openai`, `dokimos-server-client`, `dokimos-spring-ai-agent` and `dokimos-spring-ai-alibaba`

The Kotlin functions for these types, such as `simulator` and `planQuality`, are experimental too. Scoring a conversation with `TrajectoryEvaluator` is stable.

## Version numbers

All modules and the server share one version number, and are released together. The number tells you what a release can contain:

| Release | Example | What it can contain |
|---|---|---|
| Patch | 1.2.3 to 1.2.4 | Bug fixes. A fix can change a score or a result that was wrong before. |
| Minor | 1.2.4 to 1.3.0 | New features, deprecations, changes to experimental parts, and a new range of framework versions |
| Major | 1.3.0 to 2.0.0 | Breaking changes to stable parts, and a higher minimum Java version |

While the version starts with `0.`, a minor release can also contain breaking changes. The release notes say how to migrate.

A stable type or method is deprecated before it is removed. The deprecation comes in a minor release and names the replacement, and the removal comes in a major release at the earliest.

Bug fixes and security fixes go into the newest release. We do not update older ones.

## What a stable type may still do

- **Records**, such as `EvalResult`, can get new fields. The old constructors keep working, but a record pattern such as `case EvalResult(var name, ...)` stops compiling. Use the accessors instead.
- **Enums** can get new constants. Add a default branch when you switch over one.
- **Interfaces** that you implement, such as `Evaluator` or `Reporter`, only get new methods with a default implementation.
- **Defaults and judge prompts** can change, for example how often the regression gate runs an example. The release notes say so.

Three file formats are stable as well. New versions read old [baseline files](./evaluation/regression-gate#the-baseline-file). The fields of the [verdict JSON](./evaluation/regression-gate#in-ci) and of the [exported JSON](./evaluation/experiments#json-format) keep their names and meaning. All of them can get new fields.

## The server

The same rules apply to these parts of the [server](./server/overview):

- **Database**: a new server upgrades the database of an older one when it starts. Going back to an older server is not supported, so make a backup first.
- **HTTP API**: the endpoints under `/api/v1` and the fields in their responses keep their names and meaning. They can get new fields, so ignore the ones you do not know.
- **Reporter**: a new server accepts results from older versions of `dokimos-server-client`. Update the server before the libraries.
- **Settings**: the settings on the [configuration page](./server/configuration) keep working. Spring Boot properties follow the rules of Spring Boot.

The web UI can change in any release. The MCP server is not covered by this page.

## Supported versions

Dokimos needs Java 17 or later, and `dokimos-embabel` needs Java 21 or later. CI tests Java 17, 21 and 25.

You bring your own framework. CI tests each module with the oldest and the newest version in this table, and with some in between:

| Module | Framework | Versions |
|---|---|---|
| `dokimos-junit` | JUnit | 5.10.3 to 6.0.1 |
| `dokimos-spring-ai` | Spring AI | 1.1.2 to 2.1.1 |
| `dokimos-langchain4j` | LangChain4j | 1.9.1 to 1.25.0 |
| `dokimos-koog` | Koog | 0.6.4 to 1.5.0 |
| `dokimos-adk-java` | Google ADK for Java | 2.0.0 to 2.0.1 |
| `dokimos-adk-kotlin` | Google ADK for Kotlin | 2.0.0 to 2.2.0 |
| `dokimos-embabel` | Embabel | 0.3.5 to 1.5.6 |
| `dokimos-spring-ai-alibaba` | Spring AI Alibaba | 1.1.2.3 to 2.1.0.1 |
| `dokimos-spring-ai-agent` | Spring AI Agent | 0.8.1 |
| `dokimos-openai` | OpenAI Java SDK | 4.11.0 to 4.119.0, not 5.x |

Newer versions often work too, but we have not tested them.

The signatures of the stable Dokimos adapters stay the same, but they use types of the frameworks, which follow their own rules. The range of supported framework versions can move in a minor release, and the release notes say so.

Use the same version for all Dokimos modules. The [BOM](./getting-started/installation#set-the-version-once) does this for you.
