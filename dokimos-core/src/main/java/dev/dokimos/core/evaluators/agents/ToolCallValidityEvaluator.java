package dev.dokimos.core.evaluators.agents;

import dev.dokimos.core.BaseEvaluator;
import dev.dokimos.core.EvalResult;
import dev.dokimos.core.EvalTestCase;
import dev.dokimos.core.EvalTestCaseParam;
import dev.dokimos.core.agents.ToolCall;
import dev.dokimos.core.agents.ToolDefinition;
import dev.dokimos.core.evaluators.EvaluationException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;

/**
 * Validates that tool calls are syntactically correct per their JSON schema definitions.
 * <p>
 * This is a glass-box evaluator for tool proficiency that checks:
 * <ul>
 *   <li>Tool name exists in available tools</li>
 *   <li>All required parameters are present</li>
 *   <li>No unexpected parameters (if strict mode or {@code additionalProperties: false})</li>
 *   <li>Parameter types match schema types, also a list of types such as {@code ["string", "null"]}</li>
 *   <li>Enum values match if specified</li>
 * </ul>
 * A parameter schema can point to another part of the tool's schema with {@code $ref}, such as
 * {@code #/$defs/Unit}. An optional value can be written as {@code anyOf} with one other schema and
 * the type {@code null}.
 * No LLM is required for this evaluator.
 */
public class ToolCallValidityEvaluator extends BaseEvaluator {

    private static final int MAX_INVALID_CALLS_IN_REASON = 5;

    private final String toolCallsKey;
    private final String toolsKey;
    private final boolean strictMode;

    private ToolCallValidityEvaluator(Builder builder) {
        super(builder.name, builder.threshold, builder.evaluationParams);
        this.toolCallsKey = builder.toolCallsKey;
        this.toolsKey = builder.toolsKey;
        this.strictMode = builder.strictMode;
    }

