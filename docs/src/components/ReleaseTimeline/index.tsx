import type { ReactNode } from "react";
import useDocusaurusContext from "@docusaurus/useDocusaurusContext";
import styles from "./styles.module.css";

type Group = { label: "Added" | "Changed" | "Fixed"; items: { title: string; body: ReactNode }[] };
type Release = { version: string; date: string; lead?: string; groups: Group[] };

const RELEASES: Release[] = [
  {
    version: "1.7.0",
    date: "December 2026",
    lead: "Tool call checks understand more schemas, the regression gate no longer passes when it compared nothing, and @DatasetSource takes inline CSV.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Inline CSV in JUnit",
            body: "@DatasetSource has a csv() attribute for small tabular datasets.",
          },
          {
            title: "OpenAI Java class tools",
            body: "Tools defined with addTool(Class) can be converted and checked.",
          },
          {
            title: "Kotlin argument matcher",
            body: "toolCorrectness in the Kotlin DSL has argumentMatcher.",
          },
          {
            title: "Java 27",
            body: "CI builds and tests Dokimos on Java 27.",
          },
        ],
      },
      {
        label: "Fixed",
        items: [
          {
            title: "Regression gate",
            body: "It fails if no item of the baseline is in the run, instead of passing with warnings.",
          },
          {
            title: "Tool call checks",
            body: "ToolCallValidityEvaluator follows $ref and checks optional values and lists of types.",
          },
          {
            title: "LangChain4j tools",
            body: "Enum values and parameter descriptions are kept.",
          },
          {
            title: "CSV files",
            body: "Lines with only whitespace are skipped, and spaces before an opening quote are not part of the value.",
          },
          {
            title: "Run diff page",
            body: "The verdict uses the cases that both runs share and says whether the pass rate got better or worse.",
          },
        ],
      },
    ],
  },
  {
    version: "1.6.0",
    date: "December 2026",
    lead: "The regression gate judges correctly if you add or remove dataset items, and two new checks.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Numbers with a tolerance",
            body: "NumericMatchEvaluator compares prices, scores and other numbers with an absolute or a relative tolerance.",
          },
          {
            title: "Patterns that must not occur",
            body: "RegexEvaluator has the option mustNotMatch, for example to find a refusal or a banned phrase.",
          },
        ],
      },
      {
        label: "Fixed",
        items: [
          {
            title: "Regression gate",
            body: "Whether the pass rate got better or worse depends only on the items in both runs. New or removed items no longer change the direction.",
          },
          {
            title: "Clearer failures",
            body: "Invalid tool calls are named with the reason, and faithfulness and hallucination checks say why the judge failed.",
          },
          {
            title: "null as the reason of a judge",
            body: "ContextualRelevanceEvaluator keeps the score.",
          },
          {
            title: "Large whole numbers in tool calls",
            body: "ToolCallValidityEvaluator checks them without rounding.",
          },
          {
            title: "MCP client",
            body: "A server that crashes while it answers is recorded as a crash if it ends within one second.",
          },
          {
            title: "HTML report",
            body: "The columns match their headers, and dark mode is easier to read.",
          },
        ],
      },
    ],
  },
  {
    version: "1.5.0",
    date: "December 2026",
    lead: "Failures say what went wrong, and exports write structured values as JSON.",
    groups: [
      {
        label: "Changed",
        items: [
          {
            title: "Agent tests name the wrong tool call",
            body: "If tool calls do not match, the reason names the unexpected and the missing calls with their arguments.",
          },
          {
            title: "Structured values in exports",
            body: "A map, a list, an array or a Java record is written as JSON. Before, it was often the text of toString().",
          },
        ],
      },
      {
        label: "Fixed",
        items: [
          {
            title: "Judge scores outside 0 to 1",
            body: "TrajectoryEvaluator and ContextualRelevanceEvaluator reject them and say why. Before, they turned 8 into 0.8 or 1.",
          },
          {
            title: "Trace IDs in upper and lower case",
            body: "The server treats both spellings as the same trace.",
          },
          {
            title: "null in a trace upload",
            body: "The server ignores a null entry in resourceSpans or scopeSpans and stores the valid spans.",
          },
        ],
      },
    ],
  },
  {
    version: "1.4.2",
    date: "December 2026",
    lead: "The server checks that a judge threshold fits its score range.",
    groups: [
      {
        label: "Fixed",
        items: [
          {
            title: "Threshold outside the score range",
            body: "The API rejects it. Before, a threshold of 0.5 with a range of 1 to 5 let every valid score pass.",
          },
          {
            title: "Form for trace eval rules",
            body: "The threshold starts in the middle of the range and follows it. The list shows a warning for stored rules whose threshold does not fit.",
          },
        ],
      },
    ],
  },
  {
    version: "1.4.1",
    date: "December 2026",
    lead: "LLM judges read thresholds and scores correctly. Check your threshold if you use a custom score range.",
    groups: [
      {
        label: "Changed",
        items: [
          {
            title: "Default judge model of the server",
            body: "The server suggests gpt-6-luna for new LLM connections, because OpenAI shuts down gpt-4o-mini on 14 January 2027.",
          },
        ],
      },
      {
        label: "Fixed",
        items: [
          {
            title: "Threshold with a custom score range",
            body: "The threshold of LLMJudgeEvaluator is always between 0 and 1, as documented. Before, a range of 1 to 5 with a threshold of 0.8 accepted every answer.",
          },
          {
            title: "Invalid judge scores",
            body: "A score that is not a number, or that is outside the default range, now fails with a reason. The server rejects scores outside the configured range.",
          },
        ],
      },
    ],
  },
  {
    version: "1.4.0",
    date: "December 2026",
    lead: "Four modules are now stable. The code is the same as in 1.3.1.",
    groups: [
      {
        label: "Changed",
        items: [
          {
            title: "Stable modules",
            body: "The public API of the OpenAI, Spring AI Alibaba, Embabel and server client modules now changes in a breaking way only in a major release.",
          },
        ],
      },
    ],
  },
  {
    version: "1.3.1",
    date: "December 2026",
    lead: "The server no longer loses spans when one trace arrives in parallel requests.",
    groups: [
      {
        label: "Changed",
        items: [
          {
            title: "Conflicts on the trace endpoint",
            body: "The server returns 503 instead of 409, so that OpenTelemetry exporters send the request again.",
          },
        ],
      },
      {
        label: "Fixed",
        items: [
          {
            title: "Parallel trace requests",
            body: "The server stores all spans, and the span count is right.",
          },
          {
            title: "Spans that are sent again",
            body: "They are stored and scored once.",
          },
          {
            title: "Values that cannot be stored",
            body: "The server skips only the span that has them, not the whole request.",
          },
        ],
      },
    ],
  },
  {
    version: "1.3.0",
    date: "December 2026",
    lead: "The server reads traces from more frameworks. Two agent evaluators are stricter, so scores can change.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "OpenTelemetry GenAI messages",
            body: "The server reads the input and output messages that Koog, Pydantic AI, OpenLLMetry and others send.",
          },
        ],
      },
      {
        label: "Changed",
        items: [
          {
            title: "Tools without a description",
            body: "They score 0 in ToolDescriptionReliabilityEvaluator, and the reason names them.",
          },
        ],
      },
      {
        label: "Fixed",
        items: [
          {
            title: "Google ADK",
            body: "A call to a tool that does not exist no longer counts as valid.",
          },
          {
            title: "Traces in several requests",
            body: "The server no longer rejects later spans of a trace after an eval rule matched.",
          },
        ],
      },
    ],
  },
  {
    version: "1.2.0",
    date: "December 2026",
    lead: "Two new experimental modules. The code of the existing modules is the same as in 1.1.2.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Evaluate MCP servers",
            body: "The dokimos-mcp-client module loads the tools of an MCP server and records calls to them, so the agent evaluators can check both.",
          },
          {
            title: "Langfuse",
            body: "The dokimos-langfuse module sends experiments to Langfuse, with their items and scores.",
          },
        ],
      },
    ],
  },
  {
    version: "1.1.2",
    date: "December 2026",
    lead: "Tool calls are recorded correctly in more cases, so scores can change. If you use Embabel, please update.",
    groups: [
      {
        label: "Fixed",
        items: [
          {
            title: "Embabel",
            body: "The collector never read the result of a tool, so every call counted as failed.",
          },
          {
            title: "Failed tool calls",
            body: "ToolErrorEvaluator finds more failures with Google ADK, Koog and Spring AI Alibaba 2.1. An empty error field in a result is no longer a failure.",
          },
          {
            title: "Waiting tool calls",
            body: "A call that waits for an approval or a later answer no longer counts as failed with Google ADK and Embabel.",
          },
          {
            title: "Lost and mixed up calls",
            body: "Koog and Embabel keep all calls when tools run in parallel. Spring AI matches results correctly when the model sends no ids.",
          },
          {
            title: "Images in tool results",
            body: "A LangChain4j tool that returns an image no longer stops the conversion with an exception.",
          },
        ],
      },
    ],
  },
  {
    version: "1.1.1",
    date: "December 2026",
    lead: "ToolErrorEvaluator finds failed tool calls that it missed before, so scores can change.",
    groups: [
      {
        label: "Fixed",
        items: [
          {
            title: "Failed tool calls",
            body: "Tools that throw with LangChain4j, and tools that return an error status with Google ADK, now count as failed.",
          },
          {
            title: "Koog traces",
            body: "Failed tool calls are now part of the trace. Before, they were missing.",
          },
        ],
      },
    ],
  },
  {
    version: "1.1.0",
    date: "December 2026",
    lead: "Support for version 5 of the OpenAI Java SDK.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "OpenAI Java SDK 5",
            body: "The dokimos-openai module now works with version 5 of the SDK, and still with version 4 from 4.11.0 on.",
          },
        ],
      },
      {
        label: "Fixed",
        items: [
          {
            title: "Kotlin code in the JUnit tutorial",
            body: "The helper that calls the model did not compile.",
          },
        ],
      },
    ],
  },
  {
    version: "1.0.0",
    date: "December 2026",
    lead: "The first stable release. The code is the same as in 0.37.3, so you only need the new version number.",
    groups: [
      {
        label: "Changed",
        items: [
          {
            title: "Stable parts",
            body: "Breaking changes to stable parts now come only in a major release. The API stability page lists what is stable and what may still change.",
          },
          {
            title: "GitHub Actions",
            body: "Our actions are now referenced by the tag v1. The tag v0 stays on 0.37.3.",
          },
        ],
      },
    ],
  },
  {
    version: "0.37.3",
    date: "December 2026",
    lead: "Fixes the API key check of the server and moves the server to Spring Boot 4.2. If you run the server, please update.",
    groups: [
      {
        label: "Fixed",
        items: [
          {
            title: "API key check",
            body: "The check now covers every spelling of an API path, and also works under a context path. Before, some requests could get past it.",
          },
          {
            title: "Error codes",
            body: "An unknown path returns 404 and an invalid ID returns 400. Both returned 500 before.",
          },
          {
            title: "Repeated alerts",
            body: "A judge job no longer repeats a regression alert when the pass rate of the run stays the same.",
          },
        ],
      },
      {
        label: "Changed",
        items: [
          {
            title: "Spring Boot 4.2",
            body: "The server moved from Spring Boot 3.5 to 4.2. Your database and the settings in our docs keep working.",
          },
        ],
      },
    ],
  },
  {
    version: "0.37.2",
    date: "December 2026",
    lead: "Fixes averages over several runs, and documents the exported JSON.",
    groups: [
      {
        label: "Fixed",
        items: [
          {
            title: "Averages skip runs without a score",
            body: (
              <>
                When an evaluator threw in one of several runs, that run counted as 0. It is now
                left out of <code>averageScore</code> and <code>scoreStdDev</code>.
              </>
            ),
          },
          {
            title: "Missing results in the export",
            body: (
              <>The export now includes the results of an evaluator that threw in the first run.</>
            ),
          },
        ],
      },
      {
        label: "Added",
        items: [
          {
            title: "JSON format",
            body: <>The docs describe every field of the exported JSON, with two example files.</>,
          },
        ],
      },
    ],
  },
  {
    version: "0.37.1",
    date: "December 2026",
    lead: "Fixes the Koog module on Koog 0.7 and later.",
    groups: [
      {
        label: "Fixed",
        items: [
          {
            title: "Koog 0.7 and later",
            body: (
              <>
                <code>asJudge(::agent)</code> crashed because Koog changed its <code>AIAgent</code>{" "}
                type. It now works on Koog 0.6.4 to 1.5.0.
              </>
            ),
          },
        ],
      },
      {
        label: "Added",
        items: [
          {
            title: "Supported versions",
            body: "The API stability page lists the framework versions that we test, including the newest ones.",
          },
        ],
      },
    ],
  },
  {
    version: "0.37.0",
    date: "December 2026",
    lead: "Fixes a regression gate bug for scores where lower is better, and separates the stable API from experimental and internal parts. Read the release notes before you upgrade, because some classes are not public anymore.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Scores where lower is better",
            body: (
              <>
                An evaluator can say so with <code>lowerIsBetter()</code>, and the regression gate
                and the server then treat a rising score as a regression.
              </>
            ),
          },
          {
            title: "API stability",
            body: (
              <>
                Types and methods that may still change are marked with <code>@Experimental</code>.
                CI compares the stable modules with the last release.
              </>
            ),
          },
        ],
      },
      {
        label: "Changed",
        items: [
          {
            title: "Internal classes",
            body: "The inner parts of the regression gate and the run comparison, and some helpers, are not public anymore. The release notes list what to use instead.",
          },
          {
            title: "Kotlin",
            body: (
              <>
                Recompile code that uses <code>actualOutputAs</code> or similar functions.{" "}
                <code>KoogResponse</code> is not a data class anymore.
              </>
            ),
          },
        ],
      },
      {
        label: "Fixed",
        items: [
          {
            title: "HallucinationEvaluator in the regression gate",
            body: "The gate failed builds in which the score got better, and could pass builds in which it got worse.",
          },
        ],
      },
    ],
  },
  {
    version: "0.36.0",
    date: "December 2026",
    lead: "Fewer false alarms with several evaluators, better detection of answers that are wrong only some of the time, and failure messages that show the example. Write your baselines again to get the better detection.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "The failing example in the message",
            body: (
              <>
                <code>assertEval</code> failures show the input, the expected output and the actual
                output, and the regression gate shows the input of each regressed example. This text
                also appears in test reports, so use data without personal details if you publish
                them.
              </>
            ),
          },
          {
            title: "BOM",
            body: (
              <>
                Import <code>dokimos-bom</code> to set the version of all Dokimos modules once.
              </>
            ),
          },
        ],
      },
      {
        label: "Changed",
        items: [
          {
            title: "Several evaluators are tested together",
            body: "Adding evaluators no longer adds up to more false alarms. In return, a small drop of one evaluator among several is harder to find. The server's run comparison and the MCP server change in the same way.",
          },
          {
            title: "Ten baseline runs",
            body: (
              <>
                A new baseline holds ten runs of every example instead of five, which costs twice as
                many model calls. Set <code>baselineRuns</code> to change it. Existing baselines
                still work.
              </>
            ),
          },
        ],
      },
      {
        label: "Fixed",
        items: [
          {
            title: "API key comparison on the server",
            body: (
              <>
                The server compares the key from <code>DOKIMOS_API_KEY</code> in constant time.
              </>
            ),
          },
        ],
      },
    ],
  },
  {
    version: "0.35.0",
    date: "December 2026",
    lead: "The regression gate now tells a real drop from judge noise, a crash, and a dataset that is too small. Crashed examples now fail the gate, and Dokimos 0.34 and earlier cannot read new baseline files.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Recheck before failing on a single drop",
            body: (
              <>
                Pass the experiment to <code>assertNoRegression(experiment, "name")</code>. If one
                example scores much lower, the gate runs it again and compares the new scores with
                those in the baseline. <code>recheckRuns</code> sets how often, and <code>0</code>{" "}
                turns it off. If you pass a result, the gate still fails on the first drop.
              </>
            ),
          },
          {
            title: "Several runs in the baseline",
            body: (
              <>
                A baseline written from an experiment holds five runs of every example (
                <code>baselineRuns</code>), and the log names the unstable ones. Existing baselines
                still work, but write them again to get fewer false alarms.
              </>
            ),
          },
          {
            title: "Inconclusive results",
            body: (
              <>
                If a score dropped but there are too few examples to tell whether the drop is real,
                the gate reports <code>INCONCLUSIVE</code>. The test passes unless you set{" "}
                <code>onInconclusive(FAIL)</code>.
              </>
            ),
          },
        ],
      },
      {
        label: "Changed",
        items: [
          {
            title: "Crashed examples fail the gate",
            body: (
              <>
                If the task or an evaluator throws, the gate reports <code>ERROR</code> instead of
                passing or showing a regression. Set <code>onErroredItems(WARN)</code> to decide on
                the other examples. <code>ItemResult.errors()</code> holds what went wrong.
              </>
            ),
          },
          {
            title: "Baseline format version 2",
            body: "Baselines with several runs use a new format. Dokimos 0.34 and earlier fail to read it, so upgrade everyone who runs the gate before you commit a new baseline.",
          },
        ],
      },
    ],
  },
  {
    version: "0.34.0",
    date: "December 2026",
    lead: "Dokimos now records the tool calls of a Spring AI agent for you, for a ChatClient and for agents built with the new Spring AI Agent library.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Tool calls from a Spring AI ChatClient",
            body: (
              <>
                <code>SpringAiSupport.agentTask(chatClient)</code> runs a <code>ChatClient</code>{" "}
                over a dataset and records its tool calls and answer.{" "}
                <code>SpringAiTraceCollector</code> does the same for a single request, including
                streamed ones. The agent and its tools do not change.
              </>
            ),
          },
          {
            title: "Spring AI Agent integration (experimental)",
            body: (
              <>
                The new <code>dokimos-spring-ai-agent</code> module evaluates agents built with
                Spring AI Agent 0.8.1 or later, including the tool calls of their subagents.
              </>
            ),
          },
          {
            title: "simpleTask and measuredTask for Spring AI",
            body: (
              <>
                <code>SpringAiSupport</code> now has the synchronous <code>simpleTask</code> and{" "}
                <code>measuredTask</code>, next to the async variants.{" "}
                <code>measuredAgentTask</code> adds tokens, latency, and cost to an agent run.
              </>
            ),
          },
        ],
      },
      {
        label: "Changed",
        items: [
          {
            title: "Tested with Spring AI 2.1",
            body: (
              <>
                CI now runs <code>dokimos-spring-ai</code> against Spring AI 2.1.1, next to 1.1.2
                and 1.1.6.
              </>
            ),
          },
          {
            title: "Spring Boot 3.5.16 in the server",
            body: "The server moved from Spring Boot 3.5.10 to 3.5.16.",
          },
          {
            title: "Spring AI tutorial",
            body: "The tutorial has a new section on checking which tools an agent calls, and its setup uses the current Spring AI starter.",
          },
        ],
      },
    ],
  },
  {
    version: "0.33.0",
    date: "December 2026",
    lead: "The Kotlin DSL now covers agent evaluation, structural matching, measured tasks, and the regression gate, so Kotlin code no longer falls back to Java builders for them.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Agent DSL for Kotlin",
            body: (
              <>
                <code>tools {"{ }"}</code> and <code>toolDefinition(name) {"{ }"}</code> build tool
                definitions, with a typed <code>parameters {"{ }"}</code> JSON schema builder.{" "}
                <code>toolCall</code>, <code>toolCalls</code>, <code>agentTrace</code>, and{" "}
                <code>agentTestCase</code> build the traces and test cases the agent evaluators
                read, including reasoning steps and constraints.
              </>
            ),
          },
          {
            title: "structuralMatch and criterion",
            body: (
              <>
                <code>structuralMatch {"{ }"}</code> builds a <code>StructuralMatchEvaluator</code>,
                alone or inside <code>evaluators {"{ }"}</code>. <code>criterion(...)</code> adds a
                weighted criterion to <code>trajectoryEvaluator {"{ }"}</code>.
              </>
            ),
          },
          {
            title: "measuredTask and autoCloseReporter",
            body: (
              <>
                <code>measuredTask {"{ }"}</code> and <code>autoCloseReporter</code> are available
                on the experiment DSL. Setting both <code>task</code> and <code>measuredTask</code>{" "}
                now fails fast.
              </>
            ),
          },
          {
            title: "Regression gate DSL",
            body: (
              <>
                <code>gateConfig {"{ }"}</code> builds a <code>GateConfig</code> from the defaults,
                and <code>assertNoRegression(baseline) {"{ }"}</code> takes the configuration
                inline.
              </>
            ),
          },
        ],
      },
      {
        label: "Changed",
        items: [
          {
            title: "Examples and docs use gpt-5.4-mini",
            body: "OpenAI retired gpt-5-mini and gpt-5-nano, so the examples and docs snippets now use gpt-5.4-mini. A runnable Kotlin agent evaluation example was added.",
          },
          {
            title: "Dependency updates",
            body: "Fixed a parse5 security alert in the documentation site.",
          },
        ],
      },
    ],
  },
  {
    version: "0.32.0",
    date: "December 2026",
    lead: "Evaluate Google ADK 2.0 workflows: traces now show which nodes ran, which routes they took, and what each node returned.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "ADK 2.0 workflow traces",
            body: (
              <>
                For a run through an ADK 2.0 <code>Workflow</code>, <code>AgentTrace</code> metadata
                now holds <code>visitedNodes</code>, <code>routes</code>, <code>nodeOutputs</code>,
                and the structured <code>output</code> of the root workflow. Tool calls carry{" "}
                <code>nodeName</code> and <code>nodePath</code>. Runs that are not workflows keep
                the same metadata as before.
              </>
            ),
          },
          {
            title: "Workflow examples",
            body: 'Runnable Java and Kotlin workflow examples, and an "Evaluate ADK 2.0 Workflows" section in the ADK guide.',
          },
        ],
      },
      {
        label: "Changed",
        items: [
          {
            title: "ADK 2.0 required",
            body: (
              <>
                <code>dokimos-adk-java</code> and <code>dokimos-adk-kotlin</code> now build against
                ADK 2.0.0, and their task, judge, and trace helpers accept any ADK <code>Node</code>
                , including a <code>Workflow</code>. This breaks users of ADK 1.x, who should stay
                on Dokimos 0.31.0.
              </>
            ),
          },
          {
            title: "Dependency updates",
            body: "Fixed the open npm security alerts in the documentation site and the server frontend.",
          },
        ],
      },
      {
        label: "Fixed",
        items: [
          {
            title: "Parallel tool calls in ADK traces",
            body: "Tool calls now match their responses by call ID across interleaved events, so parallel branches of a workflow no longer mix up results.",
          },
        ],
      },
    ],
  },
  {
    version: "0.31.0",
    date: "November 2026",
    lead: "Evaluate agents built with Google's Agent Development Kit (ADK) for Java and Kotlin.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Google ADK for Java",
            body: (
              <>
                The new <code>dokimos-adk-java</code> module adds <code>AdkTraceCollector</code>, an
                ADK plugin that records tool calls, tool definitions, retrieved context,
                conversations, tokens, and cost. <code>AdkSupport</code> turns an ADK model, runner,
                or agent into a task or a judge.
              </>
            ),
          },
          {
            title: "Google ADK for Kotlin",
            body: (
              <>
                The new <code>dokimos-adk-kotlin</code> module offers the same features with
                coroutine callbacks and extension functions, such as <code>agent.asJudge()</code>{" "}
                and <code>runner.toAgentTrace(input)</code>.
              </>
            ),
          },
        ],
      },
    ],
  },
  {
    version: "0.28.0",
    date: "September 2026",
    lead: "Score individual fields of a structured task output with existing evaluators.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "TypedEvaluator",
            body: (
              <>
                <code>TypedEvaluator.of(Output.class)</code> selects fields with{" "}
                <code>extracting(...)</code> and passes them to an existing evaluator through{" "}
                <code>evaluateWith(...)</code>. The primary extractor also reads a golden with the
                same shape; <code>expecting(...)</code> supplies a separate type and getter when the
                golden differs. Inputs and metadata pass through unchanged, and{" "}
                <code>name(...)</code> gives each field a distinct name in the report.
              </>
            ),
          },
        ],
      },
      {
        label: "Changed",
        items: [
          {
            title: "Dependency updates",
            body: "Updated dependencies in the documentation site and server frontend.",
          },
        ],
      },
    ],
  },
  {
    version: "0.27.0",
    date: "August 2026",
    groups: [
      {
        label: "Changed",
        items: [
          {
            title: "Koog dependency scope",
            body: "The Koog dependency is now provided-scope, so applications supply their own version.",
          },
          {
            title: "Dependency updates",
            body: "Updated dependencies in the documentation site and server frontend.",
          },
        ],
      },
      {
        label: "Fixed",
        items: [
          {
            title: "Plan adherence test and overview example",
            body: "Fixed the flaky plan adherence integration test and added the missing judge definition to the overview example.",
          },
        ],
      },
    ],
  },
  {
    version: "0.26.0",
    date: "July 2026",
    lead: "Synthetic multi-turn goldens: describe the conversations you want as scenario seeds, run them through the simulator, and get back a dataset your tests can replay. Scripted seeds need no LLM at all.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Golden generation from scenario seeds",
            body: (
              <>
                <code>GoldenGenerator</code> runs each <code>ScenarioSeed</code> through{" "}
                <code>ConversationSimulator</code> against your application and collects one dataset
                example per seed: the transcript under <code>inputs["input"]</code>, plus the
                scenario, turn count, and your own metadata. A seed is either scripted (a fixed list
                of user turns, replayed verbatim with no judge) or persona-driven (a factory that
                receives the generator's <code>JudgeLM</code>, so{" "}
                <code>UserPersonas::aggressiveCustomer</code> can be passed as a method reference).
                Generation is stateless, so <code>generate()</code> re-runs the seeds every call.
              </>
            ),
          },
          {
            title: "Goldens that feed @DatasetSource",
            body: (
              <>
                <code>toJson()</code>/<code>toJsonl()</code> and <code>write(path)</code>/
                <code>writeJsonl(path)</code> emit the same dataset shape <code>Dataset</code>{" "}
                parses, so a generated file drops straight into <code>@DatasetSource</code>. A
                scripted seed records the application's own last reply as the golden answer; a
                persona-driven seed gets no default, since grading an application against its own
                reply proves nothing. Set <code>expectedOutput("output", ...)</code> on the seed to
                supply the reference answer, and <code>expectedOutcome(...)</code> to carry a
                natural-language completion criterion into the example metadata for a judge to
                check.
              </>
            ),
          },
          {
            title: "Kotlin DSL for golden generation",
            body: (
              <>
                <code>goldenGenerator {"{ ... }"}</code> and <code>scenarioSeed {"{ ... }"}</code>{" "}
                mirror the existing conversation DSL, with a nested <code>seed {"{ ... }"}</code>{" "}
                block and a <code>personaFactory</code> that takes a plain Kotlin lambda.
              </>
            ),
          },
        ],
      },
    ],
  },
  {
    version: "0.25.0",
    date: "July 2026",
    lead: "Plan-level agent evaluation: two judge-based evaluators score whether the agent's reasoning plan holds up and whether the executed tool calls actually followed it, extending the agent evaluator set to the reasoning layer.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Plan quality and plan adherence evaluators",
            body: (
              <>
                <code>PlanQualityEvaluator</code> judges whether the plan in{" "}
                <code>reasoningSteps</code> is coherent and goal-directed for the task, and{" "}
                <code>PlanAdherenceEvaluator</code> judges whether the executed tool calls carried
                that plan out. Both run their rule-based checks on their own and add the LLM check
                only when a <code>JudgeLM</code> is supplied, like the tool reliability evaluators,
                and both are available in the Kotlin DSL via <code>planQuality</code> and{" "}
                <code>planAdherence</code>.
              </>
            ),
          },
        ],
      },
    ],
  },
  {
    version: "0.24.0",
    date: "July 2026",
    lead: "An official OpenAI integration: evaluate agents built directly on the OpenAI Java SDK, with no bridge code to copy.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "OpenAI integration module",
            body: (
              <>
                The new <code>dokimos-openai</code> module ships <code>OpenAiSupport</code>:{" "}
                <code>asJudge(client, model)</code> turns an <code>OpenAIClient</code> into a judge
                for the LLM-based evaluators, and <code>toAgentTrace</code>,{" "}
                <code>toToolCalls</code>, and <code>toToolDefinitions</code> capture a chat
                completion's tool calls as the agent types the evaluators understand. The SDK
                dependency is provided scope, so projects bring their own <code>openai-java</code>{" "}
                version.
              </>
            ),
          },
        ],
      },
    ],
  },
  {
    version: "0.23.0",
    date: "June 2026",
    lead: "Tool calls on conversation turns: an assistant message now carries the tool calls it made, so a multi-turn conversation feeds the agent tool evaluators per turn, with no LLM. The trajectory judge can also reason over tool usage.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Tool calls on assistant turns",
            body: (
              <>
                <code>Message</code> now carries a typed <code>List&lt;ToolCall&gt;</code>, set via{" "}
                <code>Message.assistant(content, toolCalls)</code> or the builder's{" "}
                <code>assistantMessage(content, toolCalls)</code> (and the Kotlin DSL's{" "}
                <code>assistant(content, toolCalls)</code>). A tool-free turn is unchanged, and the
                three-argument <code>Message</code> constructor still resolves, so existing code
                compiles and runs as before.
              </>
            ),
          },
          {
            title: "Per-turn tool evaluation",
            body: (
              <>
                <code>ConversationTrajectory.toolCallsByTurn()</code> returns one tool-call list per
                assistant turn (in order) to score each turn with the deterministic agent
                evaluators, and <code>toolCalls()</code> flattens them into one list.{" "}
                <code>toTestCase()</code>/<code>toTestCase(tools)</code> build a deterministic case
                (input is the last user message), while <code>toTestCase(tools, tasks)</code> builds
                the judge case for <code>TaskCompletionEvaluator</code> and{" "}
                <code>ToolArgumentHallucinationEvaluator</code> over the whole conversation, with
                tool calls rendered name-only so their arguments stay out of the hallucination
                grounding. Also <code>toAgentTrace()</code>/<code>toAgentOutputs()</code> for the
                standard agent output map.
              </>
            ),
          },
          {
            title: "Tool calls in the trajectory transcript",
            body: (
              <>
                <code>toText()</code> and <code>toJson()</code> render each turn's tool calls, and{" "}
                <code>TrajectoryEvaluator.includeToolCalls(true)</code> adds them to the judge
                prompt. Both are off by default for tool-free conversations, whose rendered output
                stays byte-identical to prior versions.
              </>
            ),
          },
        ],
      },
    ],
  },
  {
    version: "0.22.0",
    date: "June 2026",
    lead: "A server-free regression gate: commit a baseline next to your test and fail the build when quality drops, with the same verdict locally and in CI. No server, account, or API key for the gate itself.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Server-free regression gate",
            body: (
              <>
                <code>Assertions.assertNoRegression(result, "name")</code> compares a fresh
                experiment result against a committed baseline at{" "}
                <code>src/test/resources/dokimos/baselines/&lt;name&gt;.json</code> and throws on a
                real regression. Two guards fire it: a significance test on the aggregate pass rate
                and per-evaluator means (quiet on judge noise), and a localized-severity check that
                catches a single item breaking hard. The first local run writes the baseline and
                fails once so you review and commit it.
              </>
            ),
          },
          {
            title: "Kotlin assertNoRegression",
            body: (
              <>
                <code>ExperimentResult.assertNoRegression(...)</code> is available as a Kotlin
                extension so the gate reads naturally from a Kotlin test.
              </>
            ),
          },
          {
            title: "CI report action",
            body: (
              <>
                The <code>eval-gate-report</code> composite action renders each per-baseline verdict
                JSON under <code>target/dokimos</code> into the job summary and a sticky PR comment,
                and fails the step on a regression. Pair it with <code>if: always()</code> so the
                comment posts even after a failing build.
              </>
            ),
          },
        ],
      },
    ],
  },
  {
    version: "0.21.0",
    date: "June 2026",
    lead: "Cost, token, and latency metrics across all five framework adapters with a pluggable pricing seam, plus two new agent integrations (Embabel and Spring AI Alibaba) that capture an agent run as an AgentTrace for the agent evaluators.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Cost, token & latency metrics",
            body: (
              <>
                Capture per-call <code>tokensIn</code>/<code>tokensOut</code>, <code>costUsd</code>,
                and <code>latencyMs</code> across all five adapters via measured tasks (
                <code>measuredTask</code>/<code>measuredAsyncTask</code>/
                <code>measuredTextTask</code>, and <code>EmbabelTraceCollector.callMetrics</code>).
                Cost is composed at capture time through a pluggable <code>PriceTable</code> seam in{" "}
                <code>dokimos-core</code> — Dokimos ships no price data, you supply the map. The run
                detail rolls up Total Tokens, Total Cost, and Avg Latency.
              </>
            ),
          },
          {
            title: "Partial cost-coverage signal",
            body: (
              <>
                When a run mixes priced and unpriced items, the run-detail Total Cost card shows an{" "}
                <code>N/M items priced</code> subtitle so a partial total is never mistaken for a
                complete one. Computed at read time on <code>RunDetails</code> — no new column, no
                migration.
              </>
            ),
          },
          {
            title: "Embabel integration",
            body: (
              <>
                <code>dokimos-embabel</code> captures an Embabel agent run as an{" "}
                <code>AgentTrace</code> through an <code>AgenticEventListener</code>:{" "}
                <code>EmbabelSupport.attach(...)</code>, run the agent, then{" "}
                <code>collector.trace()</code>. Requires Java 21, since Embabel ships Java 21
                bytecode; the rest of Dokimos stays on Java 17.
              </>
            ),
          },
          {
            title: "Spring AI Alibaba integration",
            body: (
              <>
                <code>dokimos-spring-ai-alibaba</code> folds a graph run's <code>OverAllState</code>{" "}
                messages into one <code>AgentTrace</code> with per-turn result windowing, reusing
                the Spring AI message extraction.{" "}
                <code>SpringAiAlibabaSupport.toAgentTrace(...)</code>.
              </>
            ),
          },
        ],
      },
    ],
  },
  {
    version: "0.20.0",
    date: "June 2026",
    lead: "Typed, structured outputs end to end and non-blocking async task execution: return a POJO from a task, match it structurally, and drive an experiment from suspend or reactive code without a thread per example.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Typed structured output",
            body: (
              <>
                <code>Task.typed(fn)</code> lets a task return a record, list, or other POJO under
                the <code>"output"</code> key, and <code>EvalTestCase.actualOutputAs(...)</code> /{" "}
                <code>expectedOutputAs(...)</code> read it back type-safely via a{" "}
                <code>Class&lt;T&gt;</code> or an <code>OutputType&lt;T&gt;</code> super-type token
                for generics like <code>List&lt;Whisky&gt;</code>. A failed conversion throws{" "}
                <code>DokimosTypeConversionException</code>.
              </>
            ),
          },
          {
            title: "StructuralMatchEvaluator",
            body: (
              <>
                Compares an expected structure against the actual one. <code>STRICT</code> requires
                the exact field set and array order; <code>LENIENT</code> allows extra fields and
                ignores array order. Both compare numbers by value. Scores the fraction of matching
                leaf paths by default, or call <code>binary()</code> for a 1.0/0.0 all-or-nothing
                score.
              </>
            ),
          },
          {
            title: "Async task execution",
            body: (
              <>
                <code>AsyncTask</code> returns a <code>CompletableFuture&lt;TaskResult&gt;</code>,
                and <code>Experiment.builder().asyncTask(...)</code> runs it through a bounded async
                path that caps in-flight invocations with <code>parallelism(int)</code> — no thread
                parked per example.
              </>
            ),
          },
          {
            title: "Async and reactive adapters",
            body: (
              <>
                Spring AI adds <code>asyncTask(...)</code> and <code>reactiveTask(...)</code>,
                LangChain4j adds <code>asyncTask(...)</code> and <code>asyncRagTask(...)</code>, and
                Koog adds <code>asTask(...)</code> / <code>asTextTask(...)</code>. Each has an
                overload that takes an <code>Executor</code> so calls run on a pool you control.
              </>
            ),
          },
          {
            title: "Kotlin task DSL and ToolCall.resultJson",
            body: (
              <>
                Kotlin adds <code>typedTask&lt;T&gt; {"{ ... }"}</code> for returning a POJO
                directly and <code>suspendTask {"{ ... }"}</code> for a suspend body, and{" "}
                <code>ToolCall.Builder.resultJson(Object)</code> serializes a structured tool result
                to compact JSON.
              </>
            ),
          },
          {
            title: "Spring AI tool-eval example",
            body: "A runnable Spring AI whisky-agent example that exercises the agent tool evaluators end to end.",
          },
        ],
      },
      {
        label: "Changed",
        items: [
          {
            title: "Judge renders structured output as JSON",
            body: (
              <>
                <code>LLMJudgeEvaluator</code> renders a non-String output as pretty-printed JSON so
                the judge sees a parseable structured value; String and primitive output is rendered
                verbatim as before.
              </>
            ),
          },
          {
            title: "task and asyncTask are mutually exclusive",
            body: (
              <>
                <code>Experiment.builder().build()</code> now rejects configuring both a synchronous{" "}
                <code>task</code>/<code>measuredTask</code> and an <code>asyncTask</code>, instead
                of silently running the async path and ignoring the sync one.
              </>
            ),
          },
          {
            title: "Consistent null handling in LangChain4j RAG tasks",
            body: (
              <>
                <code>ragTask</code> and <code>asyncRagTask</code> coerce a null model response to
                an empty string under the output key, matching <code>simpleTask</code> and{" "}
                <code>asyncTask</code>.
              </>
            ),
          },
        ],
      },
      {
        label: "Fixed",
        items: [
          {
            title: "Parallel executor shutdown",
            body: "The parallel experiment executor shuts down forcibly when a run fails, so worker threads no longer leak.",
          },
        ],
      },
    ],
  },
  {
    version: "0.19.0",
    date: "June 2, 2026",
    lead: "Hardens the core: per-item failure isolation, RFC 4180 CSV, prose-tolerant judges, retry and observability for the server reporter, and a run of correctness fixes.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Dataset.load",
            body: (
              <>
                <code>Dataset.load(uriOrPath)</code> resolves a dataset from a local path or a URI
                through the same resolver registry the SDK uses, so a plain path and a{" "}
                <code>dataset://name@version</code> URI load the same way.
              </>
            ),
          },
          {
            title: "Measured tasks",
            body: (
              <>
                <code>Experiment.builder().measuredTask(...)</code> takes a{" "}
                <code>MeasuredTask</code> that returns outputs plus optional{" "}
                <code>CallMetrics</code>, carried through to each <code>ItemResult</code> so cost,
                tokens, and latency land next to the score.
              </>
            ),
          },
          {
            title: "Server reporter failure visibility",
            body: (
              <>
                <code>DokimosServerReporter</code> exposes <code>getFailedItemCount()</code> and an{" "}
                <code>onItemDeliveryFailure(...)</code> callback, plus an opt-in{" "}
                <code>spoolDirectory(...)</code> that appends permanently undelivered batches to a
                durable file.
              </>
            ),
          },
          {
            title: "JUnit recorder and typed metadata",
            body: (
              <>
                A test method can take a <code>DatasetItemRecorder</code> parameter to record actual
                outputs and eval results per invocation, and <code>@MetadataEntry(key, value)</code>{" "}
                replaces the alternating-string metadata form with a typed pair.
              </>
            ),
          },
          {
            title: "Kotlin and LangChain4j helpers",
            body: (
              <>
                Kotlin adds an <code>evalCase(input, actualOutput, expectedOutput)</code> factory
                and a <code>metadata(Map)</code> DSL form; LangChain4j adds{" "}
                <code>simpleTask(model, outputKey)</code> to name the output key, and{" "}
                <code>AgentEvalCase.builder()</code> gives agent test cases a typed builder.
              </>
            ),
          },
        ],
      },
      {
        label: "Changed",
        items: [
          {
            title: "Per-item failure isolation",
            body: "An experiment isolates a failing example so one bad item records its error and the run continues instead of aborting.",
          },
          {
            title: "RFC 4180 CSV",
            body: "Dataset CSV loading parses quoted fields per RFC 4180, so a value may contain the delimiter, a newline, or a doubled quote.",
          },
          {
            title: "Prose-tolerant judges",
            body: (
              <>
                LLM judge replies are parsed by extracting the JSON, so a judge may wrap its verdict
                in preamble or trailing prose, and <code>LLMJudgeEvaluator</code> normalizes a
                custom <code>scoreRange</code> onto 0..1.
              </>
            ),
          },
          {
            title: "Trajectory compares arguments",
            body: (
              <>
                <code>ToolTrajectoryEvaluator</code> now defaults to a tolerant argument matcher;
                pass <code>ArgumentMatcher.of(ArgMatchMode.IGNORE)</code> to compare tool names and
                order only.
              </>
            ),
          },
          {
            title: "Reporter retries and stricter builder",
            body: (
              <>
                The server reporter retries an HTTP 429 with its <code>Retry-After</code> hint, and{" "}
                <code>Experiment.builder()</code> rejects an empty dataset or zero evaluators.
              </>
            ),
          },
        ],
      },
      {
        label: "Fixed",
        items: [
          {
            title: "Spring AI score",
            body: (
              <>
                <code>EvaluationResponse.getScore()</code> returns the real evaluation score instead
                of leaving the field unset.
              </>
            ),
          },
          {
            title: "Null responses",
            body: (
              <>
                LangChain4j <code>simpleTask</code> no longer throws on a null model response, and{" "}
                <code>HallucinationEvaluator</code> reports a missing verdict instead of a raw
                NullPointerException.
              </>
            ),
          },
          {
            title: "Tool-call validity numerics",
            body: "Tool-call validity accepts whole-number doubles for integer parameters and matches numeric enums by value.",
          },
          {
            title: "MCP store and client",
            body: "The MCP result store writes atomically, and the per-call OpenAI client is closed after each run.",
          },
          {
            title: "JUnit reported example",
            body: "The example reported by the JUnit extension is tied to the actual invocation.",
          },
        ],
      },
    ],
  },
  {
    version: "0.17.0",
    date: "May 31, 2026",
    lead: "Closes the production evaluation loop end to end, with full multi-tenant data isolation and standards-based OTLP trace ingestion.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Tenant data isolation",
            body: "A scoped API key can carry a tenant and then reads and writes only its own tenant's data plus shared rows. Tenant repositories expose only scoped finders, so an unscoped load does not compile, and a keyless read sees shared rows only. No-key and legacy single-key deployments are unchanged.",
          },
          {
            title: "Protobuf OTLP traces",
            body: (
              <>
                <code>POST /api/v1/traces</code> accepts the <code>application/x-protobuf</code>{" "}
                encoding alongside JSON, so a standard OpenTelemetry SDK or collector works without
                reconfiguring its exporter.
              </>
            ),
          },
        ],
      },
    ],
  },
  {
    version: "0.16.0",
    date: "May 30, 2026",
    lead: "The server grows from a results viewer into a production evaluation platform: server-owned datasets, a CI regression gate with run diffing, a server-side LLM judge, and trace ingestion.",
    groups: [
      {
        label: "Added",
        items: [
          {
            title: "Server datasets",
            body: (
              <>
                Hold datasets on the server, versioned and shared, and pin a test to an exact
                version with a <code>dataset://name@version</code> URI. The SDK resolver caches
                offline, so a pinned version still resolves when the server is briefly unreachable.
              </>
            ),
          },
          {
            title: "CI regression gate and run diff",
            body: "The server fails your build when a run regresses against its baseline, significance-gated so a noisy judge does not flake the pipeline, with an item-by-item diff view and a reusable GitHub Action.",
          },
          {
            title: "Server LLM judge",
            body: "Score runs and traces on the server with a stored connection that speaks the vendor-neutral Open Responses API (Chat Completions as fallback), plus a judge-vs-human alignment metric.",
          },
          {
            title: "Production traces and online evals",
            body: "Ingest OTLP traces from your running app and score matching spans as they arrive, using the same judge as offline experiments.",
          },
          {
            title: "Regression alerting",
            body: "Get a signed webhook when a run regresses, on the same comparison the CI gate acts on.",
          },
          {
            title: "Review and curation",
            body: "Review the items evaluators got wrong, annotate them, and promote them into a new dataset version.",
          },
          {
            title: "Role-scoped API keys",
            body: "Issue VIEWER / EDITOR / ADMIN keys alongside the single-key mode. Reads stay open, writes need EDITOR, key management needs ADMIN.",
          },
          {
            title: "Per-item cost, token, and latency metrics",
            body: "Track spend and speed next to quality on every item result.",
          },
        ],
      },
    ],
  },
];

