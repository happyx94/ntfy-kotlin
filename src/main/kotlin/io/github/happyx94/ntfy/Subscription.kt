package io.github.happyx94.ntfy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.IOException
import java.net.UnknownServiceException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/** Settings for [NtfyClient.subscribe]. */
public class SubscribeOptions @JvmOverloads constructor(
    /**
     * Reconnect after the connection drops or the server closes it. Errors that won't go away by retrying (bad
     * credentials, a forbidden or invalid topic, TLS failures) still end the flow.
     */
    public val reconnect: Boolean = true,
    /** First wait before reconnecting, in milliseconds; it doubles after each failed attempt, with jitter. */
    public val initialDelayMillis: Long = 1_000,
    /** Longest wait between reconnects, in milliseconds. Capped at one day. */
    public val maxDelayMillis: Long = 60_000,
    /**
     * Give up on a connection that sends nothing for this long, in milliseconds. ntfy sends a keepalive every 45
     * seconds by default, so keep this above your server's keepalive interval.
     */
    public val idleTimeoutMillis: Long = 90_000,
    /** Also emit `keepalive` events. */
    public val includeKeepalives: Boolean = false,
) {
    init {
        require(initialDelayMillis >= 0 && maxDelayMillis >= 0) { "delays must not be negative" }
        require(idleTimeoutMillis > 0) { "idleTimeoutMillis must be positive" }
    }

    override fun toString(): String =
        "SubscribeOptions(reconnect=$reconnect, initialDelayMillis=$initialDelayMillis, " +
            "maxDelayMillis=$maxDelayMillis, idleTimeoutMillis=$idleTimeoutMillis, includeKeepalives=$includeKeepalives)"
}

internal fun subscribeFlow(
    client: NtfyClient,
    topics: List<String>,
    since: Since?,
    filter: Filter,
    options: SubscribeOptions,
): Flow<Event> {
    // Check the topics up front, so a bad name fails at the call instead of at collection time.
    client.subscribeQuery(topics, since, filter)
    return channelFlow { runSubscription(client, topics, since, filter, options) }
}

private suspend fun ProducerScope<Event>.runSubscription(
    client: NtfyClient,
    topics: List<String>,
    since: Since?,
    filter: Filter,
    options: SubscribeOptions,
) {
    // Pin a relative start to a fixed time, so a reconnect before the first message doesn't move the window.
    val start = if (since is Since.Duration) Since.Time(nowSeconds() - maxOf(0, since.seconds)) else since
    val state = SubscriptionState(start)
    val streamClient = client.http.newBuilder()
        .readTimeout(options.idleTimeoutMillis, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    var failures = 0
    while (isActive) {
        state.messagesThisConnection = 0
        val connectedAt = System.nanoTime()
        var failure: Throwable? = null
        try {
            val query = client.subscribeQuery(topics, state.cursor, filter)
            val request = client.request("GET", listOf(topics.joinToString(","), "json"), query).build()
            streamOnce(streamClient, request) { event ->
                state.accept(event, options.includeKeepalives)?.let { send(it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e
        }
        if (!isActive) break
        when {
            failure is NtfyException.Server && !failure.isTransient -> throw failure
            // Not an ntfy stream (a captive portal or a misrouted proxy, say); retrying won't help.
            failure is NtfyException.InvalidResponse -> throw failure
            // TLS problems and cleartext refused by policy (Android) won't go away on a retry.
            failure is SSLHandshakeException || failure is SSLPeerUnverifiedException ||
                failure is UnknownServiceException -> throw failure
            failure is IllegalArgumentException || failure is IllegalStateException -> throw failure
        }
        if (!options.reconnect) {
            if (failure != null) throw failure
            return
        }
        // Back off from scratch only after a connection that was actually useful, so a proxy that accepts and then
        // closes right away doesn't get hammered.
        val connectedMillis = (System.nanoTime() - connectedAt) / 1_000_000
        if (state.messagesThisConnection > 0 || connectedMillis > 30_000) failures = 0
        delay(backoffMillis(options, failures))
        failures++
    }
}

internal fun backoffMillis(options: SubscribeOptions, failures: Int, random: Random = Random.Default): Long {
    val base = min(options.maxDelayMillis.toDouble(), options.initialDelayMillis * 2.0.pow(min(failures, 30)))
    return min(86_400_000.0, maxOf(0.0, base * random.nextDouble(0.5, 1.0))).toLong()
}

private fun nowSeconds(): Long = System.currentTimeMillis() / 1000

/**
 * One HTTP connection: calls [onEvent] for every event line until the server closes the stream. Throws for a
 * non-2xx answer, a broken line or a network error. Cancelling the caller cancels the call, which unblocks the
 * reader.
 */
internal suspend fun streamOnce(
    client: okhttp3.OkHttpClient,
    request: Request,
    onEvent: suspend (Event) -> Unit,
): Unit = coroutineScope {
    val call = client.newCall(request)
    val reader = launch(Dispatchers.IO) {
        call.execute().use { response ->
            if (!response.isSuccessful) {
                throw NtfyException.from(response.code, runCatching { response.readBody(65_536) }.getOrDefault(""))
            }
            val source = response.body?.source() ?: return@use
            while (true) {
                val nl = source.indexOf('\n'.code.toByte(), 0, MAX_LINE)
                if (nl == -1L) {
                    // A single line far beyond ntfy's limits means this isn't an ntfy stream.
                    if (source.buffer.size >= MAX_LINE) throw NtfyException.InvalidResponse("line too long in JSON stream")
                    // End of stream: an unterminated last line still counts.
                    val rest = source.readUtf8()
                    if (rest.isNotBlank()) onEvent(Event.parse(rest.trim()))
                    return@use
                }
                val line = source.readUtf8(nl)
                source.skip(1)
                if (line.isNotBlank()) onEvent(Event.parse(line.trim()))
            }
        }
    }
    try {
        reader.join()
    } catch (e: CancellationException) {
        call.cancel()
        throw e
    }
}

private const val MAX_LINE = 4L * 1024 * 1024

internal class SubscriptionState(var cursor: Since?) {
    private val recent = ArrayDeque<String>()
    private val recentSet = HashSet<String>()
    var messagesThisConnection = 0

    /** Updates the resume point and drops duplicates. Returns the event to emit, or null. */
    fun accept(e: Event, includeKeepalives: Boolean): Event? = when (e.event) {
        EventType.KEEPALIVE -> if (includeKeepalives) e else null
        EventType.OPEN -> {
            // Resume from the first connection's start, so a drop before any message loses nothing.
            if (cursor == null) cursor = Since.Time(e.time)
            e
        }
        EventType.MESSAGE, EventType.MESSAGE_DELETE, EventType.MESSAGE_CLEAR -> {
            if (e.id in recentSet) {
                null
            } else {
                recent.addLast(e.id)
                recentSet.add(e.id)
                while (recent.size > 500) recentSet.remove(recent.removeFirst())
                // Messages sent with cache off aren't in the server's cache, so the server can't resume from their id.
                cursor = if (e.expires == null) Since.Time(e.time) else Since.Id(e.id)
                messagesThisConnection++
                e
            }
        }
        else -> e
    }
}
