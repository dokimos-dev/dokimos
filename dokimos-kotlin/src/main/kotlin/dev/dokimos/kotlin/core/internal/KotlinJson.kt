package dev.dokimos.kotlin.core.internal

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.lang.reflect.Type

/**
 * Framework-internal, Kotlin-aware JSON utilities for the reified typed-read extensions.
 *
 * dokimos-core's `internal.Json` mapper is deliberately Java-only — it registers no Kotlin module, so
 * it cannot construct a plain (unannotated) Kotlin data class, whose constructor parameter names are
 * invisible to Jackson without the Kotlin module. The Kotlin reified extensions therefore convert raw
 * values through this mapper instead of delegating to the core accessor.
 *
 * The [ObjectMapper] is built once via [jacksonObjectMapper] (which registers `KotlinModule`),
 * stored as an immutable singleton, and never mutated afterwards — so it is safe to share across the
 * parallel experiment runs Dokimos performs. Only the thread-safe [convertValue] and reader views are
 * exercised here.
 */
internal object KotlinJson {

    private val MAPPER: ObjectMapper = jacksonObjectMapper()

    /**
     * Converts an already-deserialized [value] (typically a `Map` or `List` read from a test case) into
     * an instance described by [type], without an intermediate textual round-trip.
     *
     * @param value the source value, or `null`
     * @param type the target type
     * @return the converted value, or `null` if [value] is `null`
     */
    fun <T> convert(value: Any?, type: Type): T? {
        if (value == null) {
            return null
        }
        return MAPPER.convertValue(value, MAPPER.typeFactory.constructType(type))
    }

    /**
     * Parses a JSON [json] string into an instance described by [type].
     *
     * @param json the JSON text to parse
     * @param type the target type
     * @return the parsed value (the JSON literal `null` parses to `null`)
     */
    fun <T> read(json: String, type: Type): T? = MAPPER.readValue(json, MAPPER.typeFactory.constructType(type))
}
