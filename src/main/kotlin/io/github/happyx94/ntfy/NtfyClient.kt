package io.github.happyx94.ntfy

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Client for one ntfy server, self-hosted or ntfy.sh.
 *
 * ```kotlin
 * val ntfy = NtfyClient("https://ntfy.example.com", auth = NtfyClient.Auth.Token("tk_..."))
 * ntfy.publish(Message("backups", message = "Nightly backup done", tags = listOf("white_check_mark")))
 *
 * ntfy.subscribe(listOf("backups")).filter { it.isMessage }.collect { println("${it.title}: ${it.message}") }
 * ```
 *
 * Every call is a `suspend` function and cancelling the calling coroutine cancels the request. The client is safe
 * to share between coroutines and threads.
 *
 * @param baseUrl server root, for example `https://ntfy.sh` or `https://example.com/ntfy` behind a reverse proxy;
 *   `http` or `https`, without a user, password, query or fragment.
 * @param auth credentials for protected topics.
 * @param headers extra headers for every request, for example a proxy's access header. They count as credentials
 *   and are dropped on cross-origin redirects.
 * @param httpClient OkHttp client to build on, to share its connection pool or reuse its proxy and TLS setup. The
 *   client uses a derived copy with redirects handled by [CredentialStrippingRedirectInterceptor]; interceptors
 *   you added still run on every hop, so don't add credentials there. By default the client makes its own, which
 *   [close] shuts down.
 * @throws IllegalArgumentException for a bad URL, or for a credential or header that's empty or has characters
 *   that can't go in an HTTP header. The message names the header, never its value.
 */
