package dev.dokimos.adk.kt

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import com.google.adk.kt.agents.BaseAgent
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.annotations.ExperimentalAuthApi
import com.google.adk.kt.apps.App
import com.google.adk.kt.events.Event
import com.google.adk.kt.events.EventActions
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.runners.Runner
import com.google.adk.kt.sessions.Session
import com.google.adk.kt.tools.BaseTool
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.FunctionResponse
import com.google.adk.kt.types.GroundingMetadata
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.UsageMetadata
import com.google.adk.kt.workflow.Node
import com.google.adk.kt.workflow.NodeInfo
import com.google.adk.kt.workflow.RequestInput
import com.google.adk.kt.workflow.Route
import com.google.adk.kt.workflow.Workflow
import dev.dokimos.core.AsyncTask
import dev.dokimos.core.CallMetrics
import dev.dokimos.core.Example
import dev.dokimos.core.Experimental
import dev.dokimos.core.JudgeLM
import dev.dokimos.core.MeasuredTask
import dev.dokimos.core.PriceTable
import dev.dokimos.core.Task
import dev.dokimos.core.TaskResult
import dev.dokimos.core.agents.AgentTrace
import dev.dokimos.core.agents.ToolCall
import dev.dokimos.core.agents.ToolDefinition
import dev.dokimos.core.conversation.ConversationTrajectory
import dev.dokimos.core.conversation.ConversationalApplication
import dev.dokimos.core.conversation.Message
import dev.dokimos.core.internal.ToolErrors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.future.future
import kotlinx.coroutines.runBlocking
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Utilities and adapters for integrating Dokimos with Google Agent Development Kit (ADK) for Kotlin
 * (`com.google.adk.kt`).
 *
 * Bridges ADK Kotlin types ([Model], [Node], [Workflow], [BaseAgent], [LlmAgent], [Runner],
 * [Session], [Event], [BaseTool], [FunctionDeclaration], [Schema], [UsageMetadata], and
 * [GroundingMetadata]) into Dokimos evaluation primitives ([JudgeLM], [Task], [AsyncTask],
 * [MeasuredTask], [CallMetrics], [AgentTrace], [ToolCall], [ToolDefinition],
 * [ConversationTrajectory], and [ConversationalApplication]).
 */
@Experimental
object AdkSupport {

    /** Default key used to read the user prompt from an [Example]'s inputs. */
    const val INPUT_KEY: String = "input"

    /** Default key used to store the final text output in an evaluation result map. */
    const val OUTPUT_KEY: String = "output"

    /** Default key used to store retrieved context strings for RAG evaluators. */
    const val CONTEXT_KEY: String = "context"

    /** Default key used to store extracted [ToolCall]s for agent evaluators. */
    const val TOOL_CALLS_KEY: String = "toolCalls"

    /** Default key used to store [ToolDefinition]s in `EvalTestCase.metadata`. */
    const val TOOLS_KEY: String = "tools"

    /** Default key used to store task breakdowns in `EvalTestCase.actualOutputs`. */
    const val TASKS_KEY: String = "tasks"

    private const val DEFAULT_USER_ID: String = "dokimos-eval-user"
    private const val DEFAULT_APP_NAME: String = "dokimos_eval"
    private val DEFAULT_ASYNC_SCOPE = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val MAPPER = ObjectMapper()
    private val ERROR_KEYS = listOf("error", "errorMessage", "error_message")

    /** The `response_type` that ADK's `ReflectAndRetryToolPlugin` gives a failed call. */
    private const val RETRY_PLUGIN_RESPONSE_TYPE = "ERROR_HANDLED_BY_REFLECT_AND_RETRY_PLUGIN"
    private val CONTEXT_MAP_KEYS = listOf(
        "response",
        "context",
        "contexts",
        "documents",
        "chunks",
        "results",
        "passages",
        "text",
        "content",
        "snippet",
        "output",
        "result",
    )

    // ==================== Judges ====================

    /**
     * Adapts a suspend prompt handler into a Dokimos [JudgeLM].
     *
     * @param judgeCall suspend function accepting a prompt and returning the judge's response text
     * @return a [JudgeLM] backed by the suspend function
     */
    @JvmStatic
    fun asJudge(judgeCall: suspend (String) -> String): JudgeLM = JudgeLM { prompt ->
        runBlocking { judgeCall(prompt) }
    }

    /**
     * Adapts an ADK Kotlin [Model] into a Dokimos [JudgeLM].
     *
     * @param model the ADK [Model] to use as a judge
     * @return a [JudgeLM] backed by the model
     */
    @JvmStatic
    fun asJudge(model: Model): JudgeLM = JudgeLM { prompt ->
        runBlocking { generateTextFromModel(model, prompt).text }
    }

    /**
     * Adapts an ADK Kotlin [Runner] into a Dokimos [JudgeLM].
     *
     * Each invocation creates an isolated session so judge calls are stateless.
     *
     * @param runner the ADK [Runner] to use as a judge
     * @return a [JudgeLM] backed by the runner
     */
    @JvmStatic
    fun asJudge(runner: Runner): JudgeLM = JudgeLM { prompt ->
        runBlocking {
            val events = runRunnerSuspend(runner, prompt)
            extractFinalResponseText(events)
        }
    }

    /**
     * Adapts an ADK Kotlin [Node] (such as a [BaseAgent] or [Workflow]) into a Dokimos [JudgeLM].
     *
     * @param node the ADK [Node] or [BaseAgent] to use as a judge
     * @return a [JudgeLM] backed by the node
     */
    @JvmStatic
    fun asJudge(node: Node): JudgeLM = asJudge(runnerFor(node))

    // ==================== Synchronous Tasks ====================

    /**
     * Creates a synchronous [Task] from an ADK [Model].
     *
     * @param model the ADK [Model] under test
     * @param inputKey the example input key (defaults to [INPUT_KEY])
     * @param outputKey the output map key (defaults to [OUTPUT_KEY])
     * @return a [Task] returning `mapOf(outputKey to text)`
     */
    @JvmStatic
    fun simpleTask(model: Model, inputKey: String = INPUT_KEY, outputKey: String = OUTPUT_KEY): Task = Task { example ->
        val input = extractInput(example, inputKey)
        val result = runBlocking { generateTextFromModel(model, input) }
        mapOf(outputKey to result.text)
    }

    /**
     * Creates a synchronous [Task] from an ADK [Runner] that captures only the final text response.
     *
     * @param runner the ADK [Runner] under test
     * @param inputKey the example input key (defaults to [INPUT_KEY])
     * @param outputKey the output map key (defaults to [OUTPUT_KEY])
     * @return a [Task] returning `mapOf(outputKey to text)`
     */
    @JvmStatic
    fun simpleTask(runner: Runner, inputKey: String = INPUT_KEY, outputKey: String = OUTPUT_KEY): Task =
        Task { example ->
            val input = extractInput(example, inputKey)
            val events = runBlocking { runRunnerSuspend(runner, input) }
            mapOf(outputKey to extractFinalResponseText(events))
        }

    /**
     * Creates a synchronous [Task] from an ADK [Node] (such as a [BaseAgent] or [Workflow]) that
     * captures only the final text response.
     *
     * @param node the ADK [Node] or [BaseAgent] under test
     * @param inputKey the example input key (defaults to [INPUT_KEY])
     * @param outputKey the output map key (defaults to [OUTPUT_KEY])
     * @return a [Task] returning `mapOf(outputKey to text)`
     */
    @JvmStatic
    fun simpleTask(node: Node, inputKey: String = INPUT_KEY, outputKey: String = OUTPUT_KEY): Task =
        simpleTask(runnerFor(node), inputKey, outputKey)

    /**
     * Creates a synchronous [Task] from an ADK [Runner] that captures the full agent execution
     * trace (`output`, `toolCalls`, and `reasoningSteps`).
     *
     * @param runner the ADK [Runner] under test
     * @param inputKey the example input key (defaults to [INPUT_KEY])
     * @param outputKey the final response output key (defaults to [OUTPUT_KEY])
     * @param toolCallsKey the tool calls output key (defaults to [TOOL_CALLS_KEY])
     * @return a [Task] producing the agent trace map
     */
    @JvmStatic
    fun agentTask(
        runner: Runner,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        toolCallsKey: String = TOOL_CALLS_KEY,
    ): Task = Task { example ->
        val input = extractInput(example, inputKey)
        val trace = toAgentTrace(runner, input)
        traceToOutputMap(trace, outputKey, toolCallsKey)
    }

