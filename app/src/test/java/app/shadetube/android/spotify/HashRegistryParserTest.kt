package app.shadetube.android.spotify

import org.junit.Assert.assertEquals
import org.junit.Test

class HashRegistryParserTest {
    @Test
    fun extractsPersistedOpsAndBundleUrls() {
        val js = """
            new e.l("home","query","${"a".repeat(64)}",null);
            new e.l("addToLibrary","mutation","${"b".repeat(64)}",null);
        """.trimIndent()
        val ops = HashRegistry.extractPersistedOps(js)
        assertEquals(2, ops.size)
        assertEquals("home", ops[0].name)
        assertEquals("query", ops[0].kind)
        assertEquals("addToLibrary", ops[1].name)
        assertEquals("mutation", ops[1].kind)

        val html = """<script src="https://open.spotifycdn.com/cdn/build/web-player/web-player.1234abcd.js"></script>"""
        val bundles = HashRegistry.findBundleUrls(html)
        assertEquals(listOf("https://open.spotifycdn.com/cdn/build/web-player/web-player.1234abcd.js"), bundles)
    }

    @Test
    fun classifiesFailures() {
        assertEquals(QueryFailure.HashRejected, HashRegistry.classifyFailure(412, "Invalid query hash"))
        assertEquals(QueryFailure.HashRejected, HashRegistry.classifyFailure(200, """[{"message":"PersistedQueryNotFound"}]"""))
        assertEquals(QueryFailure.VariableError, HashRegistry.classifyFailure(400, "Variable '\$uri' missing"))
    }
}