public class NtfyClient @JvmOverloads constructor(
    baseUrl: String = "https://ntfy.sh",
    public val auth: Auth = Auth.None,
    headers: Map<String, String> = emptyMap(),
    httpClient: OkHttpClient? = null,
) : Closeable {
    /** How to log in to a protected topic. `toString()` never shows the secret. */
    public sealed class Auth {
        internal abstract val header: String?

        public object None : Auth() {
            override val header: String? get() = null
            override fun toString(): String = "Auth.None"
        }

        /** Access token, sent as `Authorization: Bearer <token>`. */
        public class Token(public val token: String) : Auth() {
            override val header: String get() = "Bearer $token"
            override fun equals(other: Any?): Boolean = other is Token && other.token == token
            override fun hashCode(): Int = token.hashCode()
            override fun toString(): String = "Auth.Token(<redacted>)"
        }

        /** User name and password, sent as HTTP Basic auth (UTF-8). Use HTTPS: Basic auth is only base64. */
        public class Basic(public val username: String, public val password: String) : Auth() {
            override val header: String get() = Credentials.basic(username, password, Charsets.UTF_8)
            override fun equals(other: Any?): Boolean =
                other is Basic && other.username == username && other.password == password
            override fun hashCode(): Int = 31 * username.hashCode() + password.hashCode()
            override fun toString(): String = "Auth.Basic(username=$username, password=<redacted>)"
        }
    }

    /** How [publish] sends a message. */
    public enum class PublishMode {
        /** One JSON object POSTed to the server root. Handles any text, so it's the default. */
        JSON,

        /**
         * Body is the message text, parameters go in `X-*` headers, POSTed to the topic URL. Non-ASCII header values
         * are sent RFC 2047 encoded. Useful behind proxies that only allow topic URLs.
         */
        HEADERS,
    }

    /** Server root as given, normalized by OkHttp. */
    public val baseUrl: HttpUrl

    /** Extra headers sent with every request. */
    public val headers: Map<String, String>

    internal val http: OkHttpClient
    private val ownsClient: Boolean

    init {
        val url = baseUrl.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("invalid ntfy base URL: not an http or https URL")
        require(url.username.isEmpty() && url.password.isEmpty()) {
            "invalid ntfy base URL: it must not contain a user or password; use Auth.Basic"
        }
        require(url.query == null && url.fragment == null) {
            "invalid ntfy base URL: it must not have a query or fragment"
        }
        when (auth) {
            is Auth.None -> {}
            is Auth.Token -> require(auth.token.isNotEmpty() && validHeaderValue(auth.token)) {
                "invalid header value for Authorization"
            }
            is Auth.Basic -> require(
                !auth.username.contains(':') && auth.username.none { it.isCrlfOrNul() } &&
                    auth.password.none { it.isCrlfOrNul() },
            ) { "invalid header value for Authorization" }
        }
        for ((k, v) in headers) {
            require(validHeaderName(k)) { "invalid header name: ${if (k.any { it.isCrlfOrNul() }) "header name" else k}" }
            require(validHeaderValue(v)) { "invalid header value for $k" }
        }
        this.baseUrl = url
        this.headers = headers.toMap()
        val redirects = CredentialStrippingRedirectInterceptor(headers.keys)
        val builder = (httpClient ?: OkHttpClient()).newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
        builder.interceptors().add(0, redirects)
        http = builder.build()
        ownsClient = httpClient == null
    }

    // Publishing

    /** Publish a message and return it as the server stored it (with its `id`, `time` and `expires`). */
    @JvmOverloads
    public suspend fun publish(message: Message, mode: PublishMode = PublishMode.JSON): Event {
        val m = message.snapshot()
        checkName(m.topic)
        m.sequenceId?.let(::checkName)
        // The server would turn the message text into a file.
        require(m.filename == null || m.attach != null) {
            "filename needs an attach URL; to upload a file use publish(message, data, filename)"
        }
        val request = when (mode) {
            PublishMode.JSON ->
                request("POST", emptyList(), body = m.jsonBody().toRequestBody(JSON_TYPE))
            PublishMode.HEADERS -> {
                val b = request("POST", listOf(m.topic), body = (m.message ?: "").toRequestBody(TEXT_TYPE))
                for ((k, v) in m.headerFields()) b.header(k, headerValue(v))
                b
            }
        }
        return event(send(request.build()))
    }

    /** Publish text to a topic. */
    public suspend fun publish(topic: String, text: String): Event = publish(Message(topic, message = text))

    /**
     * Upload [data] as the message's attachment. The text goes in `X-Message`; [filename] (or the message's
     * `filename`, else "attachment") is the name shown in the app. The server must have attachments enabled.
     *
     * The text travels in a header, so keep it short (proxies often cap headers at 8 KB), and note that the server
     * turns a literal `\n` in it into a line break.
     */
    @JvmOverloads
    public suspend fun publish(message: Message, data: ByteArray, filename: String? = null): Event =
        upload(message, data.toRequestBody(OCTET_TYPE), filename)

    /** Like the [ByteArray] overload, streaming the file from disk. The default name is the file's name. */
    @JvmOverloads
    public suspend fun publish(message: Message, file: File, filename: String? = null): Event =
        upload(message, file.asRequestBody(OCTET_TYPE), filename ?: message.filename ?: file.name)

    private suspend fun upload(message: Message, body: RequestBody, filename: String?): Event {
        val m = message.snapshot()
        checkName(m.topic)
        m.sequenceId?.let(::checkName)
        require(m.attach == null) { "a message can't have both an uploaded attachment and an attach URL" }
        // Without a name the server may take small text data as the message itself instead of a file.
        m.filename = filename ?: m.filename ?: "attachment"
        val b = request("PUT", listOf(m.topic), body = body)
        m.message?.let { b.header("X-Message", headerValue(it)) }
        for ((k, v) in m.headerFields()) b.header(k, headerValue(v))
        return event(send(b.build()))
    }

    /** Mark the notifications in a sequence as read and dismiss them (`message_clear`). */
    public suspend fun clear(topic: String, sequenceId: String) {
        checkName(topic)
        checkName(sequenceId)
        send(request("PUT", listOf(topic, sequenceId, "clear"), body = ByteArray(0).toRequestBody()).build())
    }

    /** Delete the notifications in a sequence from the clients (`message_delete`). */
    public suspend fun delete(topic: String, sequenceId: String) {
        checkName(topic)
        checkName(sequenceId)
        send(request("DELETE", listOf(topic, sequenceId)).build())
    }

    // Account and terms

    /**
     * The server's login and terms settings (`GET /v1/config`). Doesn't need credentials.
     */
    public suspend fun serverConfig(): ServerConfig =
        ServerConfig.fromJson(jsonObject(send(request("GET", listOf("v1", "config")).build()), "the server config"))

    /** The logged-in user (`GET /v1/account`), or the anonymous user when the client has no credentials. */
    public suspend fun account(): Account =
        Account.fromJson(jsonObject(send(request("GET", listOf("v1", "account")).build()), "an account"))

    /**
     * Accept the server's current terms of service for the logged-in user (`POST /v1/account/terms`, ntfy 2.41+).
     *
     * A server that changed its terms ([ServerConfig.termsLastUpdated]) asks users to accept them again, and after
     * [ServerConfig.termsAcceptDeadline] it refuses their topic requests with code 40303
     * ([NtfyException.Server.isTermsNotAccepted]). Show the user [ServerConfig.termsUrl] first: calling this is the
     * acceptance. Afterwards [Account.termsAccepted] is set and topics work again; start subscriptions anew, since
     * the server ended them.
     *
     * ```kotlin
     * val config = ntfy.serverConfig()
     * if (ntfy.account().mustAcceptTerms(config)) {
     *     // show config.termsUrl, then on "Accept":
     *     ntfy.acceptTerms()
     * }
     * ```
     *
     * @throws NtfyException.Server with status 401 when not logged in, or 404 from a server without terms of service
     *   (`terms-url` not set) or older than 2.41.
     */
    public suspend fun acceptTerms() {
        send(request("POST", listOf("v1", "account", "terms"), body = ByteArray(0).toRequestBody()).build())
    }

    // Reading

    /**
     * Cached messages on one or more topics, then return. Without [since] the server sends its whole cache for the
     * topics; pass the last id you saw to get only newer ones.
     *
     * @param scheduled also return messages whose delayed delivery hasn't happened yet.
     */
    @JvmOverloads
    public suspend fun poll(
        topics: List<String>,
        since: Since? = null,
        scheduled: Boolean = false,
        filter: Filter = Filter(),
    ): List<Event> {
        val q = ArrayList<Pair<String, String>>()
        q += "poll" to "1"
        q += subscribeQuery(topics, since, filter)
        if (scheduled) q += "scheduled" to "1"
        val body = send(request("GET", listOf(topics.joinToString(","), "json"), q).build())
        return body.lineSequence()
            .filter { it.isNotBlank() }
            .map { Event.parse(it.trim()) }
            .filter { it.event != EventType.KEEPALIVE && it.event != EventType.OPEN }
            .toList()
    }

    /** Like [poll] for one topic. */
    @JvmOverloads
    public suspend fun poll(topic: String, since: Since? = null): List<Event> = poll(listOf(topic), since)

    /**
     * Live events from one or more topics over ntfy's JSON stream.
     *
     * The flow is cold: each collector opens its own connection. It emits an `open` event for each connection,
     * then `message`, `message_delete` and `message_clear` events as they arrive. After a drop it reconnects with
     * `since=` set to the last message id it saw (or the time of the first `open`), so nothing the server still
     * has is missed, and it skips ids it already emitted. Stop by cancelling the collector, or with an operator
     * such as `take` or `first`.
     *
     * ```kotlin
     * ntfy.subscribe(listOf("alerts", "backups")).filter { it.isMessage }.collect { e ->
     *     println("${e.topic}: ${e.message}")
     * }
     * ```
     *
     * The flow fails with [NtfyException.Server] for errors that retrying won't fix (401, 403, 400, including a
     * missed terms deadline, see [NtfyException.Server.isTermsNotAccepted]), with
     * [NtfyException.InvalidResponse] if the server isn't sending an ntfy stream, and with an [IOException] for
     * TLS failures. Reading happens on `Dispatchers.IO`.
     *
     * @throws IllegalArgumentException right away for an empty topic list or a bad topic name.
     */
    @JvmOverloads
    public fun subscribe(
        topics: List<String>,
        since: Since? = null,
        filter: Filter = Filter(),
        options: SubscribeOptions = SubscribeOptions(),
    ): Flow<Event> = subscribeFlow(this, topics, since, filter, options)

    /** Like the list version of [subscribe] for one topic. */
    @JvmOverloads
    public fun subscribe(topic: String, since: Since? = null): Flow<Event> = subscribe(listOf(topic), since)

    /** Shuts down the OkHttp client this instance made. A client passed in is left alone. */
    override fun close() {
        if (ownsClient) {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    override fun toString(): String = "NtfyClient(baseUrl=$baseUrl, auth=$auth)"

    // Plumbing

    internal fun subscribeQuery(topics: List<String>, since: Since?, filter: Filter): List<Pair<String, String>> {
        require(topics.isNotEmpty()) { "invalid topic or sequence id: no topics" }
        topics.forEach(::checkName)
        val q = ArrayList<Pair<String, String>>()
        since?.let { q += "since" to it.value }
        q += filter.queryItems()
        return q
    }

    internal fun url(components: List<String>, query: List<Pair<String, String>> = emptyList()): HttpUrl {
        val b = baseUrl.newBuilder()
        // Components are validated topic names, ids or fixed words, so they need no escaping.
        b.encodedPath(baseUrl.encodedPath.trimEnd('/') + "/" + components.joinToString("/"))
        // Only unreserved characters go as is: Go reads '+' as a space and drops any pair with a ';'.
        for ((k, v) in query) b.addEncodedQueryParameter(k, encodeQueryValue(v))
        return b.build()
    }

    internal fun request(
        method: String,
        components: List<String>,
        query: List<Pair<String, String>> = emptyList(),
        body: RequestBody? = null,
    ): Request.Builder {
        val b = Request.Builder().url(url(components, query)).method(method, body)
        for ((k, v) in headers) b.header(k, v)
        auth.header?.let { b.header("Authorization", it) }
        b.header("Accept", "application/json")
        return b
    }

    internal suspend fun send(request: Request): String {
        val (code, text) = http.newCall(request).awaitText(MAX_BODY)
        if (code !in 200..299) throw NtfyException.from(code, text)
        return text
    }

    private fun event(body: String): Event = Event.fromJson(jsonObject(body, "a message object"))

    private fun jsonObject(body: String, what: String): Map<String, Any?> {
        val v = runCatching { Json.parse(body) }.getOrNull()
        @Suppress("UNCHECKED_CAST")
        return v as? Map<String, Any?>
            ?: throw NtfyException.InvalidResponse("expected $what, got ${body.length} characters")
    }

    internal companion object {
        val JSON_TYPE = "application/json".toMediaType()
        val TEXT_TYPE = "text/plain; charset=utf-8".toMediaType()
        val OCTET_TYPE = "application/octet-stream".toMediaType()
        const val MAX_BODY = 64L * 1024 * 1024
        private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~,"
        private const val HEX = "0123456789ABCDEF"

        fun encodeQueryValue(v: String): String {
            val out = StringBuilder()
            for (byte in v.toByteArray(Charsets.UTF_8)) {
                val c = byte.toInt() and 0xff
                if (c < 0x80 && UNRESERVED.indexOf(c.toChar()) >= 0) {
                    out.append(c.toChar())
                } else {
                    out.append('%').append(HEX[c shr 4]).append(HEX[c and 0xf])
                }
            }
            return out.toString()
        }
    }
}

private fun Char.isCrlfOrNul(): Boolean = this == '\r' || this == '\n' || this == '\u0000'

/** Reads the body as UTF-8, failing instead of buffering more than [limit] bytes. */
internal fun Response.readBody(limit: Long): String {
    val source = body?.source() ?: return ""
    if (source.request(limit + 1)) throw NtfyException.InvalidResponse("response larger than $limit bytes")
    return source.buffer.readUtf8()
}

/**
 * Runs the call on OkHttp's dispatcher and reads the body there too, so the calling thread (an Android main thread,
 * say) never blocks. Cancelling the coroutine cancels the call.
 */
internal suspend fun Call.awaitText(limit: Long): Pair<Int, String> = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            val result = try {
                response.use { it.code to it.readBody(limit) }
            } catch (e: IOException) {
                cont.resumeWithException(e)
                return
            }
            cont.resume(result)
        }
    })
}
