package tide.player

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okio.FileSystem
import okio.Path

/**
 * One value in a JSON file. Writes go to a neighbour first and then replace the file, so a crash
 * leaves either the old or the new one. Unknown fields are ignored; with [salvage] a field that no
 * longer parses loses only itself.
 */
class JsonFile<T>(
    private val files: FileSystem,
    private val path: Path,
    private val serializer: KSerializer<T>,
    private val salvage: Boolean = false,
) {
    fun read(): T? {
        val text = try {
            if (!files.exists(path)) return null
            files.read(path) { readUtf8() }
        } catch (_: Exception) {
            return null
        }
        decode { json.decodeFromString(serializer, text) }?.let { return it }
        if (!salvage) return null
        val fields = decode { json.parseToJsonElement(text) as? JsonObject } ?: return null
        val good = fields.filter { (key, value) -> decode { json.decodeFromJsonElement(serializer, JsonObject(mapOf(key to value))) } != null }
        return decode { json.decodeFromJsonElement(serializer, JsonObject(good)) }
    }

    /** False when the disk refused; the previous file is still whole. */
    fun write(value: T): Boolean = try {
        path.parent?.let { files.createDirectories(it) }
        val fresh = path.parent!! / "${path.name}.new"
        files.write(fresh) { writeUtf8(json.encodeToString(serializer, value)) }
        files.atomicMove(fresh, path)
        true
    } catch (_: Exception) {
        false
    }

    fun delete() { try { files.delete(path, mustExist = false) } catch (_: Exception) { } }

    private inline fun <R> decode(block: () -> R): R? = try { block() } catch (_: Exception) { null }

    private companion object {
        val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; encodeDefaults = true }
    }
}