    /**
     * Creates a new builder for constructing the evaluator.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    @Override
    @SuppressWarnings("unchecked")
    protected EvalResult runEvaluation(EvalTestCase testCase) {
        Object rawToolCalls = testCase.actualOutputs().get(toolCallsKey);
        if (rawToolCalls == null) {
            throw new EvaluationException(
                    "ToolCallValidityEvaluator requires '%s' in actualOutputs".formatted(toolCallsKey));
        }

        Object rawTools = testCase.metadata().get(toolsKey);
        if (rawTools == null) {
            throw new EvaluationException("ToolCallValidityEvaluator requires '%s' in metadata".formatted(toolsKey));
        }

        List<ToolCall> toolCalls = AgentEvalCasts.toolCalls(rawToolCalls, toolCallsKey);
        List<ToolDefinition> tools = AgentEvalCasts.toolDefinitions(rawTools, toolsKey);

        if (toolCalls.isEmpty()) {
            return EvalResult.builder()
                    .name(name)
                    .score(1.0)
                    .threshold(threshold)
                    .reason("No tool calls to validate.")
                    .metadata(Map.of("validationResults", List.of()))
                    .build();
        }

        Map<String, ToolDefinition> toolMap = new HashMap<>();
        for (ToolDefinition tool : tools) {
            toolMap.put(tool.name(), tool);
        }

        List<Map<String, Object>> validationResults = new ArrayList<>();
        List<String> invalidCallReasons = new ArrayList<>();
        int validCount = 0;

        for (ToolCall call : toolCalls) {
            List<String> errors = validateToolCall(call, toolMap);
            boolean valid = errors.isEmpty();
            if (valid) {
                validCount++;
            } else if (invalidCallReasons.size() < MAX_INVALID_CALLS_IN_REASON) {
                invalidCallReasons.add(ToolCallTexts.validationError(call.name(), errors));
            }

            validationResults.add(Map.of(
                    "toolName", call.name(),
                    "valid", valid,
                    "errors", errors));
        }

        double score = (double) validCount / toolCalls.size();
        String reason = String.format("%d/%d tool calls are valid.", validCount, toolCalls.size());
        if (!invalidCallReasons.isEmpty()) {
            reason += " " + String.join("; ", invalidCallReasons);
            int omitted = toolCalls.size() - validCount - invalidCallReasons.size();
            if (omitted > 0) {
                reason += "; and " + omitted + " more";
            }
        }

        return EvalResult.builder()
                .name(name)
                .score(score)
                .threshold(threshold)
                .reason(reason)
                .metadata(Map.of("validationResults", validationResults))
                .build();
    }

    private List<String> validateToolCall(ToolCall call, Map<String, ToolDefinition> toolMap) {
        List<String> errors = new ArrayList<>();

        ToolDefinition def = toolMap.get(call.name());
        if (def == null) {
            errors.add("Unknown tool: '%s'".formatted(call.name()));
            return errors;
        }

        // Check required parameters
        for (String required : def.requiredParameters()) {
            if (!call.arguments().containsKey(required)) {
                errors.add("Missing required parameter: '%s'".formatted(required));
            }
        }

        // Check for unexpected parameters
        Set<String> definedParams = def.parameterNames();
        if (!definedParams.isEmpty()) {
            boolean disallowAdditional = strictMode || isAdditionalPropertiesFalse(def);
            if (disallowAdditional) {
                for (String argName : call.arguments().keySet()) {
                    if (!definedParams.contains(argName)) {
                        errors.add("Unexpected parameter: '%s'".formatted(argName));
                    }
                }
            }
        }

        // Check parameter types
        for (Map.Entry<String, Object> arg : call.arguments().entrySet()) {
            Map<String, Object> paramSchema = resolveRef(def.parameterSchema(arg.getKey()), def.inputSchema());
            Map<String, Object> optional = nonNullSchema(paramSchema);
            if (optional != null) {
                if (arg.getValue() == null) continue;
                paramSchema = resolveRef(optional, def.inputSchema());
            }
            if (!paramSchema.isEmpty()) {
                validateType(arg.getKey(), arg.getValue(), paramSchema, errors);
                validateEnum(arg.getKey(), arg.getValue(), paramSchema, errors);
            }
        }

        return errors;
    }

    private boolean isAdditionalPropertiesFalse(ToolDefinition def) {
        Object additional = def.inputSchema().get("additionalProperties");
        return Boolean.FALSE.equals(additional);
    }

    private void validateType(String paramName, Object value, Map<String, Object> schema, List<String> errors) {
        Object schemaType = schema.get("type");
        if (schemaType == null) return;
        // OpenAPI writes an optional value as "nullable": true.
        if (value == null && Boolean.TRUE.equals(schema.get("nullable"))) return;
        // JSON Schema also allows a list of types, such as ["string", "null"] for an optional parameter.
        List<String> types = schemaType instanceof Collection<?> list
                ? list.stream().map(String::valueOf).toList()
                : List.of(schemaType.toString());
        if (types.isEmpty() || types.stream().anyMatch(type -> matchesType(value, type))) return;

        String expected = String.join(" or ", types);
        if (value == null) {
            errors.add("Parameter '%s' expected type '%s' but got null".formatted(paramName, expected));
        } else {
            errors.add("Parameter '%s' expected type '%s' but got '%s'"
                    .formatted(paramName, expected, value.getClass().getSimpleName()));
        }
    }

    private boolean matchesType(Object value, String type) {
        return switch (type) {
            case "null" -> value == null;
            case "string" -> value instanceof String;
            case "number" -> value instanceof Number;
            case "integer" -> value instanceof Number n && isWholeNumber(n);
            case "boolean" -> value instanceof Boolean;
            case "array" -> value instanceof List;
            case "object" -> value instanceof Map;
            default -> value != null;
        };
    }

    /**
     * Returns X for a schema such as {@code {"anyOf": [X, {"type": "null"}]}}, or null for any other
     * schema.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> nonNullSchema(Map<String, Object> schema) {
        if (schema.containsKey("type")
                || schema.containsKey("enum")
                || !(schema.get("anyOf") instanceof List<?> branches)
                || branches.size() != 2) {
            return null;
        }
        for (int i = 0; i < 2; i++) {
            if (isNullType(branches.get(i)) && branches.get(1 - i) instanceof Map<?, ?> other && !isNullType(other)) {
                return (Map<String, Object>) other;
            }
        }
        return null;
    }

    private boolean isNullType(Object schema) {
        return schema instanceof Map<?, ?> map && "null".equals(map.get("type"));
    }

    /**
     * Follows {@code $ref} pointers that start with {@code #/}. A pointer that cannot be followed is
     * ignored. Keys next to {@code $ref} are kept.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> resolveRef(Map<String, Object> schema, Map<String, Object> root) {
        Map<String, Object> resolved = schema;
        Set<String> seen = new HashSet<>();
        while (resolved.get("$ref") instanceof String ref && ref.startsWith("#/") && seen.add(ref)) {
            Object target = root;
            for (String token : ref.substring(2).split("/", -1)) {
                String key = token.replace("~1", "/").replace("~0", "~");
                target = target instanceof Map<?, ?> map ? map.get(key) : null;
            }
            if (!(target instanceof Map<?, ?> targetSchema)) break;
            Map<String, Object> merged = new HashMap<>((Map<String, Object>) targetSchema);
            for (Map.Entry<String, Object> entry : resolved.entrySet()) {
                if (!"$ref".equals(entry.getKey())) merged.put(entry.getKey(), entry.getValue());
            }
            resolved = merged;
        }
        return resolved;
    }

    private void validateEnum(String paramName, Object value, Map<String, Object> schema, List<String> errors) {
        Object enumValues = schema.get("enum");
        if (enumValues instanceof List<?> allowed) {
            if (!enumContains(allowed, value)) {
                errors.add(
                        "Parameter '%s' value '%s' is not in allowed values: %s".formatted(paramName, value, allowed));
            }
        }
    }

    /**
     * Returns whether a {@link Number} represents a whole value. JSON tool arguments
     * commonly deserialize integral values as {@link Double}, so a fractional-free
     * Double/Float/BigDecimal is accepted as an integer while genuine non-integers
     * (e.g. {@code 1.5}) are rejected.
     */
    private boolean isWholeNumber(Number n) {
        if (n instanceof Integer
                || n instanceof Long
                || n instanceof Short
                || n instanceof Byte
                || n instanceof BigInteger) {
            return true;
        }
        if (n instanceof BigDecimal decimal) {
            if (decimal.scale() <= 0 || decimal.signum() == 0) {
                return true;
            }
            // Below 1 there is no whole number. The methods of BigDecimal that remove trailing zeros take seconds
            // for many digits.
            return decimal.precision() > decimal.scale()
                    && decimal.unscaledValue()
                                    .remainder(BigInteger.TEN.pow(decimal.scale()))
                                    .signum()
                            == 0;
        }
        double d = n.doubleValue();
        return !Double.isNaN(d) && !Double.isInfinite(d) && d == Math.rint(d);
    }

