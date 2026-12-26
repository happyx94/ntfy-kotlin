package io.github.happyx94.ntfy

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.net.HttpURLConnection
import java.net.ProtocolException

/**
 * Follows redirects but removes credential headers when a redirect leads to another origin (scheme, host or
 * port), so an ntfy token never reaches a host you didn't point the client at.
 *
 * `Authorization`, `Proxy-Authorization` and `Cookie` are always removed, plus any names in [sensitiveHeaders].
 * Moving from `http` to `https` on the same host keeps them. Once removed they stay removed for the rest of the
 * redirect chain.
 *
 * OkHttp on its own only drops `Authorization` and keeps every other header, so [NtfyClient] turns OkHttp's
 * redirect handling off and installs this interceptor first on the client it uses. To use it elsewhere:
 *
 * ```kotlin
 * val client = OkHttpClient.Builder()
 *     .followRedirects(false)
 *     .followSslRedirects(false)
 *     .addInterceptor(CredentialStrippingRedirectInterceptor(listOf("X-Proxy-Key")))
 *     .build()
 * ```
 */
public class CredentialStrippingRedirectInterceptor @JvmOverloads constructor(
    sensitiveHeaders: Collection<String> = emptyList(),
    /** Redirects to follow before giving up with a [ProtocolException]. */
    public val maxRedirects: Int = 20,
) : Interceptor {
    /** Every header name removed on a cross-origin redirect. */
    public val sensitiveHeaders: List<String> =
        (CREDENTIAL_HEADERS + sensitiveHeaders).distinctBy { it.lowercase() }

    override fun intercept(chain: Interceptor.Chain): Response {
        val origin = chain.request().url
        var request = chain.request()
        var response = chain.proceed(request)
        var hops = 0
        while (true) {
            val next = followUp(response, origin) ?: return response
            if (++hops > maxRedirects) {
                response.close()
                throw ProtocolException("too many redirects: $hops")
            }
            response.close()
            request = next
            response = chain.proceed(request)
        }
    }

    /** The request to send next when [response] is a redirect, or null to hand [response] back. */
    internal fun followUp(response: Response, origin: HttpUrl): Request? {
        val code = response.code
        if (code !in REDIRECT_CODES) return null
        val location = response.header("Location") ?: return null
        val current = response.request
        // Only http and https resolve; anything else (a custom scheme, say) is handed back as is.
        val target = current.url.resolve(location) ?: return null
        val builder = current.newBuilder().url(target)
        val keepsMethod = code == 307 || code == 308
        if (!keepsMethod && current.method != "GET" && current.method != "HEAD") {
            builder.method("GET", null)
            builder.removeHeader("Transfer-Encoding")
            builder.removeHeader("Content-Length")
            builder.removeHeader("Content-Type")
        } else if (keepsMethod && current.body?.isOneShot() == true) {
            return null
        }
        if (!allowsCredentials(origin, target)) {
            for (name in sensitiveHeaders) builder.removeHeader(name)
        }
        return builder.build()
    }

    public companion object {
        /** Headers that always count as credentials. */
        @JvmField
        public val CREDENTIAL_HEADERS: List<String> = listOf("Authorization", "Proxy-Authorization", "Cookie")

        private val REDIRECT_CODES = setOf(
            HttpURLConnection.HTTP_MULT_CHOICE, HttpURLConnection.HTTP_MOVED_PERM, HttpURLConnection.HTTP_MOVED_TEMP,
            HttpURLConnection.HTTP_SEE_OTHER, 307, 308,
        )

        /** Same scheme, host and port, or a same-host upgrade from http on port 80 to https on port 443. */
        internal fun allowsCredentials(from: HttpUrl, to: HttpUrl): Boolean {
            if (from.scheme == to.scheme && from.host == to.host && from.port == to.port) return true
            return from.scheme == "http" && from.port == 80 && to.scheme == "https" && to.port == 443 &&
                from.host == to.host
        }
    }
}
