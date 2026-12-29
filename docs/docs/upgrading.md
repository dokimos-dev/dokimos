---
sidebar_position: 9
---

# Upgrade from an older version

This page lists what you may have to change in your project when you upgrade to the current version. Start at the section of the version you use now, and read up from there. If your version is older than 0.35.0, read all of them.

A project that uses only evaluators, datasets, experiments and `assertEval` usually needs nothing but the new version number. We compared the published JARs of 0.14.2 and 0.30.0 with the current ones, and the classes in the [table below](#internal-classes-you-can-no-longer-use) are the only ones you can no longer use in the stable modules.

Use the same version for all Dokimos modules, because mixed versions can fail at runtime. The [BOM](./getting-started/installation#set-the-version-once) sets it once.

## From 1.5.0

If you added or removed dataset items since the baseline, the regression gate can now decide differently. Whether the pass rate got better or worse now depends only on the items in both runs. Before, new failing items could turn an improvement into a failed build, and new passing items could hide a drop. The same applies to the server gate, alerts and `compare_runs`. The shown pass rates still cover all items, so an alert can have a positive `passRateDelta`. If the items are the same, nothing changes. Baseline files still work. The server also uses the new rule when you check a stored run again.

Two evaluators and the MCP client can give other results in rare cases:

- `ContextualRelevanceEvaluator` keeps the score if the judge returns `null` as the reason. Before, the item counted as errored.
- `ToolCallValidityEvaluator` checks `BigInteger` and `BigDecimal` values for integer parameters without rounding. A value such as `9007199254740993.5` is now invalid, and a whole number too large for a `double` is now valid.
- `dokimos-mcp-client` records a crash if a server sends part of an answer and exits within one second. Before, this limit was 200 ms, and a slower exit threw an exception. Tool evaluators can now score such a call as failed.

If you compare failure texts with a fixed text, check them:

- `ToolCallValidityEvaluator` names the invalid calls and what is wrong with them. `FaithfulnessEvaluator` and `HallucinationEvaluator` say why the judge call failed. These texts can contain values from tool calls and error messages of your model provider, and they can appear in CI logs, reports and exports. Check that they contain no secrets.
- Error messages in `FaithfulnessEvaluator`, `HallucinationEvaluator` and `ContextualRelevanceEvaluator` are cut to 500 characters and put on one line.
- In the message of `assertEval`, further lines of a reason start with a bar.

## From 1.4.2

Two evaluators no longer guess when the judge gives a score outside 0 to 1:

- `TrajectoryEvaluator`: the criterion now scores 0, and its reason starts with "Failed to parse evaluation". Before, a score above 1 was divided by 10 and limited to 1, so 8 became 0.8.
- `ContextualRelevanceEvaluator`: the evaluator now throws an `EvaluationException`. In an experiment, the item counts as errored. With the default settings, the regression gate then reports `ERROR`. Before, the score was cut to 0 or 1, so 8 became 1. The text `"NaN"` gave a score of NaN.

If you see this, check that your judge model follows the 0 to 1 scale of the prompt. Old baseline files still work. If a baseline contains scores that were converted this way, [write it again](./evaluation/regression-gate#re-baseline-an-intended-change) once the judge answers on the right scale.

The exports to JSON, HTML, Markdown and CSV now write a map, a list, an array or a Java record as JSON. Before, they often used the text of `toString()`, for example `Order[id=1]`. If a script reads `input`, `expectedOutput` or `actualOutput`, check it. Other objects, bytes, records without components and records with their own `toString()` keep their text.

If you run the server, trace and span IDs are now read without regard to case. This only matters if a client sends IDs in upper case. Stored traces keep their spelling, so spans of such a client can appear twice if it sends them again after the update. Spans that arrive later can end up in a second trace, or lose the link to their parent. If an [eval rule](./server/traces) matches a repeated span, it is scored again, which costs another call to your judge model.

If you compare the reasons of `ToolCorrectnessEvaluator` or `ToolTrajectoryEvaluator` with a fixed text, check it. If tool calls do not match, the reason now also names them with their arguments. These arguments can appear in CI logs and test reports, so check that your test data has no real secrets.

## From 1.4.1

The code of the libraries is the same, so you only need the new version number.

If you run the server and use a custom score range, look at your judge thresholds. They use the same scale as the range, and the API now rejects a threshold outside it with a 400. Before, a threshold of 0.5 with a range of 1 to 5 let every valid score pass.

- [Trace eval rules](./server/traces) that are already stored stay as they are. The list in the web UI shows a warning if a threshold does not fit. Correct it before you change such a rule, also if you only rename or disable it.
- If you create judge jobs or rules through the API, send a threshold inside the range, or leave it out.

## From 1.4.0

Check your threshold if you use `LLMJudgeEvaluator` with a custom `scoreRange`. It is now always between 0 and 1, as documented. Before, it was read on the judge's own scale:

- A threshold outside 0 to 1 gives an error. For a range of 1 to 5, change `3.5` to `0.625`.
- A threshold inside 0 to 1 gives no error, but the result can change. For a range of -1 to 1, change `0` to `0.5` if you mean the middle of the range.
- Without a threshold, the default of 0.5 now means the middle of the range. Before, every answer passed for a range of 1 to 5.

A judge score that is not a number now fails, and so does a score outside 0 to 1 on the default range. On the server, any score outside the configured range fails. So if your criteria ask for a score from 1 to 5, set the same range.

If a change is expected, [write your baseline again](./evaluation/regression-gate#re-baseline-an-intended-change).

If you run the server, look at your LLM connections before 14 January 2027. OpenAI shuts down `gpt-4o-mini` on that day, and judge runs that use it will fail. The server now suggests `gpt-6-luna`.

## From 1.3.1

The code is the same, so you only need the new version number. The modules for OpenAI, Spring AI Alibaba and Embabel and the server client are now [stable](./api-stability).

## From 1.3.0

The code of the libraries is the same, so you only need the new version number.

If you run the server, update it too. Earlier versions could lose spans when an exporter sent one trace in parallel requests. Two things change for clients of `POST /api/v1/traces`:

- A request that conflicts with another change gets a 503 instead of a 409. OpenTelemetry exporters send it again on their own. If you wrote your own client, let it send the request again after a 503.
- `acceptedSpans` in the response counts the spans of the request. Before, it counted all spans of the trace.

Spans that an earlier version stored twice stay in the database.

## From 1.2.0

Two agent evaluators find problems that they missed before, so their scores can go down:

- `ToolCallValidityEvaluator` with **Google ADK**: a call to a tool that does not exist now counts as invalid. This applies if you record the run with `AdkTraceCollector`.
- `ToolDescriptionReliabilityEvaluator`: a tool without a description now scores 0. The score is always 0 with the tool definitions from `EmbabelSupport`, because they have no descriptions.

If a change is expected, [write your baseline again](./evaluation/regression-gate#re-baseline-an-intended-change).

If you run the server and use [eval rules for traces](./server/traces), it can score more spans after the update. It now reads the messages of the OpenTelemetry GenAI conventions, so spans that had no text before can have one. Each scored span costs a call to your judge model.

## From 1.1.2

The code of the existing modules is the same, so you only need the new version number.

## From 1.1.1

Scores that use tool calls can change in both directions, because more calls are recorded correctly:

- **Embabel**: scores can go up. Before, the result of a tool was never read, and every call counted as failed. Use Embabel 1.5.3 or later. Older versions report most failures as a normal result, so these calls now count as successful.
- **Google ADK**: `ToolErrorEvaluator` finds more failures, so its score can go down. A call that waits for an approval no longer counts as failed. The calls that ADK adds to ask for an approval are no longer in the trace.
- **Koog**: a failed MCP tool, and an agent that fails as a tool, now count as failed. A tool that returns `null` no longer does.
- **Spring AI Alibaba 2.1**: calls that the framework marks as failed now count as failed.
- **Spring AI**: if your model provider sends no ids for tool calls, each call now gets its own result. Before, all of them got the last one.
- **All integrations**: a result with an empty `error` field no longer counts as failed. A result with `"isError": true` now does.

If a change is expected, [write your baseline again](./evaluation/regression-gate#re-baseline-an-intended-change).

## From 1.1.0

`ToolErrorEvaluator` now finds failed tool calls that it missed with LangChain4j, Koog and Google ADK, so its score can go down. With Koog, the scores of other agent evaluators can change too, because failed calls are now part of the trace. If these failures are expected, [write your baseline again](./evaluation/regression-gate#re-baseline-an-intended-change).

## From 1.0.0

If your own tests mock objects of the OpenAI Java SDK and pass them to `OpenAiSupport`, build real objects instead. The module now reads other getters of the SDK. Nothing else changes for your Dokimos code.

## From 0.37.3

The code of 1.0.0 is the same, so you only need the new version number. If you use our GitHub Actions, change `@v0` to `@v1`. The `v0` tag stays on 0.37.3 and gets no more updates.

## From 0.37.0, 0.37.1 or 0.37.2

- Since 0.37.2, an evaluator that throws in one of several runs no longer counts as 0 in the average. `averageScore` and `scoreStdDev` can change for such experiments.
- If you run the server, update it. Version 0.37.3 fixes the check of API keys. It also moves to Spring Boot 4.2, which renamed some Spring Boot properties, such as `server.error.*`. The settings on the [configuration page](./server/configuration) stay the same.

## From 0.36.0

- For `HallucinationEvaluator`, a lower score is better. The regression gate and the server now know that. If the gate missed a regression before, the next run reports it.
- If a lower score is better in one of your own evaluators, override [`lowerIsBetter()`](./evaluation/evaluators#when-a-lower-score-is-better) and set it on the result.
- Recompile Kotlin code that calls `actualOutputAs<T>()` or similar functions.
- In Kotlin, `EvalTestCase("q", "a", expectedOutputs = ...)` now needs `actualOutputs` as well.
- `KoogResponse` has no `copy`, destructuring or value equality anymore.

### Internal classes you can no longer use

These classes were public only because other Dokimos packages needed them. They are internal now, so that we can change them without breaking your code. Most projects never used them.

| Internal now | Use |
|---|---|
| `RegressionGate`, `RegressionGateRunner`, `BaselineStore`, `BaselineFile`, `GateVerdict` | `Assertions.assertNoRegression(...)`, or the JSON files in `target/dokimos` |
| `ExperimentResultExporter` | The methods of `ExperimentResult`, such as `toJson()` and `exportHtml(path)` |
| `DatasetParser` | `Dataset.fromJson(...)` and the other `Dataset.from...` methods |
| `NoOpReporter` | Leave out the reporter |
| `GateConfig.updateBaselineRequested()` | `DOKIMOS_UPDATE_BASELINE` or `-Ddokimos.updateBaseline` |
| `RunComparison` and its result types, `LlmResponseUtils`, `ToolCalls`, `DatasetArgumentsProvider`, `ContextScore`, `Experiment.runExamples(...)` | No replacement. If you need one, [open an issue](https://github.com/dokimos-dev/dokimos/issues). |

## From 0.35.0

- The regression gate tests several evaluators together, so it can decide differently on the same data. A suite with one evaluator is not affected.
- A new baseline holds ten runs of every example instead of five, so writing it costs twice as many model calls. Old baselines still work. To keep the old number, set `baselineRuns(5)`.
- Failure messages show inputs and answers. If your CI logs are public, use datasets without personal data.

## From 0.34.0 or older

- If a task or an evaluator throws, the regression gate fails with `ERROR`. To decide on the other examples only, set `onErroredItems(WARN)`.
- Pass the experiment to the gate instead of its result, as in `Assertions.assertNoRegression(experiment, "rag")`, and write the baseline again. The gate can then run an example again before it fails. Passing the result still works.
- Dokimos 0.34 and older cannot read baselines that hold several runs. Upgrade everyone who runs the gate before you commit a new baseline.

## The server

Make a backup of the database, then start the new version. It upgrades the database by itself. Update the server before the libraries. See [the server](./api-stability#the-server) for what stays the same.
