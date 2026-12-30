package io.github.happyx94.ntfy

import okio.ByteString.Companion.encodeUtf8
import java.io.IOException

/**
 * Errors from the ntfy server or its responses. Network failures come through as plain [IOException]s from
 * OkHttp, so catching [IOException] covers everything a call can fail with at run time. Arguments the server
 * would reject (bad topic names, bad headers) throw [IllegalArgumentException] before anything is sent.
 */
public sealed class NtfyException(message: String) : IOException(message) {
    /**
     * The server answered with an error status. [code] is ntfy's own error code, such as 40301, when it sent one,
     * and [link] points at its docs for that error.
     */
    public class Server(
        public val status: Int,
        public val code: Int?,
        public val error: String,
        public val link: String?,
    ) : NtfyException("ntfy server error $status${code?.let { " ($it)" } ?: ""}: $error") {
        /** Worth retrying later: request timeout (408), rate limited (429) or a server-side failure (5xx). */
        public val isTransient: Boolean get() = status == 408 || status == 429 || status >= 500

        /**
         * The user missed the deadline to accept the server's current terms of service (403, code 40303, ntfy
         * 2.41+). Topic requests and subscriptions fail this way until [NtfyClient.acceptTerms] succeeds; [link] is
         * the terms URL.
         */
        public val isTermsNotAccepted: Boolean get() = code == 40303
    }

    /** The server's answer couldn't be read as ntfy JSON. */
    public class InvalidResponse(public val reason: String) : NtfyException("unexpected ntfy response: $reason")

    internal companion object {
        /**
         * Builds the error for a non-2xx answer. The body is ntfy's JSON error when the server sent one; anything
         * else (a proxy's HTML page, say) is cut to a short excerpt.
         */
        fun from(status: Int, body: String): Server {
            val parsed = runCatching { Json.parse(body) as? Map<*, *> }.getOrNull()
            if (parsed != null) {
                @Suppress("UNCHECKED_CAST")
                val m = parsed as Map<String, Any?>
                val error = m.str("error")
                val code = m.long("code")?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
                if (error != null || code != null) return Server(status, code, error ?: "HTTP $status", m.str("link"))
            }
            val text = body.take(300).trim().ifEmpty { "HTTP $status" }
            return Server(status, null, text, null)
        }
    }
}

/** ntfy topic and sequence id rule: `^[-_A-Za-z0-9]{1,64}$`. */
internal fun validName(s: String): Boolean =
    s.length in 1..64 && s.all { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' || it == '-' || it == '_' }

internal fun checkName(s: String) {
    require(validName(s)) { "invalid topic or sequence id: ${s.take(80)} (1 to 64 letters, digits, '-' or '_')" }
}

/** Header names must be HTTP tokens. */
internal fun validHeaderName(s: String): Boolean =
    s.isNotEmpty() && s.all { it in '!'..'~' && it !in "\"(),/:;<=>?@[\\]{}" }

/** Values we send as is: printable ASCII and tab. Anything else would be refused by OkHttp or split a header. */
internal fun validHeaderValue(s: String): Boolean = s.all { it == '\t' || it in ' '..'~' }

/**
 * Header-safe form of a value. Printable ASCII goes as is; anything else (non-ASCII, line breaks) is sent as an
 * RFC 2047 encoded word, which the ntfy server decodes for every header.
 */
internal fun headerValue(s: String): String {
    if (s.all { it in ' '..'~' } && !s.contains("=?")) return s
    return "=?UTF-8?B?" + s.encodeUtf8().base64() + "?="
}
