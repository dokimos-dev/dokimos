package dev.dokimos.examples.adk

import com.google.adk.kt.agents.Instruction
import com.google.adk.kt.agents.LlmAgent
import com.google.adk.kt.apps.App
import com.google.adk.kt.models.Gemini
import com.google.adk.kt.models.LlmRequest
import com.google.adk.kt.models.LlmResponse
import com.google.adk.kt.models.Model
import com.google.adk.kt.runners.InMemoryRunner
import com.google.adk.kt.tools.FunctionTool
import com.google.adk.kt.tools.ToolContext
import com.google.adk.kt.types.Content
import com.google.adk.kt.types.FunctionCall
import com.google.adk.kt.types.FunctionDeclaration
import com.google.adk.kt.types.Part
import com.google.adk.kt.types.Role
import com.google.adk.kt.types.Schema
import com.google.adk.kt.types.Type
import com.google.adk.kt.types.UsageMetadata
import com.google.adk.kt.workflow.Route
import com.google.adk.kt.workflow.Start
import com.google.adk.kt.workflow.node
import com.google.adk.kt.workflow.workflow
import dev.dokimos.adk.kt.AdkSupport
import dev.dokimos.adk.kt.toToolDefinitions
import dev.dokimos.core.EvalTestCase
import dev.dokimos.core.OutputType
import dev.dokimos.core.PriceTable
import dev.dokimos.core.agents.ToolCall
import dev.dokimos.core.evaluators.agents.ToolCallValidityEvaluator
import dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator
import dev.dokimos.kotlin.dsl.experiment
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runnable Kotlin example demonstrating how to evaluate a Google ADK for Kotlin 2.0 `Workflow`
 * with Dokimos:
 * - Conditional routing with `node<In, Out>` and `Route`
 * - Passive trace collection via `AdkSupport.attach(App.builder())`
 * - Inspecting workflow metadata (`visitedNodes`, `routes`, `nodeOutputs`, `output`)
 * - Evaluating a `Workflow` directly inside the Dokimos `experiment { ... }` DSL
 *
 * Uses live `gemini-3.8-flash` when `GOOGLE_API_KEY` or `GEMINI_API_KEY` is set in the
 * environment, and falls back to an offline simulated [Model] otherwise.
 */
object AdkKotlinWorkflowEvaluationExample {

    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val invoiceTool = createInvoiceTool()

        val triageRouter = node<String, String>("triage_router") { ctx, input ->
            val lower = input.lowercase()
            if ("invoice" in lower || "refund" in lower) {
                ctx.routes = listOf(Route.Tag("billing"))
            }
            input
        }

        val billingAgent = buildBillingAgent(invoiceTool)
        val generalAgent = buildGeneralAgent()

        val formatSummary = node<String, Map<String, String>>("format_summary") { _, reply ->
            mapOf("route" to "support", "resolution" to reply)
        }

        val supportWorkflow = workflow("support_triage_workflow_kt") {
            Start.then(triageRouter).route {
                on("billing") then billingAgent
                otherwise(generalAgent)
            }
            billingAgent.then(formatSummary)
            generalAgent.then(formatSummary)
        }

        // ---------------------------------------------------------------------
        // Part 1: Passive workflow observation via AdkSupport.attach(App.builder())
        // ---------------------------------------------------------------------
        val appBuilder = App.builder().appName("support_triage_app_kt").rootNode(supportWorkflow)
        val collector = AdkSupport.attach(appBuilder)
        val runner = InMemoryRunner(app = appBuilder.build())

        val query = "Please check refund status for invoice INV-42."
        runner.runAsync(
            userId = "user-1",
            sessionId = "session-1",
            newMessage = Content.fromText(Role.USER, query),
        ).collect()

        val trace = collector.trace()
        val tools = collector.toolDefinitions()
        val structured = trace.metadataAs("output", object : OutputType<Map<String, String>>() {})

        val testCase = EvalTestCase.builder()
            .input(query)
            .actualOutputs(trace.toOutputMap())
            .expectedOutput("toolCalls", listOf(ToolCall.of("lookup_invoice", mapOf("invoiceId" to "INV-42"))))
            .metadata("tools", tools)
            .build()

        val validity = ToolCallValidityEvaluator.builder().build().evaluate(testCase)
        val correctness = ToolCorrectnessEvaluator.builder().build().evaluate(testCase)

