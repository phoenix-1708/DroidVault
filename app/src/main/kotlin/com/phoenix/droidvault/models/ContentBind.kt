package com.phoenix.droidvault.models

/**
 * Build the `--bind` argument for the `content` CLI safely.
 *
 * The CLI parses a binding as `key:type:value` with `\` as its escape
 * character inside the value — the same parser that turned a colon-bearing SMS
 * body into `[ERROR] Binding not well formed` while the CLI still exited 0.
 * So the value is escaped for that parser (backslash doubled first, then the
 * colon — [com.phoenix.droidvault.utils.SmsViaRoot.cliEscape] is that one rule)
 * and the whole argument is then single-quoted for the shell.
 *
 * Returns null for a key that is not a content-provider column name, or a type
 * this helper does not know how to bind — callers drop that binding rather than
 * hand a crafted archive name to a root command.
 */
object ContentBind {
    /** Content-provider column names only: `[a-z_][a-z0-9_]*`. */
    private val KEY = Regex("^[a-z_][a-z0-9_]*$")

    fun isSafeKey(key: String): Boolean = KEY.matches(key)

    fun arg(key: String, value: Any?): String? {
        if (!isSafeKey(key)) return null
        return when (value) {
            is String -> "--bind " + quote("$key:s:" + escape(value))
            is Int -> "--bind $key:i:$value"
            is Long -> "--bind $key:l:$value"
            is Float -> "--bind $key:f:$value"
            is Double -> "--bind $key:d:$value"
            is Boolean -> "--bind $key:b:${if (value) 1 else 0}"
            else -> null
        }
    }

    /** The `content` CLI's own escaping, applied to the value only. */
    internal fun escape(value: String): String = value.replace("\\", "\\\\").replace(":", "\\:")

    /** POSIX single-quote, same rule as [com.phoenix.droidvault.utils.ShellQuote.q]. */
    private fun quote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"
}
