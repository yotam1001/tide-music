package tide.stream

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import tide.player.JsEngine

/** Tests only. A bare `vm` context has no page objects, like JavaScriptCore on iOS. */
class NodeJsEngine(private val node: String = "node") : JsEngine {
    override suspend fun evaluate(scripts: List<String>): String = withContext(Dispatchers.IO) {
        val process = ProcessBuilder(node, "--permission", "-e", RUNNER)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            val output = async { runInterruptible { process.inputStream.readBytes().decodeToString() } }
            runInterruptible { process.outputStream.use { it.write(Json.encodeToString(scripts).encodeToByteArray()) } }
            val text = output.await()
            check(runInterruptible { process.waitFor() } == 0) { "The script failed" }
            text
        } finally {
            process.destroy()
        }
    }

    private companion object {
        const val RUNNER = "let t='';process.stdin.setEncoding('utf8').on('data',d=>t+=d).on('end',()=>{" +
            "const vm=require('vm'),c=vm.createContext({});let r;for(const s of JSON.parse(t))r=vm.runInContext(s,c);" +
            "process.stdout.write(String(r))})"
    }
}