        println("=== Part 1: ADK Kotlin 2.0 Workflow Trace Collector ===")
        println("Visited nodes:       ${trace.metadata()["visitedNodes"]}")
        println("Routes taken:        ${trace.metadata()["routes"]}")
        println("Structured output:   $structured")
        println("Final response:      ${trace.finalResponse()}")
        println("Tool Call Validity:  ${"%.2f".format(validity.score())} (${validity.reason()})")
        println("Tool Correctness:    ${"%.2f".format(correctness.score())} (${correctness.reason()})")

        // ---------------------------------------------------------------------
        // Part 2: Evaluate the Workflow directly in a Dokimos Kotlin DSL Experiment
        // ---------------------------------------------------------------------
        val prices = PriceTable { _, tokensIn, tokensOut ->
            (tokensIn * 0.00015 / 1000.0) + (tokensOut * 0.00060 / 1000.0)
        }
        val expResult = experiment {
            name = "ADK Kotlin 2.0 Support Workflow Evaluation"
            dataset {
                name = "adk-kotlin-workflow-eval"
                example {
                    input = query
                    expected("toolCalls", listOf(ToolCall.of("lookup_invoice", mapOf("invoiceId" to "INV-42"))))
                    metadata("tools", supportWorkflow.toToolDefinitions())
                }
            }
            asyncTask(AdkSupport.asyncAgentTask(supportWorkflow, priceTable = prices))
            evaluators {
                toolCallValidity()
                toolCorrectness()
            }
        }.run()

        println("\n=== Part 2: ADK Kotlin 2.0 Workflow Experiment ===")
        println("Pass rate:           ${"%.0f".format(expResult.passRate() * 100)}%")
    }

    private fun buildBillingAgent(invoiceTool: FunctionTool): LlmAgent = LlmAgent(
        name = "billing_agent",
        model = resolveModel(::simulatedBillingModel),
        instruction = Instruction("Use lookup_invoice to verify invoice status and summarize concisely."),
        tools = listOf(invoiceTool),
    )

    private fun buildGeneralAgent(): LlmAgent = LlmAgent(
        name = "general_agent",
        model = resolveModel(::simulatedGeneralModel),
        instruction = Instruction("Answer general support questions concisely."),
    )

    private fun resolveModel(fallback: () -> Model): Model {
        val apiKey = System.getenv("GOOGLE_API_KEY")?.takeIf { it.isNotBlank() }
            ?: System.getenv("GEMINI_API_KEY")?.takeIf { it.isNotBlank() }
        return if (apiKey != null) Gemini(name = "gemini-3.8-flash", apiKey = apiKey) else fallback()
    }

    private fun createInvoiceTool(): FunctionTool {
        val declaration = FunctionDeclaration(
            name = "lookup_invoice",
            description = "Look up invoice status for a customer",
            parameters = Schema(
                type = Type.OBJECT,
                properties = mapOf("invoiceId" to Schema(type = Type.STRING, description = "Invoice identifier")),
                required = listOf("invoiceId"),
            ),
        )
        return object : FunctionTool(name = "lookup_invoice", description = "Look up invoice status for a customer") {
            override fun declaration(): FunctionDeclaration = declaration

            override suspend fun execute(context: ToolContext, args: Map<String, Any?>): Any =
                mapOf("invoiceId" to args["invoiceId"], "status" to "PAID", "refundable" to true)
        }
    }

    private fun simulatedBillingModel(): Model {
        val calls = AtomicInteger(0)
        return object : Model {
            override val name: String = "gemini-3.8-flash"

            override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> {
                val step = calls.incrementAndGet()
                if (step % 2 == 1) {
                    val call = FunctionCall(
                        id = "inv-call-$step",
                        name = "lookup_invoice",
                        args = mapOf("invoiceId" to "INV-42"),
                    )
                    return flowOf(
                        LlmResponse(
                            content = Content(role = Role.MODEL, parts = listOf(Part(functionCall = call))),
                            usageMetadata = UsageMetadata(promptTokenCount = 35, candidatesTokenCount = 12),
                        ),
                    )
                }
                return flowOf(
                    LlmResponse(
                        content = Content.fromText(Role.MODEL, "Invoice INV-42 is PAID and eligible for refund."),
                        usageMetadata = UsageMetadata(promptTokenCount = 48, candidatesTokenCount = 16),
                    ),
                )
            }
        }
    }

    private fun simulatedGeneralModel(): Model = object : Model {
        override val name: String = "gemini-3.8-flash"

        override fun generateContent(request: LlmRequest, stream: Boolean): Flow<LlmResponse> = flowOf(
            LlmResponse(content = Content.fromText(Role.MODEL, "How can I help with your account today?")),
        )
    }
}