    /**
     * Creates a synchronous [Task] from an ADK [Node] (such as a [BaseAgent] or [Workflow]) that
     * captures the full agent execution trace (`output`, `toolCalls`, and `reasoningSteps`).
     *
     * @param node the ADK [Node] or [BaseAgent] under test
     * @param inputKey the example input key (defaults to [INPUT_KEY])
     * @param outputKey the final response output key (defaults to [OUTPUT_KEY])
     * @param toolCallsKey the tool calls output key (defaults to [TOOL_CALLS_KEY])
     * @return a [Task] producing the agent trace map
     */
    @JvmStatic
    fun agentTask(
        node: Node,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        toolCallsKey: String = TOOL_CALLS_KEY,
    ): Task = agentTask(runnerFor(node), inputKey, outputKey, toolCallsKey)

    // ==================== RAG Tasks ====================

    /**
     * Creates a synchronous RAG [Task] from an ADK [Runner] that captures the agent trace plus
     * retrieved context strings under [contextKey] for Dokimos RAG evaluators.
     *
     * @param runner the ADK [Runner] under test
     * @param inputKey the example input key (defaults to [INPUT_KEY])
     * @param outputKey the final response output key (defaults to [OUTPUT_KEY])
     * @param contextKey the retrieved contexts output key (defaults to [CONTEXT_KEY])
     * @param retrievalToolNames optional names of tools whose responses should be extracted as
     *   retrieved context
     * @return a [Task] producing `output`, `context`, `toolCalls`, and `reasoningSteps`
     */
    @JvmStatic
    fun ragTask(
        runner: Runner,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        contextKey: String = CONTEXT_KEY,
        retrievalToolNames: List<String> = emptyList(),
    ): Task = Task { example ->
        val input = extractInput(example, inputKey)
        val events = runBlocking { runRunnerSuspend(runner, input) }
        eventsToRagOutputMap(events, outputKey, contextKey, retrievalToolNames)
    }

    /**
     * Creates a synchronous RAG [Task] from an ADK [Node] (such as a [BaseAgent] or [Workflow])
     * that captures the agent trace plus retrieved context strings under [contextKey] for Dokimos
     * RAG evaluators.
     *
     * @param node the ADK [Node] or [BaseAgent] under test
     * @param inputKey the example input key (defaults to [INPUT_KEY])
     * @param outputKey the final response output key (defaults to [OUTPUT_KEY])
     * @param contextKey the retrieved contexts output key (defaults to [CONTEXT_KEY])
     * @param retrievalToolNames optional names of tools whose responses should be extracted as
     *   retrieved context
     * @return a [Task] producing `output`, `context`, `toolCalls`, and `reasoningSteps`
     */
    @JvmStatic
    fun ragTask(
        node: Node,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        contextKey: String = CONTEXT_KEY,
        retrievalToolNames: List<String> = emptyList(),
    ): Task = ragTask(runnerFor(node), inputKey, outputKey, contextKey, retrievalToolNames)

    // ==================== Asynchronous Tasks ====================

    /**
     * Creates an [AsyncTask] from an ADK [Model], bridging its `Flow<LlmResponse>` to a
     * [java.util.concurrent.CompletableFuture] and capturing [CallMetrics] (tokens, latency, and
     * optional USD cost when [priceTable] is supplied).
     *
     * @param model the ADK [Model] under test
     * @param modelId optional model identifier for cost lookup (defaults to `model.name`)
     * @param priceTable optional [PriceTable] for USD cost calculation
     * @param inputKey the example input key (defaults to [INPUT_KEY])
     * @param outputKey the output map key (defaults to [OUTPUT_KEY])
     * @param scope the coroutine scope used to launch each invocation
     * @return an [AsyncTask]
     */
    @JvmStatic
    fun asyncTask(
        model: Model,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        scope: CoroutineScope = DEFAULT_ASYNC_SCOPE,
    ): AsyncTask = AsyncTask { example ->
        scope.future {
            val input = extractInput(example, inputKey)
            val start = System.nanoTime()
            val result = generateTextFromModel(model, input)
            val latencyMs = maxOf(0L, (System.nanoTime() - start) / 1_000_000L)
            val effectiveModelId = modelId ?: if (priceTable != null) model.name else null
            val metrics = toCallMetrics(result.usage, latencyMs, effectiveModelId, priceTable)
            TaskResult(mapOf(outputKey to result.text), metrics)
        }
    }

    /**
     * Creates an [AsyncTask] from an ADK [Runner] that captures the final text response and
     * [CallMetrics] (tokens, latency, and optional USD cost when [priceTable] is supplied).
     *
     * @param runner the ADK [Runner] under test
     * @param modelId optional model identifier for cost lookup
     * @param priceTable optional [PriceTable] for USD cost calculation
     * @param inputKey the example input key (defaults to [INPUT_KEY])
     * @param outputKey the output map key (defaults to [OUTPUT_KEY])
     * @param scope the coroutine scope used to launch each invocation
     * @return an [AsyncTask]
     */
    @JvmStatic
    fun asyncTask(
        runner: Runner,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        scope: CoroutineScope = DEFAULT_ASYNC_SCOPE,
    ): AsyncTask = AsyncTask { example ->
        scope.future {
            val input = extractInput(example, inputKey)
            val start = System.nanoTime()
            val events = runRunnerSuspend(runner, input)
            val latencyMs = maxOf(0L, (System.nanoTime() - start) / 1_000_000L)
            val effectiveModelId = modelId ?: if (priceTable != null) resolveModelId(runner) else null
            val metrics = toCallMetrics(events, latencyMs, effectiveModelId, priceTable)
            TaskResult(mapOf(outputKey to extractFinalResponseText(events)), metrics)
        }
    }

    /**
     * Creates an [AsyncTask] from an ADK [Node] (such as a [BaseAgent] or [Workflow]) that
     * captures the final text response and [CallMetrics].
     */
    @JvmStatic
    fun asyncTask(
        node: Node,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        scope: CoroutineScope = DEFAULT_ASYNC_SCOPE,
    ): AsyncTask = asyncTask(runnerFor(node), modelId, priceTable, inputKey, outputKey, scope)

    /**
     * Creates an [AsyncTask] from an ADK [Runner] that captures the full agent execution trace
     * (`output`, `toolCalls`, and `reasoningSteps`) and [CallMetrics].
     */
    @JvmStatic
    fun asyncAgentTask(
        runner: Runner,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        toolCallsKey: String = TOOL_CALLS_KEY,
        scope: CoroutineScope = DEFAULT_ASYNC_SCOPE,
    ): AsyncTask = AsyncTask { example ->
        scope.future {
            val input = extractInput(example, inputKey)
            val start = System.nanoTime()
            val events = runRunnerSuspend(runner, input)
            val latencyMs = maxOf(0L, (System.nanoTime() - start) / 1_000_000L)
            val trace = toAgentTrace(events)
            val effectiveModelId = modelId ?: if (priceTable != null) resolveModelId(runner) else null
            val metrics = toCallMetrics(events, latencyMs, effectiveModelId, priceTable)
            TaskResult(traceToOutputMap(trace, outputKey, toolCallsKey), metrics)
        }
    }

    /**
     * Creates an [AsyncTask] from an ADK [Node] (such as a [BaseAgent] or [Workflow]) that
     * captures the full agent execution trace and [CallMetrics].
     */
    @JvmStatic
    fun asyncAgentTask(
        node: Node,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        toolCallsKey: String = TOOL_CALLS_KEY,
        scope: CoroutineScope = DEFAULT_ASYNC_SCOPE,
    ): AsyncTask = asyncAgentTask(runnerFor(node), modelId, priceTable, inputKey, outputKey, toolCallsKey, scope)

