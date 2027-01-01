package dev.dokimos.kotlin.dsl.evaluators

import dev.dokimos.core.EvalResult
import dev.dokimos.core.EvalTestCase
import dev.dokimos.core.EvalTestCaseParam
import dev.dokimos.core.Evaluator
import dev.dokimos.core.JudgeLM
import dev.dokimos.core.MatchingStrategy
import dev.dokimos.core.agents.ToolCall
import dev.dokimos.core.agents.ToolDefinition
import dev.dokimos.core.evaluators.StructuralMatchMode
import dev.dokimos.core.evaluators.agents.ArgMatchMode
import dev.dokimos.core.evaluators.agents.ArgumentMatcher
import dev.dokimos.core.evaluators.agents.ToolCorrectnessEvaluator
import dev.dokimos.core.evaluators.agents.ToolTrajectoryEvaluator
import dev.dokimos.kotlin.core.EvalTestCase
import dev.dokimos.kotlin.dsl.contextualRelevance
import dev.dokimos.kotlin.dsl.evaluators
import dev.dokimos.kotlin.dsl.exactMatch
import dev.dokimos.kotlin.dsl.faithfulness
import dev.dokimos.kotlin.dsl.hallucination
import dev.dokimos.kotlin.dsl.length
import dev.dokimos.kotlin.dsl.llmJudge
import dev.dokimos.kotlin.dsl.numericMatch
import dev.dokimos.kotlin.dsl.planAdherence
import dev.dokimos.kotlin.dsl.planQuality
import dev.dokimos.kotlin.dsl.precision
import dev.dokimos.kotlin.dsl.recall
import dev.dokimos.kotlin.dsl.structuralMatch
import dev.dokimos.kotlin.dsl.toolCallValidity
import dev.dokimos.kotlin.dsl.toolCorrectness
import dev.dokimos.kotlin.dsl.toolDescriptionReliability
import dev.dokimos.kotlin.dsl.toolEfficiency
import dev.dokimos.kotlin.dsl.toolError
import dev.dokimos.kotlin.dsl.toolNameReliability
import dev.dokimos.kotlin.dsl.toolTrajectory
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class EvaluatorDslTest {

    @Test
    fun `llm judge DSL wires judge and params`() {
        val judge = JudgeLM { _ -> """{"score":0.8,"reason":"fine"}""" }

        val evaluator = llmJudge(judge) {
            name = "Quality"
            criteria = "Check quality"
            params(EvalTestCaseParam.INPUT, EvalTestCaseParam.ACTUAL_OUTPUT)
            threshold = 0.7
            scoreRange(min = 0.0, max = 1.0)
        }

        val testCase = EvalTestCase(input = "q", actualOutput = "a", outputContext = emptyList())
        val result = evaluator.evaluate(testCase)

        assertThat(result.name()).isEqualTo("Quality")
        assertThat(result.score()).isEqualTo(0.8)
        assertThat(result.success()).isTrue()
        assertThat(result.reason()).contains("fine")
    }

    @Test
    fun `exact match DSL passes ignoreCase and trimWhitespace on`() {
        fun score(actual: String, expected: String, block: ExactMatchEvaluatorDsl.() -> Unit = {}) =
            exactMatch(block).evaluate(EvalTestCase.of("q", actual, expected)).score()

        assertThat(score("  Hello  ", "hello")).isEqualTo(0.0)
        assertThat(score("Hello", "hello") { ignoreCase = true }).isEqualTo(1.0)
        assertThat(score("  hello  ", "hello") { trimWhitespace = true }).isEqualTo(1.0)
        assertThat(
            score("  Hello  ", "hello") {
                ignoreCase = true
                trimWhitespace = true
            },
        ).isEqualTo(1.0)
    }

    @Test
    fun `length DSL wires bounds and validates required maximumOutputLength`() {
        val evaluator = length {
            name = "Summary Length"
            minimumOutputLength = 3
            maximumOutputLength = 5
        }

        assertThat(evaluator.name()).isEqualTo("Summary Length")
        assertThat(evaluator.evaluate(EvalTestCase.of("q", "ab", "")).score()).isEqualTo(0.0)
        assertThat(evaluator.evaluate(EvalTestCase.of("q", "abc", "")).score()).isEqualTo(1.0)
        assertThat(evaluator.evaluate(EvalTestCase.of("q", "abcdef", "")).score()).isEqualTo(0.0)

        val list = evaluators {
            length {
                name = "Concise"
                maximumOutputLength = 100
            }
        }
        assertThat(list.map { it.name() }).containsExactly("Concise")

        assertThatThrownBy {
            length { name = "Missing Max" }
        }.isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("maximumOutputLength")
    }

    @Test
    fun `numeric match DSL passes both tolerances on`() {
        fun score(actual: String, expected: String, block: NumericMatchEvaluatorDsl.() -> Unit) =
            numericMatch(block).evaluate(EvalTestCase.of("q", actual, expected)).score()

        assertThat(score("9.99", "10") { }).isEqualTo(0.0)
        assertThat(score("9.99", "10") { absoluteTolerance = 0.05 }).isEqualTo(1.0)
        assertThat(score("99.5", "100") { relativeTolerance = 0.01 }).isEqualTo(1.0)

        val evaluators = evaluators { numericMatch { name = "Price" } }
        assertThat(evaluators.map { it.name() }).containsExactly("Price")
    }

    @Test
    fun `llm judge DSL normalizes a custom score range`() {
        fun evaluate(score: Int): EvalResult {
            val evaluator = llmJudge(JudgeLM { _ -> """{"score":$score,"reason":"fine"}""" }) {
                name = "Quality"
                criteria = "Check quality"
                params(EvalTestCaseParam.INPUT, EvalTestCaseParam.ACTUAL_OUTPUT)
                threshold = 0.8
                scoreRange(min = 1.0, max = 5.0)
            }
            return evaluator.evaluate(EvalTestCase(input = "q", actualOutput = "a", outputContext = emptyList()))
        }

        val four = evaluate(4)
        assertThat(four.score()).isEqualTo(0.75)
        assertThat(four.success()).isFalse()

        val five = evaluate(5)
        assertThat(five.score()).isEqualTo(1.0)
        assertThat(five.success()).isTrue()
    }

    @Test
    fun `llm judge DSL rejects a threshold on the custom score range`() {
        val judge = JudgeLM { _ -> """{"score":4,"reason":"fine"}""" }

        assertThatThrownBy {
            llmJudge(judge) {
                name = "Quality"
                criteria = "Check quality"
                params(EvalTestCaseParam.INPUT, EvalTestCaseParam.ACTUAL_OUTPUT)
                threshold = 3.5
                scoreRange(min = 1.0, max = 5.0)
            }
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("threshold")
    }

    @Test
    fun `hallucination DSL evaluates`() {
        val judge = JudgeLM { _ -> """[{"verdict":"yes","reason":"supported"}]""" }

        val evaluator = hallucination(judge) {
            contextKey = "ctx"
            threshold = 0.5
        }

        val testCase = EvalTestCase(
            input = "question",
            actualOutputs = mapOf("output" to "answer", "ctx" to "context text"),
        )

        val result = evaluator.evaluate(testCase)

        assertThat(result.success()).isTrue()
        assertThat(result.name()).isEqualTo("Hallucination")
    }

    @Test
    fun `faithfulness DSL wires judge and params`() {
        val judge = JudgeLM { prompt ->
            when {
                prompt.contains("Extract the factual truths") -> "[\"Fact A\", \"Fact B\"]"
                prompt.contains("break it down into individual claims", ignoreCase = true) -> "[\"Fact A\"]"
                prompt.contains(
                    "Compare each CLAIM",
                    ignoreCase = true,
                ) -> """[{"verdict":"Yes","reasoning":"Matches"}]"""
                prompt.contains("Summarize the faithfulness", ignoreCase = true) -> "All claims supported."
                else -> "{}"
            }
        }

        val evaluator = faithfulness(judge) {
            contextKey = "ctx"
            params(EvalTestCaseParam.INPUT, EvalTestCaseParam.ACTUAL_OUTPUT)
        }

        val testCase = EvalTestCase(
            input = "question",
            actualOutputs = mapOf("output" to "answer", "ctx" to "context content"),
        )

        val result = evaluator.evaluate(testCase)

        assertThat(result.score()).isEqualTo(1.0)
        assertThat(result.success()).isTrue()
        assertThat(result.reason()).contains("All claims")
    }

    @Test
    fun `contextual relevance DSL handles contexts and strict mode flag`() {
        val judge = JudgeLM { prompt ->
            when {
                prompt.contains("first chunk", ignoreCase = true) -> """{"score":0.9,"reason":"high"}"""
                prompt.contains("second chunk", ignoreCase = true) -> """{"score":0.1,"reason":"low"}"""
                prompt.contains("Summarize the contextual relevance", ignoreCase = true) -> "Summary text"
                else -> """{"score":0.5,"reason":"default"}"""
            }
        }

        val evaluator = contextualRelevance(judge) {
            retrievalContextKey = "chunks"
            strictMode = false
        }

        val testCase = EvalTestCase(
            input = "query",
            actualOutputs = mapOf("chunks" to listOf("first chunk", "second chunk")),
        )

        val result = evaluator.evaluate(testCase)

        assertThat(result.score()).isEqualTo(0.5)
        assertThat(result.success()).isTrue()
        assertThat(result.reason()).contains("Summary")
    }

    @Test
    fun `recall DSL evaluate with matching strategy`() {
        val recallEvaluator = recall {
            retrievedKey = "retr"
            expectedKey = "rel"
            matchingStrategy = MatchingStrategy.caseInsensitive()
        }

        val testCase = EvalTestCase(
            input = "query",
            actualOutputs = mapOf("retr" to listOf("DocA", "DocB")),
            expectedOutputs = mapOf("rel" to listOf("doca", "docC")),
        )

        val recallResult = recallEvaluator.evaluate(testCase)

        assertThat(recallResult.score()).isEqualTo(0.5)
        assertThat(recallResult.success()).isTrue()
    }

    @Test
    fun `precision DSL evaluate with matching strategy`() {
        val precisionEvaluator = precision {
            retrievedKey = "retr"
            expectedKey = "rel"
            matchingStrategy = MatchingStrategy.caseInsensitive()
        }

        val testCase = EvalTestCase(
            input = "query",
            actualOutputs = mapOf("retr" to listOf("DocA", "DocB")),
            expectedOutputs = mapOf("rel" to listOf("doca", "docC")),
        )

        val precisionResult = precisionEvaluator.evaluate(testCase)

        assertThat(precisionResult.score()).isEqualTo(0.5)
        assertThat(precisionResult.success()).isTrue()
    }

    @Test
    fun `evaluators DSL builds every evaluator method`() {
        val judge = JudgeLM { "{}" }

        val customEvaluator = object : Evaluator {
            override fun evaluate(testCase: EvalTestCase): EvalResult = EvalResult.builder()
                .name(name())
                .score(1.0)
                .reason("custom")
                .build()

            override fun name(): String = "Custom Eval"

            override fun threshold(): Double = 0.0
        }

        val evaluators = evaluators {
            exactMatch {
                name = "Exact"
                threshold = 0.9
            }
            regex {
                name = "Regex"
                pattern = "foo"
                ignoreCase = true
                threshold = 0.1
            }
            llmJudge(judge) {
                name = "LLM"
                criteria = "crit"
                threshold = 0.2
            }
            hallucination(judge) {
                name = "Halluc"
                contextKey = "ctx"
                threshold = 0.3
            }
            faithfulness(judge) {
                name = "Faith"
                contextKey = "ctx"
                threshold = 0.4
            }
            contextualRelevance(judge) {
                name = "Context"
                retrievalContextKey = "ctxList"
                strictMode = false
                threshold = 0.5
            }
            precision {
                name = "Precision"
                retrievedKey = "retr"
                expectedKey = "rel"
                threshold = 0.6
            }
            recall {
                name = "Recall"
                retrievedKey = "retr"
                expectedKey = "rel"
                threshold = 0.7
            }
            toolCallValidity {
                name = "Validity"
                threshold = 1.0
            }
            toolCorrectness {
                name = "Correctness"
                matchMode = ToolCorrectnessEvaluator.MatchMode.NAMES_ONLY
                threshold = 1.0
            }
            taskCompletion(judge) {
                name = "Completion"
                threshold = 0.5
            }
            toolArgumentHallucination(judge) {
                name = "ArgHalluc"
                threshold = 0.8
            }
            toolNameReliability {
                name = "NameReliab"
                threshold = 0.8
            }
            toolDescriptionReliability {
                name = "DescReliab"
                threshold = 0.8
            }
            planQuality {
                name = "PlanQual"
                threshold = 0.5
            }
            planAdherence {
                name = "PlanAdher"
                threshold = 0.5
            }
            evaluator(customEvaluator)
        }

        assertThat(evaluators).hasSize(17)
        assertThat(evaluators.map { it.name() }).containsExactly(
            "Exact",
            "Regex",
            "LLM",
            "Halluc",
            "Faith",
            "Context",
            "Precision",
            "Recall",
            "Validity",
            "Correctness",
            "Completion",
            "ArgHalluc",
            "NameReliab",
            "DescReliab",
            "PlanQual",
            "PlanAdher",
            "Custom Eval",
        )
    }

    @Test
    fun `toolCallValidity standalone DSL evaluates correctly`() {
        val tool = ToolDefinition.of(
            "search_flights",
            "Search flights",
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "origin" to mapOf("type" to "string"),
                    "destination" to mapOf("type" to "string"),
                ),
                "required" to listOf("origin", "destination"),
            ),
        )

        val evaluator = toolCallValidity {
            threshold = 1.0
        }

        val testCase = EvalTestCase.builder()
            .actualOutput(
                "toolCalls",
                listOf(
                    ToolCall.of(
                        "search_flights",
                        mapOf(
                            "origin" to "NYC",
                            "destination" to "LAX",
                        ),
                    ),
                ),
            )
            .metadata("tools", listOf(tool))
            .build()

        val result = evaluator.evaluate(testCase)

        assertThat(result.score()).isEqualTo(1.0)
        assertThat(result.success()).isTrue()
    }

    @Test
    fun `toolCorrectness standalone DSL evaluates correctly`() {
        val evaluator = toolCorrectness {
            matchMode = ToolCorrectnessEvaluator.MatchMode.NAMES_ONLY
            threshold = 1.0
        }

        val testCase = EvalTestCase.builder()
            .actualOutput("toolCalls", listOf(ToolCall.of("search", mapOf<String, Any>())))
            .expectedOutput("toolCalls", listOf(ToolCall.of("search", mapOf<String, Any>())))
            .build()

        val result = evaluator.evaluate(testCase)

        assertThat(result.score()).isEqualTo(1.0)
        assertThat(result.success()).isTrue()
    }

    @Test
    fun `toolCorrectness standalone DSL evaluates with argument matcher`() {
        val evaluator = toolCorrectness {
            matchMode = ToolCorrectnessEvaluator.MatchMode.NAMES_AND_ARGS
            argumentMatcher = ArgumentMatcher.of(ArgMatchMode.SUBSET)
            threshold = 1.0
        }

        val testCase = EvalTestCase.builder()
            .actualOutput("toolCalls", listOf(ToolCall.of("book", mapOf("id" to "X", "seat" to "A1"))))
            .expectedOutput("toolCalls", listOf(ToolCall.of("book", mapOf("id" to "X"))))
            .build()

        val result = evaluator.evaluate(testCase)

        assertThat(result.score()).isEqualTo(1.0)
        assertThat(result.success()).isTrue()

        val strict = toolCorrectness { matchMode = ToolCorrectnessEvaluator.MatchMode.NAMES_AND_ARGS }
        assertThat(strict.evaluate(testCase).success()).isFalse()
    }

    @Test
    fun `toolNameReliability standalone DSL evaluates correctly`() {
        val tool = ToolDefinition.of(
            "search_flights",
            "Search for available flights",
            mapOf(
                "type" to "object",
                "properties" to mapOf("origin" to mapOf("type" to "string")),
            ),
        )

        val evaluator = toolNameReliability {
            threshold = 0.5
        }

        val testCase = EvalTestCase.builder()
            .metadata("tools", listOf(tool))
            .build()

        val result = evaluator.evaluate(testCase)

        assertThat(result.score()).isGreaterThan(0.0)
        assertThat(result.success()).isTrue()
    }

    @Test
    fun `toolDescriptionReliability standalone DSL evaluates correctly`() {
        val tool = ToolDefinition.of(
            "search_flights",
            "Search for available flights between airports",
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "origin" to mapOf("type" to "string", "description" to "Origin airport code"),
                ),
                "required" to listOf("origin"),
            ),
        )

        val evaluator = toolDescriptionReliability {
            threshold = 0.5
        }

        val testCase = EvalTestCase.builder()
            .metadata("tools", listOf(tool))
            .build()

        val result = evaluator.evaluate(testCase)

        assertThat(result.score()).isGreaterThan(0.0)
        assertThat(result.success()).isTrue()
    }

    @Test
    fun `toolTrajectory standalone DSL evaluates with match mode and per-tool matcher`() {
        val evaluator = toolTrajectory {
            matchMode = ToolTrajectoryEvaluator.MatchMode.ANY_ORDER
            argumentMatcher = ArgumentMatcher.tolerant()
            argumentMatcher("book", ArgumentMatcher.of(ArgMatchMode.SUBSET))
        }

        val testCase = EvalTestCase.builder()
            .actualOutput("toolCalls", listOf(ToolCall.of("book", mapOf("id" to "X", "seat" to "A1"))))
            .expectedOutput("toolCalls", listOf(ToolCall.of("book", mapOf("id" to "X"))))
            .build()

        val result = evaluator.evaluate(testCase)

        assertThat(result.score()).isEqualTo(1.0)
        assertThat(result.success()).isTrue()
    }

    @Test
    fun `toolError standalone DSL detects failed results`() {
        val evaluator = toolError {
            errorDetector = { it.contains("HTTP 500") }
        }

        val testCase = EvalTestCase.builder()
            .actualOutput(
                "toolCalls",
                listOf(
                    ToolCall.builder().name("ok").result("done").build(),
                    ToolCall.builder().name("bad").result("HTTP 500 internal").build(),
                ),
            )
            .build()

        val result = evaluator.evaluate(testCase)

        assertThat(result.score()).isEqualTo(0.5)
        assertThat(result.success()).isFalse()
    }

    @Test
    fun `toolEfficiency standalone DSL flags redundant calls`() {
        val evaluator = toolEfficiency { }

        val testCase = EvalTestCase.builder()
            .actualOutput(
                "toolCalls",
                listOf(
                    ToolCall.of("search", mapOf("q" to "x")),
                    ToolCall.of("search", mapOf("q" to "x")),
                ),
            )
            .build()

        val result = evaluator.evaluate(testCase)

        assertThat(result.score()).isEqualTo(0.5)
    }

    @Test
    fun `planQuality standalone DSL wires judge and reasoning steps key`() {
        val coherentJudge = JudgeLM { _ -> """{"quality": true}""" }

        val evaluator = planQuality {
            reasoningStepsKey = "plan"
            judge = coherentJudge
        }

        val testCase = EvalTestCase.builder()
            .input("Book a flight")
            .actualOutput("plan", listOf("Search flights", "Book the cheapest"))
            .build()

        val result = evaluator.evaluate(testCase)

        assertThat(result.score()).isEqualTo(1.0)
        assertThat(result.success()).isTrue()
    }

    @Test
    fun `planAdherence standalone DSL wires judge and keys`() {
        val followedJudge = JudgeLM { _ -> """{"plan_followed": true}""" }

        val evaluator = planAdherence {
            reasoningStepsKey = "plan"
            toolCallsKey = "calls"
            judge = followedJudge
        }

        val testCase = EvalTestCase.builder()
            .actualOutput("plan", listOf("Search flights", "Book the flight"))
            .actualOutput("calls", listOf(ToolCall.of("search_flights", mapOf("to" to "Paris"))))
            .build()

        val result = evaluator.evaluate(testCase)

        assertThat(result.score()).isEqualTo(1.0)
        assertThat(result.success()).isTrue()
    }

    @Test
    fun `structuralMatch DSL compares JSON structures`() {
        val strict = structuralMatch {
            outputKey = "payload"
            mode = StructuralMatchMode.STRICT
        }
        val lenient = structuralMatch {
            outputKey = "payload"
            mode = StructuralMatchMode.LENIENT
        }

        val testCase = EvalTestCase.builder()
            .actualOutput("payload", """{"name":"Lagavulin","age":16,"region":"Islay"}""")
            .expectedOutput("payload", """{"name":"Lagavulin","age":16.0}""")
            .build()

        // LENIENT ignores the extra "region" field; STRICT penalizes it
        assertThat(lenient.evaluate(testCase).score()).isEqualTo(1.0)
        assertThat(strict.evaluate(testCase).score()).isLessThan(1.0)
    }

    @Test
    fun `structuralMatch DSL supports binary scoring inside evaluators block`() {
        val built = evaluators {
            structuralMatch {
                name = "Contract"
                binary = true
            }
        }

        val testCase = EvalTestCase.builder()
            .actualOutput("output", """{"a":1,"b":2}""")
            .expectedOutput("output", """{"a":1,"b":3}""")
            .build()

        val result = built.single().evaluate(testCase)

        assertThat(result.name()).isEqualTo("Contract")
        assertThat(result.score()).isEqualTo(0.0)
    }
}
