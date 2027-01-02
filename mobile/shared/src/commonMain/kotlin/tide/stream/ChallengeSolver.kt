package tide.stream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okio.ByteString.Companion.toByteString
import tide.player.JsEngine
import tide.resources.Res

/** The solver could not read this player script. The message never holds challenge values. */
internal class SolverException(message: String) : Exception(message)

/**
 * yt-dlp's EJS solver 0.9.0, bundled and pinned. It reads YouTube's player script, keeps the part that
 * computes `n` and signatures, and runs it.
 */
internal class ChallengeSolver(
    private val js: JsEngine,
    private val asset: suspend (String) -> ByteArray = { Res.readBytes("files/solver/$it") },
) {
    private val loading = Mutex()
    private var scripts: List<String>? = null
    private var known: Pair<String, String>? = null

    /** Reduces a player script to the reusable form [solve] needs. Slow once per player version. */
    suspend fun preprocess(playerScript: String): String {
        val output = run(buildJsonObject {
            put("type", "player")
            put("player", playerScript)
            put("output_preprocessed", true)
            // EJS reports a broken extraction only when asked for a result.
            requests(PROBE_N, PROBE_SIGNATURE)
        })
        results(output, PROBE_N, PROBE_SIGNATURE)
        return output["preprocessed_player"]?.jsonPrimitive?.contentOrNull
            ?: throw SolverException("The solver returned no player")
    }

    suspend fun solve(preprocessed: String, n: String?, signature: String?): Solution {
        if (n == null && signature == null) return Solution(null, null)
        // The player comes with the scripts that are the same every time, so an engine can have it ready for the next song.
        val player = known?.takeIf { it.first == preprocessed }?.second
            ?: "var tidePlayer=${JsonPrimitive(preprocessed)};".also { known = preprocessed to it }
        return results(run(buildJsonObject {
            put("type", "preprocessed")
            requests(n, signature)
        }, player), n, signature)
    }

    /** Solves something that doesn't matter, so that the first song finds the player already read. */
    suspend fun warmUp(preprocessed: String) { solve(preprocessed, PROBE_N, null) }

    class Solution(val n: String?, val signature: String?)

    private fun kotlinx.serialization.json.JsonObjectBuilder.requests(n: String?, signature: String?) {
        putJsonArray("requests") {
            listOf("n" to n, "sig" to signature).forEach { (type, challenge) ->
                if (challenge != null) addJsonObject {
                    put("type", type)
                    putJsonArray("challenges") { add(challenge) }
                }
            }
        }
    }

    private fun results(output: JsonObject, n: String?, signature: String?): Solution {
        val responses = (output["responses"] as? JsonArray)?.map { it.jsonObject }.orEmpty().iterator()
        fun next(challenge: String?): String? {
            if (challenge == null) return null
            val response = if (responses.hasNext()) responses.next() else null
            val value = response?.get("data")?.let { it as? JsonObject }?.get(challenge)
            return (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotEmpty)
                ?: throw SolverException("The solver could not read this player")
        }
        val solvedN = next(n)
        // A player that fails inside its own function returns the challenge with a prefix.
        if (n != null && solvedN!!.endsWith(n)) throw SolverException("The solver could not read this player")
        return Solution(solvedN, next(signature))
    }

    private suspend fun run(input: JsonObject, player: String? = null): JsonObject {
        val scripts = if (player == null) load() + "tideSolve(lib,tideCore,$input)"
        else load() + player + "tideSolve(lib,tideCore,Object.assign($input,{preprocessed_player:tidePlayer}))"
        val text = try {
            js.evaluate(scripts)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            throw SolverException("The script engine failed")
        }
        val output = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
        if (output?.get("type")?.jsonPrimitive?.contentOrNull != "result") throw SolverException("The solver failed")
        return output
    }

    private suspend fun load(): List<String> = loading.withLock {
        scripts ?: listOf(
            pinned("yt.solver.lib.min.js", LIB_SHA256),
            "var tideCore=function(require,Function){" + pinned("yt.solver.core.min.js", CORE_SHA256) + "\nreturn jsc;};",
            asset("tide.solver.glue.js").decodeToString(),
        ).also { scripts = it }
    }

    private suspend fun pinned(name: String, sha256: String): String {
        val bytes = asset(name)
        if (bytes.toByteString().sha256().hex() != sha256) throw SolverException("The bundled solver is damaged")
        return bytes.decodeToString()
    }

    companion object {
        const val VERSION = "0.9.0"
        private const val LIB_SHA256 = "e6fe4b2737342acc9d89fa5f92d396327f70e4eb440502559dd10698db4eeb92"
        private const val CORE_SHA256 = "0d53402acfb7633a0cef0f7721a4c6afcaf535e69b9929b3735cd91d86b4d304"
        private const val PROBE_N = "ZdZIqFPQK-Ty8wId"
        private val PROBE_SIGNATURE = CharArray(104) { '0' + it % 75 }.concatToString()
    }
}