    /**
     * Creates an [AsyncTask] from an ADK [Runner] that captures the agent trace, retrieved
     * context strings under [contextKey], and [CallMetrics].
     */
    @JvmStatic
    fun asyncRagTask(
        runner: Runner,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        contextKey: String = CONTEXT_KEY,
        retrievalToolNames: List<String> = emptyList(),
        scope: CoroutineScope = DEFAULT_ASYNC_SCOPE,
    ): AsyncTask = AsyncTask { example ->
        scope.future {
            val input = extractInput(example, inputKey)
            val start = System.nanoTime()
            val events = runRunnerSuspend(runner, input)
            val latencyMs = maxOf(0L, (System.nanoTime() - start) / 1_000_000L)
            val effectiveModelId = modelId ?: if (priceTable != null) resolveModelId(runner) else null
            val metrics = toCallMetrics(events, latencyMs, effectiveModelId, priceTable)
            TaskResult(eventsToRagOutputMap(events, outputKey, contextKey, retrievalToolNames), metrics)
        }
    }

    /**
     * Creates an [AsyncTask] from an ADK [Node] (such as a [BaseAgent] or [Workflow]) that
     * captures the agent trace, retrieved context strings under [contextKey], and [CallMetrics].
     */
    @JvmStatic
    fun asyncRagTask(
        node: Node,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        contextKey: String = CONTEXT_KEY,
        retrievalToolNames: List<String> = emptyList(),
        scope: CoroutineScope = DEFAULT_ASYNC_SCOPE,
    ): AsyncTask = asyncRagTask(
        runnerFor(node),
        modelId,
        priceTable,
        inputKey,
        outputKey,
        contextKey,
        retrievalToolNames,
        scope,
    )

    // ==================== Measured Tasks & CallMetrics ====================

    /**
     * Converts an ADK [UsageMetadata] and wall-clock latency into a Dokimos [CallMetrics] record.
     *
     * `tokensOut` is computed as `candidatesTokenCount + thoughtsTokenCount` because thinking
     * tokens are billed at the output token rate. All-zero token counts are treated as unreported
     * (`null`) to match the other Dokimos adapters.
     */
    @JvmStatic
    fun toCallMetrics(
        usage: UsageMetadata?,
        latencyMs: Long,
        modelId: String? = null,
        priceTable: PriceTable? = null,
    ): CallMetrics {
        if (usage == null) {
            return CallMetrics(null, null, null, latencyMs)
        }
        val p = usage.promptTokenCount ?: 0
        val c = (usage.candidatesTokenCount ?: 0) + (usage.thoughtsTokenCount ?: 0)
        val tokensIn = if (p > 0 || c > 0) p else null
        val tokensOut = if (p > 0 || c > 0) c else null
        val cost = if (priceTable != null && modelId != null && tokensIn != null && tokensOut != null) {
            priceTable.costUsd(modelId, tokensIn, tokensOut)
        } else {
            null
        }
        return CallMetrics(tokensIn, tokensOut, cost, latencyMs)
    }

    /**
     * Aggregates token usage across all non-partial [Event]s in an agent run and computes
     * [CallMetrics], summing `promptTokenCount` for `tokensIn` and
     * `candidatesTokenCount + thoughtsTokenCount` for `tokensOut`.
     */
    @JvmStatic
    fun toCallMetrics(
        events: List<Event>,
        latencyMs: Long,
        modelId: String? = null,
        priceTable: PriceTable? = null,
    ): CallMetrics {
        var pSum = 0
        var cSum = 0
        var detectedModelId: String? = null

        for (event in nonPartialEvents(events)) {
            if (detectedModelId == null && !event.modelVersion.isNullOrBlank()) {
                detectedModelId = event.modelVersion
            }
            val usage = event.usageMetadata ?: continue
            pSum += usage.promptTokenCount ?: 0
            cSum += (usage.candidatesTokenCount ?: 0) + (usage.thoughtsTokenCount ?: 0)
        }

        val tokensIn = if (pSum > 0 || cSum > 0) pSum else null
        val tokensOut = if (pSum > 0 || cSum > 0) cSum else null
        val effectiveModelId = if (!modelId.isNullOrBlank()) modelId else detectedModelId
        val cost = if (priceTable != null && effectiveModelId != null && tokensIn != null && tokensOut != null) {
            priceTable.costUsd(effectiveModelId, tokensIn, tokensOut)
        } else {
            null
        }
        return CallMetrics(tokensIn, tokensOut, cost, latencyMs)
    }

    /**
     * Creates a [MeasuredTask] from an ADK [Model], capturing token counts, latency, and optional
     * USD cost.
     */
    @JvmStatic
    fun measuredTask(
        model: Model,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
    ): MeasuredTask = MeasuredTask { example ->
        val input = extractInput(example, inputKey)
        val start = System.nanoTime()
        val result = runBlocking { generateTextFromModel(model, input) }
        val latencyMs = maxOf(0L, (System.nanoTime() - start) / 1_000_000L)
        val effectiveModelId = modelId ?: if (priceTable != null) model.name else null
        val metrics = toCallMetrics(result.usage, latencyMs, effectiveModelId, priceTable)
        TaskResult(mapOf(outputKey to result.text), metrics)
    }

    /**
     * Creates a [MeasuredTask] from an ADK [Runner], capturing the final text response along with
     * aggregated token counts, latency, and optional USD cost.
     */
    @JvmStatic
    fun measuredTask(
        runner: Runner,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
    ): MeasuredTask = MeasuredTask { example ->
        val input = extractInput(example, inputKey)
        val start = System.nanoTime()
        val events = runBlocking { runRunnerSuspend(runner, input) }
        val latencyMs = maxOf(0L, (System.nanoTime() - start) / 1_000_000L)
        val effectiveModelId = modelId ?: if (priceTable != null) resolveModelId(runner) else null
        val metrics = toCallMetrics(events, latencyMs, effectiveModelId, priceTable)
        TaskResult(mapOf(outputKey to extractFinalResponseText(events)), metrics)
    }

    /**
     * Creates a [MeasuredTask] from an ADK [Node] (such as a [BaseAgent] or [Workflow]),
     * capturing the final text response along with aggregated token counts, latency, and optional
     * USD cost.
     */
    @JvmStatic
    fun measuredTask(
        node: Node,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
    ): MeasuredTask = measuredTask(runnerFor(node), modelId, priceTable, inputKey, outputKey)

    /**
     * Creates a [MeasuredTask] from an ADK [Runner] that captures both the full agent trace
     * (`output`, `toolCalls`, `steps`, `metadata`) and [CallMetrics].
     */
    @JvmStatic
    fun measuredAgentTask(
        runner: Runner,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        toolCallsKey: String = TOOL_CALLS_KEY,
    ): MeasuredTask = MeasuredTask { example ->
        val input = extractInput(example, inputKey)
        val start = System.nanoTime()
        val events = runBlocking { runRunnerSuspend(runner, input) }
        val latencyMs = maxOf(0L, (System.nanoTime() - start) / 1_000_000L)
        val trace = toAgentTrace(events)
        val effectiveModelId = modelId ?: if (priceTable != null) resolveModelId(runner) else null
        val metrics = toCallMetrics(events, latencyMs, effectiveModelId, priceTable)
        TaskResult(traceToOutputMap(trace, outputKey, toolCallsKey), metrics)
    }

    /**
     * Creates a [MeasuredTask] from an ADK [Node] (such as a [BaseAgent] or [Workflow]) that
     * captures both the full agent trace and [CallMetrics].
     */
    @JvmStatic
    fun measuredAgentTask(
        node: Node,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        toolCallsKey: String = TOOL_CALLS_KEY,
    ): MeasuredTask = measuredAgentTask(runnerFor(node), modelId, priceTable, inputKey, outputKey, toolCallsKey)

    /**
     * Creates a [MeasuredTask] from an ADK [Runner] that captures the agent trace, retrieved RAG
     * contexts under [contextKey], and [CallMetrics].
     */
    @JvmStatic
    fun measuredRagTask(
        runner: Runner,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        contextKey: String = CONTEXT_KEY,
        retrievalToolNames: List<String> = emptyList(),
    ): MeasuredTask = MeasuredTask { example ->
        val input = extractInput(example, inputKey)
        val start = System.nanoTime()
        val events = runBlocking { runRunnerSuspend(runner, input) }
        val latencyMs = maxOf(0L, (System.nanoTime() - start) / 1_000_000L)
        val effectiveModelId = modelId ?: if (priceTable != null) resolveModelId(runner) else null
        val metrics = toCallMetrics(events, latencyMs, effectiveModelId, priceTable)
        TaskResult(eventsToRagOutputMap(events, outputKey, contextKey, retrievalToolNames), metrics)
    }