    /**
     * Returns whether {@code value} is in {@code allowed}, comparing numbers by numeric
     * value so a {@code Double} {@code 1.0} matches an {@code Integer} enum entry {@code 1}.
     * Non-numeric entries keep {@link Object#equals(Object)} semantics.
     */
    private boolean enumContains(List<?> allowed, Object value) {
        // Not allowed.contains(value), which throws for a null value if the list is unmodifiable.
        if (allowed.stream().anyMatch(entry -> Objects.equals(value, entry))) {
            return true;
        }
        if (value instanceof Number vn) {
            for (Object entry : allowed) {
                if (entry instanceof Number en && numbersEqual(vn, en)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean numbersEqual(Number a, Number b) {
        if (isNonFinite(a) || isNonFinite(b)) {
            // BigDecimal cannot parse "NaN" / "Infinity"; compare these directly.
            return Double.compare(a.doubleValue(), b.doubleValue()) == 0;
        }
        return new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString())) == 0;
    }

    private boolean isNonFinite(Number n) {
        return (n instanceof Double d && !Double.isFinite(d)) || (n instanceof Float f && !Float.isFinite(f));
    }

    /**
     * Builder for constructing the evaluator.
     */
    public static class Builder {
        private String name = "Tool Call Validity";
        private double threshold = 1.0;
        private List<EvalTestCaseParam> evaluationParams = List.of();
        private String toolCallsKey = "toolCalls";
        private String toolsKey = "tools";
        private boolean strictMode = false;

        /**
         * Sets the evaluator name.
         *
         * @param name the evaluator name
         * @return this builder
         */
        public Builder name(String name) {
            this.name = name;
            return this;
        }

        /**
         * Sets the minimum score threshold for success.
         *
         * @param threshold the threshold value
         * @return this builder
         */
        public Builder threshold(double threshold) {
            this.threshold = threshold;
            return this;
        }

        /**
         * Sets which test case parameters to validate.
         *
         * @param params the parameters
         * @return this builder
         */
        public Builder evaluationParams(List<EvalTestCaseParam> params) {
            this.evaluationParams = List.copyOf(params);
            return this;
        }

        /**
         * Sets the key used to retrieve tool calls from actualOutputs.
         *
         * @param toolCallsKey the key
         * @return this builder
         */
        public Builder toolCallsKey(String toolCallsKey) {
            this.toolCallsKey = toolCallsKey;
            return this;
        }

        /**
         * Sets the key used to retrieve tool definitions from metadata.
         *
         * @param toolsKey the key
         * @return this builder
         */
        public Builder toolsKey(String toolsKey) {
            this.toolsKey = toolsKey;
            return this;
        }

        /**
         * Enables strict mode which fails on any unexpected parameter.
         *
         * @param strictMode true to enable strict mode
         * @return this builder
         */
        public Builder strictMode(boolean strictMode) {
            this.strictMode = strictMode;
            return this;
        }

        /**
         * Builds the evaluator.
         *
         * @return a new evaluator
         */
        public ToolCallValidityEvaluator build() {
            return new ToolCallValidityEvaluator(this);
        }
    }
}
