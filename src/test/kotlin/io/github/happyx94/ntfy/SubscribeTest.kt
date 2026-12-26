package io.github.happyx94.ntfy

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit

class SubscribeTest {
    private lateinit var server: MockWebServer
    private lateinit var ntfy: NtfyClient
    private val fast = SubscribeOptions(initialDelayMillis = 10, maxDelayMillis = 50, idleTimeoutMillis = 2_000)

    @BeforeEach
    fun setUp() {
        server = MockWebServer().apply { start() }
        ntfy = NtfyClient(server.url("/").toString(), auth = NtfyClient.Auth.Token("tk_secret"))
    }

    @AfterEach
    fun tearDown() {
        ntfy.close()
        // A test that stalls a response on purpose leaves MockWebServer slow to stop; that is not a failure.
        runCatching { server.shutdown() }
    }

    private fun open(id: String = "o", time: Long = 100) = """{"id":"$id","time":$time,"event":"open","topic":"t"}"""
    private fun msg(id: String, time: Long = 101, expires: Boolean = true) =
        """{"id":"$id","time":$time,${if (expires) "\"expires\":${time + 3600}," else ""}"event":"message","topic":"t","message":"m-$id"}"""
    private fun keepalive() = """{"id":"k","time":102,"event":"keepalive","topic":"t"}"""
    private fun stream(vararg lines: String) = MockResponse().setBody(lines.joinToString("") { it + "\n" })

    @Test
    fun emitsEventsAndHidesKeepalives() = runBlocking {
        server.enqueue(stream(open(), keepalive(), msg("a"), msg("b")))
        val events = withTimeout(10_000) {
            ntfy.subscribe(listOf("t", "u"), options = SubscribeOptions(reconnect = false)).toList()
        }
        assertEquals(listOf("o", "a", "b"), events.map { it.id })
        val r = server.takeRequest()
        assertEquals("/t,u/json", r.path)
        assertEquals("Bearer tk_secret", r.getHeader("Authorization"))
    }

    @Test
    fun keepalivesOnRequest() = runBlocking {
        server.enqueue(stream(open(), keepalive()))
        val events = withTimeout(10_000) {
            ntfy.subscribe(listOf("t"), options = SubscribeOptions(reconnect = false, includeKeepalives = true)).toList()
        }
        assertEquals(listOf(EventType.OPEN, EventType.KEEPALIVE), events.map { it.event })
    }

    @Test
    fun reconnectResumesFromLastIdAndSkipsDuplicates() = runBlocking {
        server.enqueue(stream(open(), msg("a")))
        server.enqueue(stream(open("o2"), msg("a"), msg("b")))
        val events = withTimeout(10_000) { ntfy.subscribe(listOf("t"), options = fast).take(4).toList() }
        assertEquals(listOf("o", "a", "o2", "b"), events.map { it.id })
        assertEquals("/t/json", server.takeRequest().path)
        assertEquals("/t/json?since=a", server.takeRequest().path)
    }

    @Test
    fun resumesFromTheFirstOpenWhenNoMessageCame() = runBlocking {
        server.enqueue(stream(open(time = 1234)))
        server.enqueue(stream(open("o2"), msg("a")))
        withTimeout(10_000) { ntfy.subscribe(listOf("t"), options = fast).take(3).toList() }
        server.takeRequest()
        assertEquals("/t/json?since=1234", server.takeRequest().path)
    }

    @Test
    fun uncachedMessagesResumeByTime() = runBlocking {
        server.enqueue(stream(open(), msg("a", time = 555, expires = false)))
        server.enqueue(stream(open("o2"), msg("b")))
        withTimeout(10_000) { ntfy.subscribe(listOf("t"), options = fast).take(4).toList() }
        server.takeRequest()
        assertEquals("/t/json?since=555", server.takeRequest().path)
    }

    @Test
    fun durationIsPinnedToAFixedTime() = runBlocking {
        server.enqueue(stream(open()))
        server.enqueue(stream(open("o2")))
        val before = System.currentTimeMillis() / 1000
        withTimeout(10_000) { ntfy.subscribe(listOf("t"), since = Since.Duration(600), options = fast).take(2).toList() }
        val first = server.takeRequest().path!!
        val second = server.takeRequest().path!!
        val t = first.substringAfter("since=").toLong()
        assertTrue(t in (before - 601)..(before - 599), first)
        assertEquals(first, second)
    }