    /**
     * Creates a [MeasuredTask] from an ADK [Node] (such as a [BaseAgent] or [Workflow]) that
     * captures the agent trace, retrieved RAG contexts under [contextKey], and [CallMetrics].
     */
    @JvmStatic
    fun measuredRagTask(
        node: Node,
        modelId: String? = null,
        priceTable: PriceTable? = null,
        inputKey: String = INPUT_KEY,
        outputKey: String = OUTPUT_KEY,
        contextKey: String = CONTEXT_KEY,
        retrievalToolNames: List<String> = emptyList(),
    ): MeasuredTask = measuredRagTask(
        runnerFor(node),
        modelId,
        priceTable,
        inputKey,
        outputKey,
        contextKey,
        retrievalToolNames,
    )

    // ==================== AgentTrace & Tool Extraction ====================

    /**
     * Runs an ADK [Node] (such as a [BaseAgent] or [Workflow]) with the given [input] and captures
     * the resulting [AgentTrace].
     */
    @JvmStatic
    fun toAgentTrace(node: Node, input: String): AgentTrace = toAgentTrace(runnerFor(node), input)

    /**
     * Runs an ADK [Runner] with the given [input] in a fresh session and captures the resulting
     * [AgentTrace].
     */
    @JvmStatic
    fun toAgentTrace(runner: Runner, input: String): AgentTrace = runBlocking {
        val start = System.nanoTime()
        val events = runRunnerSuspend(runner, input)
        val latencyMs = maxOf(0L, (System.nanoTime() - start) / 1_000_000L)
        buildAgentTrace(events, latencyMs)
    }

    /**
     * Extracts a Dokimos [AgentTrace] from an ADK [Session]'s event history.
     */
    @JvmStatic
    fun toAgentTrace(session: Session): AgentTrace = toAgentTrace(session.events)

    /**
     * Extracts a Dokimos [AgentTrace] from a list of ADK [Event]s.
     */
    @JvmStatic
    fun toAgentTrace(events: List<Event>): AgentTrace = buildAgentTrace(events, null)

    /**
     * Extracts Dokimos [ToolCall]s from a list of ADK [Event]s, pairing each [FunctionCall] with
     * its corresponding [FunctionResponse] by call ID or function name. When a call gets a second
     * response, for example after an approval, the last one counts.
     *
     * A call that waits for an approval, a sign-in or a later answer has `pending` set to `true` in
     * its metadata instead of `error`. The function calls that ADK adds itself to ask the user are
     * left out.
     */
    @JvmStatic
    fun toToolCalls(events: List<Event>): List<ToolCall> {
        if (events.isEmpty()) return emptyList()

        val cleanEvents = nonPartialEvents(events)
        val usedResponse = Array(cleanEvents.size) { idx ->
            BooleanArray(cleanEvents[idx].functionResponses().size)
        }
        val eventsById = eventsById(cleanEvents)
        val result = ArrayList<ToolCall>()

        for (i in cleanEvents.indices) {
            val event = cleanEvents[i]
            val calls = event.functionCalls()
            if (calls.isEmpty()) continue

            for (fc in calls) {
                if (fc.name.isBlank() || isRequestToUser(fc)) continue
                val fcId = fc.id
                var matched: FunctionResponse? = null
                var responseEvent: Event? = null

                // 1. Match by non-empty call ID across subsequent events (handles parallel branches).
                // The last response wins, unless another call uses the same ID.
                if (!fcId.isNullOrBlank()) {
                    var sharedId = calls.count { it.id == fcId } > 1
                    for (j in eventsById[fcId].orEmpty()) {
                        if (j < i) continue
                        if (sharedId && matched != null) break
                        val next = cleanEvents[j]
                        if (j > i && next.functionCalls().any { it.id == fcId }) {
                            if (sameExecutionStream(event, next)) break
                            sharedId = true
                            continue
                        }
                        val responses = next.functionResponses()
                        for (r in responses.indices) {
                            if (!usedResponse[j][r] && fcId == responses[r].id) {
                                matched = responses[r]
                                responseEvent = next
                                usedResponse[j][r] = true
                                break
                            }
                        }
                    }
                }

                // 2. Fallback: match by tool name within the same execution stream
                if (matched == null) {
                    for (j in i until cleanEvents.size) {
                        val next = cleanEvents[j]
                        if (j > i && next.functionCalls().isNotEmpty() && sameExecutionStream(event, next)) {
                            break
                        }
                        val responses = next.functionResponses()
                        for (r in responses.indices) {
                            val noId = fcId.isNullOrBlank() || responses[r].id.isNullOrBlank()
                            if (!usedResponse[j][r] && noId && fc.name == responses[r].name) {
                                matched = responses[r]
                                responseEvent = next
                                usedResponse[j][r] = true
                                break
                            }
                        }
                        if (matched != null) break
                    }
                }

                val toolCall = toToolCall(fc, matched)
                val meta = LinkedHashMap<String, Any>(toolCall.metadata())
                if (isPending(fcId, event, responseEvent)) {
                    meta.remove("error")
                    meta["pending"] = true
                }
                if (event.author.isNotBlank()) {
                    meta["author"] = event.author
                }
                if (!event.branch.isNullOrBlank()) {
                    meta["branch"] = event.branch!!
                }
                event.nodeInfo?.let { info ->
                    if (info.path.isNotBlank()) {
                        meta["nodePath"] = info.path
                    }
                    val nodeName = info.name
                    if (!nodeName.isNullOrBlank()) {
                        meta["nodeName"] = nodeName
                    }
                }
                result.add(
                    ToolCall.builder()
                        .name(toolCall.name())
                        .arguments(toolCall.arguments())
                        .result(toolCall.result())
                        .metadata(meta)
                        .build(),
                )
            }
        }
        return result.toList()
    }

    /**
     * Converts an ADK [FunctionCall] and optional [FunctionResponse] into a Dokimos [ToolCall].
     * The metadata has an `error` entry only when there is a response.
     */
    @JvmStatic
    fun toToolCall(functionCall: FunctionCall, functionResponse: FunctionResponse? = null): ToolCall {
        val name = functionCall.name
        val args = nonNullMap(functionCall.args)
        val metadata = LinkedHashMap<String, Any>()
        if (!functionCall.id.isNullOrBlank()) {
            metadata["id"] = functionCall.id!!
        }

        var resultStr: String? = null
        if (functionResponse != null) {
            val respMap = functionResponse.response
            metadata["error"] = isErrorMap(respMap)
            resultStr = serializeResult(respMap)
            if (!metadata.containsKey("id") && !functionResponse.id.isNullOrBlank()) {
                metadata["id"] = functionResponse.id!!
            }
        }

        return ToolCall.builder()
            .name(name)
            .arguments(args)
            .result(resultStr)
            .metadata(metadata)
            .build()
    }

    // ==================== Tool Definitions & Schema Conversion ====================

    /**
     * Extracts [ToolDefinition]s from an ADK [Node], including tools from sub-agents and
     * [Workflow] nodes.
     */
    @JvmStatic
    fun toToolDefinitions(node: Node): List<ToolDefinition> {
        val tools = ArrayList<BaseTool>()
        collectAgentTools(node, tools, Collections.newSetFromMap(IdentityHashMap()))
        return toToolDefinitions(tools)
    }

    /**
     * Converts a list of ADK [BaseTool]s into Dokimos [ToolDefinition]s, deduplicating by tool
     * name while preserving declaration order.
     */
    @JvmStatic
    fun toToolDefinitions(tools: List<BaseTool>): List<ToolDefinition> {
        if (tools.isEmpty()) return emptyList()
        val defsByName = LinkedHashMap<String, ToolDefinition>()
        for (tool in tools) {
            val def = toToolDefinition(tool)
            defsByName.putIfAbsent(def.name(), def)
        }
        return defsByName.values.toList()
    }