function slug(v: string) {
  return "v" + v.replace(/\./g, "-");
}

export default function ReleaseTimeline() {
  const { siteConfig } = useDocusaurusContext();
  const latestVersion = siteConfig.customFields?.latestVersion as string | undefined;
  return (
    <div className={styles.timeline}>
      {RELEASES.map((rel) => {
        const isLatest = rel.version === latestVersion;
        return (
          <section
            key={rel.version}
            className={`${styles.release} ${isLatest ? styles.current : ""}`}
          >
            <span className={styles.node} aria-hidden="true" />
            <div className={styles.head}>
              <h2 id={slug(rel.version)} className={styles.ver}>
                v{rel.version}
              </h2>
              {isLatest && <span className={styles.tag}>Latest</span>}
              <span className={styles.date}>{rel.date}</span>
            </div>
            {rel.lead && <p className={styles.lead}>{rel.lead}</p>}
            {rel.groups.map((g) => (
              <div key={g.label} className={styles.group}>
                <div className={styles.groupHead}>
                  <span className={`${styles.label} ${styles[g.label.toLowerCase()]}`}>
                    {g.label}
                  </span>
                  <span className={styles.rule} />
                </div>
                <ul className={styles.list}>
                  {g.items.map((it) => (
                    <li key={it.title}>
                      <strong>{it.title}.</strong> {it.body}
                    </li>
                  ))}
                </ul>
              </div>
            ))}
          </section>
        );
      })}
    </div>
  );
}
