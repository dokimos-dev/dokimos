package dev.dokimos.koog

import ai.koog.agents.core.agent.AIAgent
import dev.dokimos.core.AsyncTask
import dev.dokimos.core.CallMetrics
import dev.dokimos.core.Example
import dev.dokimos.core.JudgeLM
import dev.dokimos.core.PriceTable
import dev.dokimos.core.TaskResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.future.future
import kotlinx.coroutines.runBlocking
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * Utilities for integrating Dokimos with Koog agents.
 */

/** Default key for the model output in evaluation results. */
const val OUTPUT_KEY: String = "output"

/** Default key for additional context in evaluation results. */
const val CONTEXT_KEY: String = "context"

/** Default key for reading input from dataset examples. */
const val INPUT_KEY: String = "input"

/**
 * Creates a [JudgeLM] from a suspend function that accepts a prompt and returns text.
 *
 * This function wraps any suspend function that processes a string prompt into a Dokimos [JudgeLM] judge.
 * The function is executed in a blocking coroutine context each time the judge is invoked.
 *
 * @param agentCall A suspend function that accepts a string prompt and returns a string response.
 *                  The response must not be blank.
 * @return A [JudgeLM] that can be used as a judge in Dokimos evaluations.
 * @throws IllegalArgumentException if the judge response content is blank.
 *
 */
fun asJudge(agentCall: suspend (String) -> String): JudgeLM = JudgeLM { prompt ->
    val content = runBlocking { agentCall(prompt) }
    require(content.isNotBlank()) { "Judge response content was blank" }
    content
}

/**
 * Creates a [JudgeLM] from a Koog agent factory.
 *
 * This function wraps a Koog [AIAgent] factory (that produces agents accepting and returning [String])
 * into a Dokimos [JudgeLM] judge. Each time the judge is invoked, it creates a fresh agent instance
 * via the provided factory function and runs it with the given prompt.
 *
 * @param agent A factory function that produces an [AIAgent] instance capable of processing
 *              string input and returning string output.
 * @return A [JudgeLM] that can be used as a judge in Dokimos evaluations.
 *
 * @see asJudge for creating a judge from a direct suspend function
 */
fun asJudge(agent: () -> AIAgent<String, String>): JudgeLM = asJudge { input -> agent().runOnce(input) }

/**
 * Adapts a `suspend` agent call into a Dokimos [AsyncTask], so a Koog agent can drive an experiment
 * through [dev.dokimos.core.Experiment.Builder.asyncTask] without [runBlocking] holding a thread per
 * example.
 *
 * Each invocation launches the suspend body on the given [scope] (default [GlobalScope]) using the
 * [Dispatchers.IO] dispatcher, and bridges the coroutine to a [java.util.concurrent.CompletableFuture]
 * via the kotlinx-coroutines `future` builder. A suspend exception surfaces as an exceptionally
 * completed future, which the experiment isolates as a failed item while the run continues.
 *
 * [GlobalScope] is the default (the launched coroutine has no parent lifecycle to inherit); pass your
 * own [scope] to opt into structured concurrency.
 *
 * The suspend body receives the full [Example] and returns a [TaskResult] (use [TaskResult.of] when
 * there are no call metrics).
 *
 * @param scope the coroutine scope used to launch each invocation. Defaults to [GlobalScope].
 * @param agentCall a suspend function that produces a [TaskResult] for an [Example].
 * @return an [AsyncTask] suitable for the non-blocking experiment execution path.
 * @see asTask for adapting a suspend call that returns the model output text directly
 */
@OptIn(DelicateCoroutinesApi::class)
fun asTask(scope: CoroutineScope = GlobalScope, agentCall: suspend (Example) -> TaskResult): AsyncTask =
    AsyncTask { example ->
        scope.future(Dispatchers.IO) { agentCall(example) }
    }

/**
 * Adapts a `suspend` agent call that returns the model output text into a Dokimos [AsyncTask].
 *
 * Convenience overload of [asTask] for the common case: the suspend body receives the example
 * [input][Example.input] string and returns the model response, which is stored under [OUTPUT_KEY]
 * in a metrics-free [TaskResult]. A blank response throws [IllegalArgumentException], surfacing as an
 * exceptionally completed future that the experiment isolates as a failed item.
 *
 * @param scope the coroutine scope used to launch each invocation. Defaults to [GlobalScope].
 * @param agentCall a suspend function that accepts the example input and returns the model response.
 *                  The response must not be blank.
 * @return an [AsyncTask] suitable for the non-blocking experiment execution path.
 * @throws IllegalArgumentException if the agent response content is blank.
 */