    /**
     * Extracts [ToolDefinition]s from an [AdkTraceCollector] that observed an agent run.
     */
    @JvmStatic
    fun toToolDefinitions(collector: AdkTraceCollector): List<ToolDefinition> = collector.toolDefinitions()

    /**
     * Converts a single ADK [BaseTool] into a Dokimos [ToolDefinition].
     */
    @JvmStatic
    fun toToolDefinition(tool: BaseTool): ToolDefinition {
        val declaration = tool.declaration()
        if (declaration != null) {
            return toToolDefinition(declaration)
        }
        return ToolDefinition.of(
            tool.name,
            tool.description,
            mapOf("type" to "object", "properties" to emptyMap<String, Any>()),
        )
    }

    /**
     * Converts an ADK [FunctionDeclaration] into a Dokimos [ToolDefinition].
     */
    @JvmStatic
    fun toToolDefinition(declaration: FunctionDeclaration): ToolDefinition {
        val schemaMap = toSchemaMap(declaration.parameters)
        return ToolDefinition.of(declaration.name, declaration.description, schemaMap)
    }

    /**
     * Recursively converts an ADK [Schema] into a standard JSON Schema `Map<String, Any>` with
     * lowercase type names (`"object"`, `"string"`, `"integer"`, `"number"`, `"boolean"`,
     * `"array"`).
     */
    @JvmStatic
    fun toSchemaMap(schema: Schema?): Map<String, Any> {
        if (schema == null) {
            return mapOf("type" to "object")
        }
        val map = LinkedHashMap<String, Any>()
        val typeName = schema.type?.name
        if (!typeName.isNullOrBlank() && typeName != "TYPE_UNSPECIFIED") {
            map["type"] = typeName.lowercase()
        } else if (!schema.properties.isNullOrEmpty()) {
            map["type"] = "object"
        } else if (schema.items != null) {
            map["type"] = "array"
        } else if (schema.anyOf.isNullOrEmpty()) {
            map["type"] = "object"
        }

        if (!schema.description.isNullOrBlank()) {
            map["description"] = schema.description!!
        }
        if (!schema.title.isNullOrBlank()) {
            map["title"] = schema.title!!
        }
        if (!schema.format.isNullOrBlank()) {
            map["format"] = schema.format!!
        }
        if (!schema.pattern.isNullOrBlank()) {
            map["pattern"] = schema.pattern!!
        }
        schema.nullable?.let { map["nullable"] = it }
        schema.default?.let { map["default"] = it }
        schema.minimum?.let { map["minimum"] = it }
        schema.maximum?.let { map["maximum"] = it }
        schema.minItems?.let { map["minItems"] = it }
        schema.maxItems?.let { map["maxItems"] = it }
        schema.minLength?.let { map["minLength"] = it }
        schema.maxLength?.let { map["maxLength"] = it }
        schema.minProperties?.let { map["minProperties"] = it }
        schema.maxProperties?.let { map["maxProperties"] = it }

        if (!schema.enum.isNullOrEmpty()) {
            map["enum"] = schema.enum!!.toList()
        }
        if (!schema.required.isNullOrEmpty()) {
            map["required"] = schema.required!!.toList()
        }
        if (!schema.properties.isNullOrEmpty()) {
            val props = LinkedHashMap<String, Any>()
            for ((k, v) in schema.properties!!) {
                props[k] = toSchemaMap(v)
            }
            map["properties"] = Collections.unmodifiableMap(props)
        }
        schema.items?.let { map["items"] = toSchemaMap(it) }
        if (!schema.anyOf.isNullOrEmpty()) {
            map["anyOf"] = schema.anyOf!!.map { toSchemaMap(it) }
        }

        return Collections.unmodifiableMap(map)
    }

    // ==================== Plugin Attachment & RAG Context Extraction ====================

    /**
     * Creates and registers an [AdkTraceCollector] plugin on the given [InMemoryRunner.Builder].
     */
    @JvmStatic
    fun attach(
        builder: InMemoryRunner.Builder,
        collector: AdkTraceCollector = AdkTraceCollector(),
    ): AdkTraceCollector {
        builder.plugins(listOf(collector))
        return collector
    }

    /**
     * Creates and registers an [AdkTraceCollector] plugin on the given [App.Builder].
     */
    @JvmStatic
    fun attach(builder: App.Builder, collector: AdkTraceCollector = AdkTraceCollector()): AdkTraceCollector {
        builder.plugins(listOf(collector))
        return collector
    }

    /**
     * Extracts retrieved context strings from a list of ADK [Event]s for use with Dokimos RAG
     * evaluators (`FaithfulnessEvaluator`, `ContextualRelevanceEvaluator`, etc.).
     *
     * Collects text from:
     * 1. [Event.groundingMetadata] chunks (`retrievedContext.text`, `web.title`, `web.uri`)
     * 2. [FunctionResponse] payloads of retrieval tools (when [retrievalToolNames] are specified,
     *    only matching tools are inspected; when empty, any tool response carrying standard context
     *    keys such as `"context"`, `"contexts"`, `"documents"`, `"chunks"`, `"results"`, or
     *    `"passages"` is extracted)
     */
    @JvmStatic
    fun extractTexts(events: List<Event>, vararg retrievalToolNames: String): List<String> {
        if (events.isEmpty()) return emptyList()
        val filterNames = retrievalToolNames.filter { it.isNotBlank() }.toSet()
        val contexts = ArrayList<String>()
        for (event in nonPartialEvents(events)) {
            contexts.addAll(extractTexts(event.groundingMetadata))
            for (fr in event.functionResponses()) {
                val explicitTool = filterNames.isNotEmpty() && fr.name in filterNames
                val implicitRagTool = filterNames.isEmpty() && isImplicitRagResponse(fr.name, fr.response)
                if (explicitTool || implicitRagTool) {
                    extractStringsFromPayload(fr.response, explicitTool, contexts)
                }
            }
        }
        return contexts.toList()
    }

    /**
     * Extracts retrieved context strings from an ADK [GroundingMetadata] instance.
     */
    @JvmStatic
    fun extractTexts(groundingMetadata: GroundingMetadata?): List<String> {
        val chunks = groundingMetadata?.groundingChunks ?: return emptyList()
        val texts = ArrayList<String>()
        for (chunk in chunks) {
            val rc = chunk.retrievedContext
            if (rc != null) {
                if (!rc.text.isNullOrBlank()) {
                    texts.add(rc.text!!)
                    continue
                }
                if (!rc.title.isNullOrBlank()) {
                    texts.add(rc.title!!)
                    continue
                }
            }
            val web = chunk.web
            if (web != null) {
                val title = web.title.orEmpty()
                val uri = web.uri.orEmpty()
                if (title.isNotBlank() && uri.isNotBlank()) {
                    texts.add("$title ($uri)")
                } else if (title.isNotBlank()) {
                    texts.add(title)
                } else if (uri.isNotBlank()) {
                    texts.add(uri)
                }
            }
        }
        return texts.toList()
    }

    // ==================== Multi-Turn Conversations ====================

    /**
     * Converts an ADK [Session] into a Dokimos [ConversationTrajectory] for multi-turn evaluation.
     */
    @JvmStatic
    fun toConversationTrajectory(session: Session, scenario: String = ""): ConversationTrajectory =
        toConversationTrajectory(session.events, scenario)

    /**
     * Converts a list of ADK [Event]s into a Dokimos [ConversationTrajectory], folding user turns
     * and assistant turns (with their executed [ToolCall]s).
     */
    @JvmStatic
    fun toConversationTrajectory(events: List<Event>, scenario: String = ""): ConversationTrajectory {
        val builder = ConversationTrajectory.builder().scenario(scenario)
        if (events.isEmpty()) {
            return builder.build()
        }
        val cleanEvents = nonPartialEvents(events)
        val currentAssistantTurnEvents = ArrayList<Event>()

        for (event in cleanEvents) {
            if (isUserTextEvent(event)) {
                if (currentAssistantTurnEvents.isNotEmpty()) {
                    appendAssistantTurnMessage(builder, currentAssistantTurnEvents)
                    currentAssistantTurnEvents.clear()
                }
                builder.userMessage(extractEventText(event))
            } else {
                currentAssistantTurnEvents.add(event)
            }
        }
        if (currentAssistantTurnEvents.isNotEmpty()) {
            appendAssistantTurnMessage(builder, currentAssistantTurnEvents)
        }
        return builder.build()
    }

