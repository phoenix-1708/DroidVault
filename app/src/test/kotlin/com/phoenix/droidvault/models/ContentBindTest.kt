package com.phoenix.droidvault.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The `content` bind helper used by the MMS root fallback.
 *
 * Two defects this pins: the CLI treats a colon inside a value as a binding
 * separator (a colon-bearing string was silently rejected while the CLI exited
 * 0), and the previous hand-rolled quoting did not escape backslashes first.
 */
class ContentBindTest {

    @Test
    fun `string value is single-quoted and colon-escaped for the content CLI`() {
        val arg = ContentBind.arg("ct", "text/plain")
        assertNotNull(arg)
        assertEquals("--bind 'ct:s:text/plain'", arg)
    }

    @Test
    fun `a colon in a value is escaped, not left to split the binding`() {
        val arg = ContentBind.arg("text", "Your code: 123456")!!
        // backslash escaped first, then colon
        assertEquals("--bind 'text:s:Your code\\: 123456'", arg)
    }

    @Test
    fun `a quote and backslash in a value cannot break out of the shell word`() {
        val arg = ContentBind.arg("text", "a'b\\c")!!
        // POSIX single-quote: ' -> '"'"' ; backslash doubled for the CLI
        assertEquals("--bind 'text:s:a'\"'\"'b\\\\c'", arg)
    }

    @Test
    fun `numeric and boolean values are bound without quoting`() {
        assertEquals("--bind mid:i:7", ContentBind.arg("mid", 7))
        assertEquals("--bind size:l:123456789012", ContentBind.arg("size", 123456789012L))
        assertEquals("--bind flag:b:1", ContentBind.arg("flag", true))
        assertEquals("--bind pct:f:0.5", ContentBind.arg("pct", 0.5f))
        assertEquals("--bind dbl:d:0.25", ContentBind.arg("dbl", 0.25))
    }

    @Test
    fun `an injection-shaped key is rejected rather than interpolated`() {
        assertNull(ContentBind.arg("x; touch /data/local/tmp/pwn; echo y", "1"))
        assertNull(ContentBind.arg("UPPER", "1"))
        assertNull(ContentBind.arg("", "1"))
    }

    @Test
    fun `an unsupported value type yields no binding`() {
        assertNull(ContentBind.arg("blob", listOf(1, 2, 3)))
    }
}