@OptIn(DelicateCoroutinesApi::class)
fun asTextTask(scope: CoroutineScope = GlobalScope, agentCall: suspend (String) -> String): AsyncTask =
    asTask(scope) { example ->
        val content = agentCall(example.input())
        require(content.isNotBlank()) { "Agent response content was blank" }
        TaskResult.of(mapOf(OUTPUT_KEY to content))
    }

/**
 * A Koog agent's text output paired with optional token usage, consumed by [measuredTextTask].
 *
 * Koog's simple `AIAgent.run(input): String` path does not surface token usage, and Koog's usage API
 * is still evolving, so this carrier lets you supply the counts you obtain from your own agent setup
 * (a token-usage callback, the prompt executor, etc.). Leave [tokensIn]/[tokensOut] null when you have
 * no counts: latency is still captured automatically and the Cost/Tokens cards simply stay dark.
 * Counts you do supply are taken at face value — an explicit `0` is recorded as zero, not coalesced to
 * null the way the framework-reading adapters (LangChain4j, Spring AI, Embabel) treat an all-zero usage
 * sentinel, since here the caller owns the values.
 *
 * @property text the model output text
 * @property tokensIn prompt tokens, or null if not available
 * @property tokensOut completion tokens, or null if not available
 */
class KoogResponse @JvmOverloads constructor(val text: String, val tokensIn: Int? = null, val tokensOut: Int? = null)

/**
 * Adapts a `suspend` Koog agent call into a measured [AsyncTask] that captures latency automatically
 * and, when a [PriceTable] and model id are supplied, cost, lighting up the run's metrics cards.
 *
 * Counterpart to [asTextTask] (named distinctly, not an overload, to avoid Kotlin overload-resolution
 * ambiguity at existing call sites): the suspend body returns a [KoogResponse] carrying the output text
 * plus any token counts you extracted from your Koog agent. Wall-clock latency is measured around the
 * call; cost is computed via `prices.costUsd(model, tokensIn, tokensOut)` when both `prices` and
 * `model` are non-null. Missing token counts leave those fields null (only the Latency card lights);
 * a null `prices` or model leaves cost null. Never throws on missing metrics.
 *
 * @param scope the coroutine scope used to launch each invocation. Defaults to [GlobalScope].
 * @param model the model id used as the [PriceTable] lookup key, or null to skip pricing.
 * @param prices the price lookup, or null to capture tokens and latency only.
 * @param agentCall a suspend function that accepts the example input and returns a [KoogResponse].
 * @return an [AsyncTask] suitable for the non-blocking experiment execution path.
 */
@OptIn(DelicateCoroutinesApi::class)
fun measuredTextTask(
    scope: CoroutineScope = GlobalScope,
    model: String? = null,
    prices: PriceTable? = null,
    agentCall: suspend (String) -> KoogResponse,
): AsyncTask = asTask(scope) { example ->
    val start = System.nanoTime()
    val response = agentCall(example.input())
    val latencyMs = (System.nanoTime() - start) / 1_000_000L
    val cost = if (prices != null &&
        model != null
    ) {
        prices.costUsd(model, response.tokensIn, response.tokensOut)
    } else {
        null
    }
    TaskResult(
        mapOf(OUTPUT_KEY to response.text),
        CallMetrics(response.tokensIn, response.tokensOut, cost, latencyMs),
    )
}

/**
 * Executes the `run` method of the `AIAgent` in a blocking coroutine context.
 *
 * @param input The input of type `I` to be processed by the agent.
 * @param context The coroutine context to execute this method in. Default is `Dispatchers.Default`.
 * @return The output of type `O` produced by the agent after processing the input.
 */
fun <I, O> AIAgent<I, O>.runBlocking(input: I, context: CoroutineContext = Dispatchers.Default): O =
    runBlocking(context) {
        runOnce(input)
    }

/**
 * Calls the suspending `AIAgent.run` by reflection. Koog 0.7 turned `AIAgent` from an interface into a class
 * and added a session ID to `run`, so a compiled call works only with the Koog version it was built with.
 */
private suspend fun <I, O> AIAgent<I, O>.runOnce(input: I): O = suspendCoroutineUninterceptedOrReturn { continuation ->
    try {
        if (AGENT_RUN.parameterCount == 2) {
            AGENT_RUN.invoke(this, input, continuation)
        } else {
            AGENT_RUN.invoke(this, input, null, continuation)
        }
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }
}

/** Lazy, so that the functions that take no agent do not need Koog's `AIAgent` class. */
private val AGENT_RUN: Method by lazy {
    AIAgent::class.java.methods.first {
        it.name == "run" && !Modifier.isStatic(it.modifiers) && it.parameterTypes.last() == Continuation::class.java
    }
}