    @Test
    fun authErrorsEndTheFlowWithoutRetrying() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"code":40101,"http":401,"error":"unauthorized"}"""))
        server.enqueue(stream(open()))
        val e = assertThrows<NtfyException.Server> {
            runBlocking { withTimeout(10_000) { ntfy.subscribe(listOf("t"), options = fast).toList() } }
        }
        assertEquals(40101, e.code)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun serverErrorsAreRetried() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(502).setBody("<html>bad gateway</html>"))
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(stream(open()))
        val e = withTimeout(10_000) { ntfy.subscribe(listOf("t"), options = fast).first() }
        assertEquals("o", e.id)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun droppedConnectionsAreRetried() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(stream(open()))
        val e = withTimeout(10_000) { ntfy.subscribe(listOf("t"), options = fast).first() }
        assertEquals("o", e.id)
    }

    @Test
    fun garbageEndsTheFlow() {
        server.enqueue(stream(open(), "<html>please log in</html>"))
        assertThrows<NtfyException.InvalidResponse> {
            runBlocking { withTimeout(10_000) { ntfy.subscribe(listOf("t"), options = fast).toList() } }
        }
    }

    @Test
    fun aHugeLineEndsTheFlow() {
        server.enqueue(MockResponse().setBody("x".repeat(5 * 1024 * 1024)))
        assertThrows<NtfyException.InvalidResponse> {
            runBlocking { withTimeout(20_000) { ntfy.subscribe(listOf("t"), options = fast).toList() } }
        }
    }

    @Test
    fun splitLinesAndAnUnterminatedLastLine() = runBlocking {
        val body = open() + "\r\n" + msg("a") + "\n   \n" + msg("b")
        server.enqueue(MockResponse().setBody(body).throttleBody(7, 5, TimeUnit.MILLISECONDS))
        val events = withTimeout(10_000) {
            ntfy.subscribe(listOf("t"), options = SubscribeOptions(reconnect = false)).toList()
        }
        assertEquals(listOf("o", "a", "b"), events.map { it.id })
    }

    @Test
    fun idleConnectionsAreReplaced() = runBlocking {
        server.enqueue(stream(open()).setBodyDelay(30, TimeUnit.SECONDS))
        server.enqueue(stream(open("o2")))
        val opts = SubscribeOptions(initialDelayMillis = 10, maxDelayMillis = 50, idleTimeoutMillis = 300)
        val e = withTimeout(10_000) { ntfy.subscribe(listOf("t"), options = opts).first() }
        assertEquals("o2", e.id)
    }

    @Test
    fun keepalivesHoldOffTheIdleTimeout() = runBlocking {
        // A keepalive every 100 ms keeps a 400 ms idle timeout from firing for well over a second.
        val lines = listOf(open()) + List(14) { keepalive() } + msg("late")
        server.enqueue(stream(*lines.toTypedArray()).throttleBody(keepalive().length + 1L, 100, TimeUnit.MILLISECONDS))
        val opts = SubscribeOptions(reconnect = false, idleTimeoutMillis = 400)
        val events = withTimeout(10_000) { ntfy.subscribe(listOf("t"), options = opts).toList() }
        assertEquals(listOf("o", "late"), events.map { it.id })
        assertEquals(1, server.requestCount)
    }

    @Test
    fun cancellingTheCollectorStopsTheConnection() = runBlocking {
        // The open line arrives at once, then the body stalls for a minute, so first() has to cancel the read.
        server.enqueue(
            MockResponse().setBody(open() + "\n" + " ".repeat(10_000))
                .throttleBody(open().length + 1L, 60, TimeUnit.SECONDS),
        )
        val started = System.nanoTime()
        val e = withTimeout(10_000) { ntfy.subscribe(listOf("t"), options = SubscribeOptions(reconnect = false)).first() }
        assertEquals("o", e.id)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
    }
}
