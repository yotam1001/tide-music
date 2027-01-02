package tide.player

import kotlinx.coroutines.runBlocking
import tide.stream.JavaScriptCoreEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ScriptContextTest {
    @Test fun a_context_stays_for_the_same_scripts_only() = runBlocking {
        val js = JavaScriptCoreEngine()
        val count = listOf("var read = 0;", "read++;")
        assertEquals("1", js.evaluate(count + "'' + read++"))
        assertEquals("2", js.evaluate(count + "'' + read++"), "it was read again")
        assertEquals("undefined", js.evaluate(listOf("var other = 1;", "typeof read")), "another player meets what the last one left")
        assertEquals("1", js.evaluate(count + "'' + read"))
        assertFailsWith<IllegalStateException> { js.evaluate(count + "nothing.here") }
        assertEquals("1", js.evaluate(count + "'' + read"), "a context that failed is not used again")
    }
}
