package tide.data

import kotlinx.serialization.json.*

/*
 * Tolerant reading of InnerTube replies: a missing or differently shaped value reads as null.
 * The renderer paths used in this package follow ytmusicapi 1.12.3 (MIT, see THIRD_PARTY_NOTICES.md).
 */

internal val LenientJson = Json { ignoreUnknownKeys = true }

internal operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.let { it[key] }

internal fun JsonElement?.at(index: Int): JsonElement? = (this as? JsonArray)?.getOrNull(index)

internal fun JsonElement?.path(vararg keys: String): JsonElement? {
    var here = this
    for (key in keys) here = here[key] ?: return null
    return here
}

internal val JsonElement?.items: List<JsonElement> get() = (this as? JsonArray) ?: emptyList()

internal val JsonElement?.string: String? get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal val JsonElement?.long: Long? get() = (this as? JsonPrimitive)?.content?.toLongOrNull()

internal val JsonElement?.double: Double? get() = (this as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toDoubleOrNull()

internal val JsonElement?.flag: Boolean? get() = (this as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

/** Every value stored under [key], outermost first. */
internal fun JsonElement?.all(key: String): Sequence<JsonElement> = sequence { collect(this@all, key, 0) }

private suspend fun SequenceScope<JsonElement>.collect(element: JsonElement?, key: String, depth: Int) {
    if (depth > 64) return
    when (element) {
        is JsonObject -> {
            element[key]?.let { yield(it) }
            for ((name, value) in element) if (name != key) collect(value, key, depth + 1)
        }
        is JsonArray -> for (value in element) collect(value, key, depth + 1)
        else -> Unit
    }
}

internal fun JsonElement?.first(key: String): JsonElement? = all(key).firstOrNull()

/** Text of `{runs: [{text}]}` or `{simpleText}`. */
internal val JsonElement?.text: String?
    get() {
        val runs = this["runs"] as? JsonArray
        val text = if (runs != null) runs.joinToString("") { it["text"].string.orEmpty() } else this["simpleText"].string
        return text?.let(::clean)?.takeIf { it.isNotBlank() }
    }

/** Text safe to show: no control characters, bounded. */
internal fun clean(value: String, limit: Int = 300): String = buildString {
    for (char in value) {
        if (length >= limit) break
        if (!char.isISOControl()) append(char)
    }
}.trim()

/** Like [clean] but keeps line breaks, for descriptions. */
internal fun cleanLines(value: String, limit: Int = 6000): String =
    value.take(limit).filter { it == '\n' || !it.isISOControl() }.trim()
