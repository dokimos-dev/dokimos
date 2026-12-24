---
sidebar_position: 8
---

# API stability

This page shows which parts of Dokimos you can rely on, and which may still change.

## Three levels

| Level | What it covers | What to expect |
|---|---|---|
| Stable | Every public type that is not listed below | We avoid breaking changes. If one is needed, the release notes say how to migrate. CI compares the public API of these modules with the last release. |
| Experimental | Types and methods marked `@Experimental` | They are supported, but may change or be removed in any minor release. The release notes say so. |
| Internal | Packages with `internal` in their name | They may change at any time. Do not use them. |

## Experimental parts

- The simulation and generation of conversations: `ConversationSimulator`, `ConversationalApplication`, `SimulatedUser`, `LLMSimulatedUser`, `UserPersonas`, `ScenarioSeed` and `GoldenGenerator`
- `PlanQualityEvaluator` and `PlanAdherenceEvaluator`
- The modules `dokimos-adk-java`, `dokimos-adk-kotlin`, `dokimos-embabel`, `dokimos-openai`, `dokimos-server-client`, `dokimos-spring-ai-agent` and `dokimos-spring-ai-alibaba`

The Kotlin functions for these types, such as `simulator` and `planQuality`, are experimental too. Scoring a conversation with `TrajectoryEvaluator` is stable.

The server, its web UI and its HTTP API, and the MCP server are applications, not libraries. This page does not cover them.

## What a stable type may still do

- **Records**, such as `EvalResult`, can get new fields. The old constructors keep working, but a record pattern such as `case EvalResult(var name, ...)` stops compiling. Use the accessors instead.
- **Enums** can get new constants. Add a default branch when you switch over one.
- **Interfaces** that you implement, such as `Evaluator` or `Reporter`, only get new methods with a default implementation.
- **Defaults and judge prompts** can change, for example how often the regression gate runs an example. The release notes say so.

Two file formats are stable as well. New versions read old [baseline files](./evaluation/regression-gate#the-baseline-file), and the fields of the [verdict JSON](./evaluation/regression-gate#in-ci) keep their names and meaning. Both can get new fields.

## Frameworks

You bring your own version of Spring AI, LangChain4j or Koog. The signatures of the Dokimos adapters stay the same, but they use types of those frameworks, which follow their own rules. The range of supported framework versions can move in a minor release, and the release notes say so.

Use the same version for all Dokimos modules. The [BOM](./getting-started/installation#set-the-version-once) does this for you.
