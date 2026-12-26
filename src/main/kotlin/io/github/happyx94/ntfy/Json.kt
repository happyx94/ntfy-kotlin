package io.github.happyx94.ntfy

/**
 * Small JSON reader and writer, enough for ntfy's messages, so the library needs nothing beyond OkHttp and
 * coroutines. Objects come back as `Map<String, Any?>`, arrays as `List<Any?>`, numbers as `Long` or `Double`.
 */
internal object Json {
    private const val MAX_DEPTH = 64

    fun write(value: Any?): String = StringBuilder().also { write(value, it) }.toString()

    private fun write(value: Any?, out: StringBuilder) {
        when (value) {
            null -> out.append("null")
            is String -> string(value, out)
            is Boolean -> out.append(value)
            is Int, is Long -> out.append(value)
            is Number -> {
                val d = value.toDouble()
                require(d.isFinite()) { "can't write $d as JSON" }
                out.append(d)
            }
            is Map<*, *> -> {
                out.append('{')
                // Sorted keys keep the output stable, which makes requests easy to compare in tests.
                value.entries.sortedBy { it.key as String }.forEachIndexed { i, e ->
                    if (i > 0) out.append(',')
                    string(e.key as String, out)
                    out.append(':')
                    write(e.value, out)
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                value.forEachIndexed { i, v ->
                    if (i > 0) out.append(',')
                    write(v, out)
                }
                out.append(']')
            }
            else -> throw IllegalArgumentException("can't write ${value::class.java.name} as JSON")
        }
    }

    private fun string(s: String, out: StringBuilder) {
        out.append('"')
        for (c in s) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c < ' ' || c == '\u2028' || c == '\u2029' -> out.append("\\u").append(String.format(java.util.Locale.ROOT, "%04x", c.code))
                else -> out.append(c)
            }
        }
        out.append('"')
    }

    /** Parses one JSON value. Throws [IllegalArgumentException] for anything that isn't valid JSON. */
    fun parse(text: String): Any? {
        val p = Parser(text)
        p.skipSpace()
        val v = p.value(0)
        p.skipSpace()
        require(p.i == text.length) { "trailing data at ${p.i}" }
        return v
    }

    private class Parser(val s: String) {
        var i = 0

        fun skipSpace() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }

        fun value(depth: Int): Any? {
            require(depth < MAX_DEPTH) { "JSON nested too deep" }
            require(i < s.length) { "unexpected end" }
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> array(depth)
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c in '0'..'9') number() else throw IllegalArgumentException("unexpected '$c' at $i")
            }
        }

        fun literal(word: String, v: Any?): Any? {
            require(s.startsWith(word, i)) { "bad literal at $i" }
            i += word.length
            return v
        }

        fun obj(depth: Int): Map<String, Any?> {
            i++
            val m = LinkedHashMap<String, Any?>()
            skipSpace()
            if (i < s.length && s[i] == '}') {
                i++
                return m
            }
            while (true) {
                skipSpace()
                require(i < s.length && s[i] == '"') { "expected a key at $i" }
                val k = string()
                skipSpace()
                require(i < s.length && s[i] == ':') { "expected ':' at $i" }
                i++
                skipSpace()
                m[k] = value(depth + 1)
                skipSpace()
                require(i < s.length) { "unexpected end" }
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return m
                    else -> throw IllegalArgumentException("expected ',' or '}' at ${i - 1}")
                }
            }
        }

        fun array(depth: Int): List<Any?> {
            i++
            val l = ArrayList<Any?>()
            skipSpace()
            if (i < s.length && s[i] == ']') {
                i++
                return l
            }
            while (true) {
                skipSpace()
                l.add(value(depth + 1))
                skipSpace()
                require(i < s.length) { "unexpected end" }
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return l
                    else -> throw IllegalArgumentException("expected ',' or ']' at ${i - 1}")
                }
            }
        }

        fun string(): String {
            i++
            val b = StringBuilder()
            while (true) {
                require(i < s.length) { "unterminated string" }
                val c = s[i++]
                when {
                    c == '"' -> return b.toString()
                    c == '\\' -> {
                        require(i < s.length) { "unterminated string" }
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> b.append(e)
                            'b' -> b.append('\b')
                            'f' -> b.append('\u000c')
                            'n' -> b.append('\n')
                            'r' -> b.append('\r')
                            't' -> b.append('\t')
                            'u' -> {
                                require(i + 4 <= s.length) { "bad \\u escape" }
                                val code = s.substring(i, i + 4).toIntOrNull(16)
                                    ?: throw IllegalArgumentException("bad \\u escape")
                                b.append(code.toChar())
                                i += 4
                            }
                            else -> throw IllegalArgumentException("bad escape at ${i - 1}")
                        }
                    }
                    c < ' ' -> throw IllegalArgumentException("control character in string at ${i - 1}")
                    else -> b.append(c)
                }
            }
        }

        fun number(): Any {
            val start = i
            if (s[i] == '-') i++
            require(i < s.length && s[i] in '0'..'9') { "bad number at $start" }
            if (s[i] == '0') i++ else while (i < s.length && s[i] in '0'..'9') i++
            var integral = true
            if (i < s.length && s[i] == '.') {
                integral = false
                i++
                require(i < s.length && s[i] in '0'..'9') { "bad number at $start" }
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                integral = false
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                require(i < s.length && s[i] in '0'..'9') { "bad number at $start" }
                while (i < s.length && s[i] in '0'..'9') i++
            }
            val text = s.substring(start, i)
            if (integral) text.toLongOrNull()?.let { return it }
            return text.toDouble()
        }
    }
}

/** Lenient readers for decoded JSON: a field of the wrong type reads as absent. */
internal fun Map<String, Any?>.str(key: String): String? = this[key] as? String

internal fun Map<String, Any?>.long(key: String): Long? = when (val v = this[key]) {
    is Long -> v
    is Double -> if (v.isFinite() && v >= Long.MIN_VALUE.toDouble() && v <= Long.MAX_VALUE.toDouble()) v.toLong() else null
    else -> null
}

internal fun Map<String, Any?>.bool(key: String): Boolean? = this[key] as? Boolean

@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any?>.obj(key: String): Map<String, Any?>? = this[key] as? Map<String, Any?>

internal fun Map<String, Any?>.strings(key: String): List<String> =
    (this[key] as? List<*>)?.filterIsInstance<String>() ?: emptyList()

internal fun Map<String, Any?>.stringMap(key: String): Map<String, String> {
    val m = this[key] as? Map<*, *> ?: return emptyMap()
    val out = LinkedHashMap<String, String>()
    for ((k, v) in m) if (k is String && v is String) out[k] = v
    return out
}