    /**
     * Adapts an ADK [Node] (such as a [BaseAgent] or [Workflow]) as a stateful Dokimos
     * [ConversationalApplication] suitable for use with `ConversationSimulator`.
     */
    @JvmStatic
    fun asConversationalApp(node: Node): ConversationalApplication = asConversationalApp(runnerFor(node))

    /**
     * Adapts an ADK [Runner] as a stateful Dokimos [ConversationalApplication] suitable for use
     * with `ConversationSimulator`.
     */
    @JvmStatic
    fun asConversationalApp(
        runner: Runner,
        userId: String = DEFAULT_USER_ID,
        sessionId: String = UUID.randomUUID().toString(),
    ): ConversationalApplication {
        val activeSessionId = AtomicReference(sessionId)
        val processedUserMessages = AtomicInteger(0)
        val firstUserMessageRef = AtomicReference<String?>(null)
        return ConversationalApplication { trajectory ->
            val userMessages = trajectory?.userMessages().orEmpty()
            if (userMessages.isEmpty()) {
                return@ConversationalApplication Message.assistant("")
            }
            val firstContent = userMessages[0].content()
            val prevProcessed = processedUserMessages.get()
            if (userMessages.size <= prevProcessed ||
                (prevProcessed > 0 && firstUserMessageRef.get() != firstContent)
            ) {
                processedUserMessages.set(0)
                activeSessionId.set(UUID.randomUUID().toString())
                firstUserMessageRef.set(firstContent)
            } else if (prevProcessed == 0) {
                firstUserMessageRef.set(firstContent)
            }

            val startIndex = processedUserMessages.get()
            val currentSessionId = activeSessionId.get()
            var lastTurnEvents: List<Event> = emptyList()
            for (i in startIndex until userMessages.size) {
                lastTurnEvents = runBlocking {
                    runRunnerInSessionSuspend(runner, userId, currentSessionId, userMessages[i].content())
                }
                processedUserMessages.set(i + 1)
            }
            val trace = toAgentTrace(lastTurnEvents)
            Message.assistant(trace.finalResponse(), trace.toolCalls())
        }
    }

    // ==================== Internal Helpers ====================

    internal suspend fun runRunnerSuspend(runner: Runner, input: String): List<Event> {
        val sessionId = UUID.randomUUID().toString()
        val userContent = Content.fromText(Role.USER, input)
        val userEvent = Event(author = Role.USER, content = userContent)
        val emitted = runner.runAsync(
            userId = DEFAULT_USER_ID,
            sessionId = sessionId,
            newMessage = userContent,
        ).toList()
        return prependUserEventIfMissing(userEvent, emitted)
    }

    private suspend fun runRunnerInSessionSuspend(
        runner: Runner,
        userId: String,
        sessionId: String,
        input: String,
    ): List<Event> {
        val userContent = Content.fromText(Role.USER, input)
        return runner.runAsync(
            userId = userId,
            sessionId = sessionId,
            newMessage = userContent,
        ).toList()
    }

    private fun prependUserEventIfMissing(userEvent: Event, emitted: List<Event>): List<Event> {
        val hasUserEvent = emitted.any {
            Role.USER.equals(it.author, ignoreCase = true) ||
                Role.USER.equals(it.content?.role, ignoreCase = true)
        }
        if (hasUserEvent) return emitted
        val all = ArrayList<Event>(emitted.size + 1)
        all.add(userEvent)
        all.addAll(emitted)
        return all
    }

    private data class ModelCallResult(val text: String, val usage: UsageMetadata?)

    private suspend fun generateTextFromModel(model: Model, prompt: String): ModelCallResult {
        val request = LlmRequest(
            model = model,
            contents = listOf(Content.fromText(Role.USER, prompt)),
        )
        val responses: List<LlmResponse> = model.generateContent(request, stream = false).toList()
        val sb = StringBuilder()
        var lastUsage: UsageMetadata? = null
        for (response in responses) {
            response.usageMetadata?.let { lastUsage = it }
            if (response.partial) continue
            val parts = response.content?.parts ?: continue
            for (part in parts) {
                if (part.thought == true) continue
                part.text?.let { sb.append(it) }
            }
        }
        return ModelCallResult(sb.toString().trim(), lastUsage)
    }

    private fun nonPartialEvents(events: List<Event>): List<Event> {
        val nonPartial = events.filter { !it.partial }
        return nonPartial.ifEmpty { events }
    }

    internal fun buildAgentTrace(events: List<Event>, latencyMs: Long?): AgentTrace {
        if (events.isEmpty()) {
            return AgentTrace.builder().finalResponse("").build()
        }
        val cleanEvents = nonPartialEvents(events)
        val toolCalls = toToolCalls(cleanEvents)
        val builder = AgentTrace.builder().toolCalls(toolCalls)
        var modelId: String? = null
        var totalIn = 0
        var totalOut = 0
        var totalThoughts = 0
        var hasIn = false
        var hasOut = false
        var hasThoughts = false
        val visitedNodes = ArrayList<String>()
        var lastVisitedPath: String? = null
        val routes = LinkedHashMap<String, MutableList<Any>>()
        val nodeOutputs = LinkedHashMap<String, Any>()
        var rootOutput: Any? = null

        for (event in cleanEvents) {
            if (modelId == null && !event.modelVersion.isNullOrBlank()) {
                modelId = event.modelVersion
            }
            event.usageMetadata?.let { u ->
                val p = u.promptTokenCount
                val c = u.candidatesTokenCount
                val t = u.thoughtsTokenCount
                val anyPositive = (p != null && p > 0) || (c != null && c > 0) || (t != null && t > 0)
                if (anyPositive) {
                    if (p != null) {
                        totalIn += p
                        hasIn = true
                    }
                    if (c != null) {
                        totalOut += c
                        hasOut = true
                    }
                    if (t != null && t > 0) {
                        totalThoughts += t
                        hasThoughts = true
                    }
                }
            }

            val parts = event.content?.parts.orEmpty()
            for (part in parts) {
                if (part.thought == true && !part.text.isNullOrBlank()) {
                    builder.addReasoningStep(part.text!!)
                }
            }

            event.nodeInfo?.let { info ->
                val path = info.path
                val nodeName = info.name
                if (path.isNotBlank() && !nodeName.isNullOrBlank() && path != lastVisitedPath) {
                    visitedNodes.add(nodeName)
                    lastVisitedPath = path
                }
                if (!isUserTextEvent(event) && !info.outputFor.isNullOrEmpty()) {
                    val outputValue = extractNodeOutputValue(event, info)
                    if (outputValue != null) {
                        val key = nodeName?.takeIf { it.isNotBlank() }
                            ?: path.takeIf { it.isNotBlank() }
                            ?: event.author.takeIf { it.isNotBlank() }
                        if (key != null) {
                            nodeOutputs[key] = outputValue
                        }
                    }
                    if (hasRootOutputTarget(event) &&
                        event.output != null &&
                        event.output !is Content
                    ) {
                        rootOutput = event.output
                    }
                }
            }

            val emittedRoutes = event.actions.route
            if (!emittedRoutes.isNullOrEmpty()) {
                val routeNode = event.nodeInfo?.name?.takeIf { it.isNotBlank() }
                    ?: event.author.takeIf { it.isNotBlank() }
                    ?: "unknown"
                val scalars = routes.getOrPut(routeNode) { ArrayList() }
                for (route in emittedRoutes) {
                    scalars.add(unwrapRouteValue(route))
                }
            }
        }

        val metadata = LinkedHashMap<String, Any>()
        latencyMs?.let { metadata["latencyMs"] = it }
        modelId?.let { metadata["modelVersion"] = it }
        if (hasIn) metadata["promptTokenCount"] = totalIn
        if (hasOut) metadata["candidatesTokenCount"] = totalOut
        if (hasThoughts) metadata["thoughtsTokenCount"] = totalThoughts
        if (visitedNodes.isNotEmpty()) metadata["visitedNodes"] = visitedNodes.toList()
        if (routes.isNotEmpty()) {
            metadata["routes"] = Collections.unmodifiableMap(routes.mapValues { (_, v) -> v.toList() })
        }
        if (nodeOutputs.isNotEmpty()) metadata["nodeOutputs"] = Collections.unmodifiableMap(nodeOutputs)
        rootOutput?.let { metadata["output"] = it }

        return builder
            .finalResponse(extractFinalResponseText(cleanEvents))
            .metadata(metadata)
            .build()
    }

