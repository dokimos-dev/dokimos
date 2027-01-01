package dev.dokimos.core.evaluators.agents;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Follows references inside the JSON schema of a tool. */
final class SchemaRefs {

    private SchemaRefs() {}

    /**
     * Follows {@code $ref} pointers that start with {@code #/}. A pointer that cannot be followed is
     * ignored. Keys next to {@code $ref} are kept.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> resolve(Map<String, Object> schema, Map<String, Object> root) {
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
}