    private fun extractNodeOutputValue(event: Event, info: NodeInfo): Any? {
        val out = event.output
        if (out != null) {
            return if (out is Content) {
                extractContentText(out).takeIf { it.isNotEmpty() }
            } else {
                out
            }
        }
        if (info.messageAsOutput) {
            return extractEventText(event).takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun unwrapRouteValue(route: Route): Any = when (route) {
        is Route.Tag -> route.value
        is Route.Num -> route.value
        is Route.Flag -> route.value
        Route.Default -> Route.DEFAULT_ROUTE_SENTINEL
    }

    private fun isUserTextEvent(event: Event): Boolean {
        if (event.functionCalls().isNotEmpty() || event.functionResponses().isNotEmpty()) {
            return false
        }
        if (event.author.isNotBlank()) {
            return Role.USER.equals(event.author, ignoreCase = true)
        }
        return Role.USER.equals(event.content?.role, ignoreCase = true)
    }

    private fun appendAssistantTurnMessage(builder: ConversationTrajectory.Builder, turnEvents: List<Event>) {
        val turnToolCalls = toToolCalls(turnEvents)
        val turnText = extractFinalResponseText(turnEvents)
        if (turnText.isNotEmpty() || turnToolCalls.isNotEmpty()) {
            builder.assistantMessage(turnText, turnToolCalls)
        }
    }

    private fun extractOutputText(event: Event): String {
        val out = event.output
        if (out != null) {
            return when (out) {
                is Content -> extractContentText(out)
                is String -> out
                else -> serializeResult(out)
            }
        }
        return extractEventText(event)
    }

    private fun hasRootOutputTarget(event: Event): Boolean {
        val targets = event.nodeInfo?.outputFor ?: return false
        return targets.any { it.isNotBlank() && '/' !in it }
    }

    private fun hasFunctionResponsesWithoutOutput(event: Event): Boolean =
        event.functionResponses().isNotEmpty() && event.output == null

    private fun extractFinalResponseText(events: List<Event>): String {
        for (i in events.indices.reversed()) {
            val event = events[i]
            if (event.partial) continue
            if (isUserTextEvent(event) || hasFunctionResponsesWithoutOutput(event)) {
                continue
            }
            if (hasRootOutputTarget(event)) {
                val text = extractOutputText(event)
                if (text.isNotBlank()) {
                    return text
                }
            }
        }
        for (i in events.indices.reversed()) {
            val event = events[i]
            if (event.partial) continue
            if (isUserTextEvent(event) || hasFunctionResponsesWithoutOutput(event)) {
                continue
            }
            if (!event.nodeInfo?.outputFor.isNullOrEmpty()) {
                val text = extractOutputText(event)
                if (text.isNotBlank()) {
                    return text
                }
            }
        }
        for (i in events.indices.reversed()) {
            val event = events[i]
            if (event.partial) continue
            if (isUserTextEvent(event) || hasFunctionResponsesWithoutOutput(event)) {
                continue
            }
            if (event.isFinalResponse) {
                val text = extractEventText(event)
                if (text.isNotBlank()) {
                    return text
                }
            }
        }
        for (i in events.indices.reversed()) {
            val event = events[i]
            if (event.partial) continue
            if (isUserTextEvent(event) || hasFunctionResponsesWithoutOutput(event)) {
                continue
            }
            val text = extractOutputText(event)
            if (text.isNotBlank()) {
                return text
            }
        }
        return ""
    }

    private fun extractEventText(event: Event): String = extractContentText(event.content)

    private fun extractContentText(content: Content?): String {
        val parts: List<Part> = content?.parts ?: return ""
        val sb = StringBuilder()
        for (part in parts) {
            if (part.thought == true) continue
            val text = part.text
            if (!text.isNullOrBlank()) {
                if (sb.isNotEmpty()) sb.append("\n")
                sb.append(text)
            }
        }
        return sb.toString().trim()
    }

    private fun sameExecutionStream(a: Event, b: Event): Boolean {
        val pathA = a.nodeInfo?.path.orEmpty()
        val pathB = b.nodeInfo?.path.orEmpty()
        if (pathA.isNotBlank() || pathB.isNotBlank()) {
            return pathA == pathB
        }
        val branchA = a.branch.orEmpty()
        val branchB = b.branch.orEmpty()
        if (branchA.isNotBlank() || branchB.isNotBlank()) {
            return branchA == branchB
        }
        if (a.author.isNotBlank() || b.author.isNotBlank()) {
            return a.author == b.author
        }
        return true
    }

    private fun extractInput(example: Example, inputKey: String): String {
        var raw = example.inputs()[inputKey]
        if (raw == null && inputKey == INPUT_KEY) {
            raw = example.input()
        }
        require(raw != null) { "Input key '$inputKey' not found in Example inputs: ${example.inputs().keys}" }
        return raw.toString()
    }

    private fun traceToOutputMap(trace: AgentTrace, outputKey: String, toolCallsKey: String): Map<String, Any> {
        val map = LinkedHashMap<String, Any>(trace.toOutputMap())
        if (outputKey != OUTPUT_KEY) {
            val out = map.remove(OUTPUT_KEY)
            if (out != null) map[outputKey] = out
        }
        if (toolCallsKey != TOOL_CALLS_KEY) {
            val tc = map.remove(TOOL_CALLS_KEY)
            if (tc != null) map[toolCallsKey] = tc
        }
        return map.toMap()
    }

    private fun eventsToRagOutputMap(
        events: List<Event>,
        outputKey: String,
        contextKey: String,
        retrievalToolNames: List<String>,
    ): Map<String, Any> {
        val trace = toAgentTrace(events)
        val map = LinkedHashMap<String, Any>(traceToOutputMap(trace, outputKey, TOOL_CALLS_KEY))
        val contexts = extractTexts(events, *retrievalToolNames.toTypedArray())
        map[contextKey] = contexts
        return map.toMap()
    }

    private fun isImplicitRagResponse(toolName: String, response: Map<String, Any?>): Boolean {
        val lowerName = toolName.lowercase()
        if (lowerName.contains("rag") ||
            lowerName.contains("retriev") ||
            lowerName.contains("search") ||
            lowerName.contains("knowledge") ||
            lowerName.contains("doc")
        ) {
            return true
        }
        for (key in listOf("context", "contexts", "documents", "chunks", "results", "passages")) {
            if (response.containsKey(key)) return true
        }
        return false
    }

    private fun extractStringsFromPayload(payload: Any?, includeGenericStrings: Boolean, sink: MutableList<String>) {
        if (payload == null) return
        when (payload) {
            is String -> if (payload.isNotBlank()) sink.add(payload)
            is Collection<*> -> payload.forEach { extractStringsFromPayload(it, true, sink) }
            is Map<*, *> -> {
                var matchedKey = false
                for (key in CONTEXT_MAP_KEYS) {
                    if (payload.containsKey(key)) {
                        matchedKey = true
                        extractStringsFromPayload(payload[key], true, sink)
                    }
                }
                if (!matchedKey && includeGenericStrings && payload.isNotEmpty()) {
                    sink.add(serializeResult(payload))
                }
            }
        }
    }

    internal fun runnerFor(node: Node): Runner = if (node is BaseAgent) {
        InMemoryRunner(agent = node)
    } else {
        InMemoryRunner(app = App(appName = DEFAULT_APP_NAME, rootNode = node))
    }

    private fun collectAgentTools(node: Node, sink: MutableList<BaseTool>, visited: MutableSet<Node>) {
        if (!visited.add(node)) return
        if (node is LlmAgent) {
            sink.addAll(node.tools)
        }
        if (node is BaseAgent) {
            for (sub in node.subAgents) {
                collectAgentTools(sub, sink, visited)
            }
        }
        if (node is Workflow) {
            for (edge in node.edges) {
                collectAgentTools(edge.from, sink, visited)
                collectAgentTools(edge.to, sink, visited)
            }
        }
    }

    internal fun resolveModelId(runner: Runner): String? = resolveModelId(runner.node ?: runner.agent)

    internal fun resolveModelId(node: Node): String? =
        resolveModelId(node, Collections.newSetFromMap(IdentityHashMap()))

    private fun resolveModelId(node: Node, visited: MutableSet<Node>): String? {
        if (!visited.add(node)) return null
        if (node is LlmAgent && node.model.name.isNotBlank()) {
            return node.model.name
        }
        if (node is BaseAgent) {
            for (sub in node.subAgents) {
                resolveModelId(sub, visited)?.let { return it }
            }
        }
        if (node is Workflow) {
            for (edge in node.edges) {
                resolveModelId(edge.from, visited)?.let { return it }
                resolveModelId(edge.to, visited)?.let { return it }
            }
        }
        return null
    }

    @Suppress("UNCHECKED_CAST")
    internal fun nonNullMap(map: Map<String, Any?>?): Map<String, Any> {
        if (map.isNullOrEmpty()) return emptyMap()
        return Collections.unmodifiableMap(LinkedHashMap(map)) as Map<String, Any>
    }

    internal fun isErrorMap(map: Map<String, Any?>?): Boolean {
        if (map.isNullOrEmpty()) return false
        // ADK puts the return value of a @Tool function under this single key.
        val wrapped = if (map.size == 1) asMap(map[BaseTool.RESULT_KEY]) else null
        return hasErrorEntry(wrapped ?: map)
    }

    private fun hasErrorEntry(map: Map<*, *>): Boolean = ERROR_KEYS.any { ToolErrors.isErrorValue(map[it]) } ||
        ToolErrors.isSet(map["isError"]) ||
        ToolErrors.isSet(map["is_error"]) ||
        // Only the value that ADK recommends. Others, such as "failed", can be the status of a payment.
        map["status"]?.toString().equals("error", ignoreCase = true) ||
        map["response_type"] == RETRY_PLUGIN_RESPONSE_TYPE

    /** Reads an object that a Java `@Tool` method returned as a map, like [serializeResult] writes it. */
    private fun asMap(value: Any?): Map<*, *>? = when (value) {
        is Map<*, *> -> value
        null, is CharSequence, is Number, is Boolean, is Iterable<*> -> null
        else -> try {
            MAPPER.convertValue(value, Map::class.java)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Whether ADK added this function call itself to ask the user for something. A model can call
     * `RequestInputTool` with the same name, but only ADK sends an interrupt ID.
     */
    internal fun isRequestToUser(call: FunctionCall): Boolean = when (call.name) {
        FunctionCall.REQUEST_CONFIRMATION_FUNCTION_CALL_NAME, "adk_request_credential" -> true
        RequestInput.FUNCTION_CALL_NAME -> "interruptId" in call.args
        else -> false
    }

    /** Whether the tool asked for an approval or a sign-in, so its response is a placeholder. */
    @OptIn(ExperimentalAuthApi::class)
    internal fun isWaitingForUser(actions: EventActions, callId: String?): Boolean =
        callId != null && (callId in actions.requestedToolConfirmations || callId in actions.requestedAuthConfigs)

    /** Maps each call ID to the positions of the events that have a call or a response with it. */
    private fun eventsById(events: List<Event>): Map<String, List<Int>> {
        val positions = HashMap<String, MutableList<Int>>()
        events.forEachIndexed { i, event ->
            val ids = event.functionCalls().map { it.id } + event.functionResponses().map { it.id }
            ids.filterNotNull().distinct().forEach { positions.getOrPut(it) { ArrayList() }.add(i) }
        }
        return positions
    }

    private fun isPending(callId: String?, callEvent: Event, responseEvent: Event?): Boolean =
        if (responseEvent != null) {
            isWaitingForUser(responseEvent.actions, callId)
        } else {
            callId != null && callId in callEvent.longRunningToolIds
        }

    internal fun serializeResult(value: Any?): String {
        if (value == null) return ""
        if (value is String) return value
        return try {
            MAPPER.writeValueAsString(value)
        } catch (_: JsonProcessingException) {
            value.toString()
        }
    }
}

// ==================== Idiomatic Kotlin Extension Functions ====================

/** Adapts this ADK [Model] into a Dokimos [JudgeLM]. */
@Experimental
fun Model.asJudge(): JudgeLM = AdkSupport.asJudge(this)

/** Adapts this ADK [Runner] into a Dokimos [JudgeLM]. */
@Experimental
fun Runner.asJudge(): JudgeLM = AdkSupport.asJudge(this)

/** Adapts this ADK [Node] (such as a [BaseAgent] or [Workflow]) into a Dokimos [JudgeLM]. */
@Experimental
fun Node.asJudge(): JudgeLM = AdkSupport.asJudge(this)

/** Runs this ADK [Node] on [input] and returns the captured [AgentTrace]. */
@Experimental
fun Node.toAgentTrace(input: String): AgentTrace = AdkSupport.toAgentTrace(this, input)

/** Suspending variant that runs this [Node] on [input] and returns the [AgentTrace]. */
@Experimental
suspend fun Node.runTrace(input: String): AgentTrace = AdkSupport.runnerFor(this).runTrace(input)

/** Runs this ADK [Runner] on [input] and returns the captured [AgentTrace]. */
@Experimental
fun Runner.toAgentTrace(input: String): AgentTrace = AdkSupport.toAgentTrace(this, input)

/** Suspending variant that runs this [Runner] on [input] and returns the [AgentTrace]. */
@Experimental
suspend fun Runner.runTrace(input: String): AgentTrace {
    val start = System.nanoTime()
    val events = AdkSupport.runRunnerSuspend(this, input)
    val latencyMs = maxOf(0L, (System.nanoTime() - start) / 1_000_000L)
    return AdkSupport.buildAgentTrace(events, latencyMs)
}

/** Converts this ADK [Session]'s event history into a Dokimos [AgentTrace]. */
@Experimental
fun Session.toAgentTrace(): AgentTrace = AdkSupport.toAgentTrace(this)

/** Converts this list of ADK [Event]s into a Dokimos [AgentTrace]. */
@Experimental
fun List<Event>.toAgentTrace(): AgentTrace = AdkSupport.toAgentTrace(this)

/** Extracts [ToolDefinition]s from this [Node], its sub-agents, and any [Workflow] edges. */
@Experimental
fun Node.toToolDefinitions(): List<ToolDefinition> = AdkSupport.toToolDefinitions(this)

/** Converts this ADK [BaseTool] into a Dokimos [ToolDefinition]. */
@Experimental
fun BaseTool.toToolDefinition(): ToolDefinition = AdkSupport.toToolDefinition(this)

/** Converts this ADK [FunctionDeclaration] into a Dokimos [ToolDefinition]. */
@Experimental
fun FunctionDeclaration.toToolDefinition(): ToolDefinition = AdkSupport.toToolDefinition(this)

/** Converts this ADK [Schema] into a JSON Schema `Map<String, Any>`. */
@Experimental
fun Schema.toSchemaMap(): Map<String, Any> = AdkSupport.toSchemaMap(this)

/** Converts this ADK [Session] into a Dokimos [ConversationTrajectory]. */
@Experimental
fun Session.toConversationTrajectory(scenario: String = ""): ConversationTrajectory =
    AdkSupport.toConversationTrajectory(this, scenario)

/** Converts this list of ADK [Event]s into a Dokimos [ConversationTrajectory]. */
@Experimental
fun List<Event>.toConversationTrajectory(scenario: String = ""): ConversationTrajectory =
    AdkSupport.toConversationTrajectory(this, scenario)

/** Wraps this ADK [Node] as a stateful Dokimos [ConversationalApplication]. */
@Experimental
fun Node.asConversationalApp(): ConversationalApplication = AdkSupport.asConversationalApp(this)

/** Wraps this ADK [Runner] as a stateful Dokimos [ConversationalApplication]. */
@Experimental
fun Runner.asConversationalApp(): ConversationalApplication = AdkSupport.asConversationalApp(this)
