package io.github.happyx94.ntfy

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.ProtocolException

class RedirectTest {
    private lateinit var a: MockWebServer
    private lateinit var b: MockWebServer
    private val stored = """{"id":"x1","time":1,"expires":2,"event":"message","topic":"t"}"""

    @BeforeEach
    fun setUp() {
        a = MockWebServer().apply { start() }
        b = MockWebServer().apply { start() }
    }

    @AfterEach
    fun tearDown() {
        a.shutdown()
        b.shutdown()
    }

    private fun client(httpClient: OkHttpClient? = null) = NtfyClient(
        a.url("/").toString(), auth = NtfyClient.Auth.Token("tk_secret"), headers = mapOf("X-Proxy-Key" to "pk"),
        httpClient = httpClient,
    )

    private fun redirect(code: Int, to: String) = MockResponse().setResponseCode(code).setHeader("Location", to)

    @Test
    fun crossOriginRedirectDropsCredentials() = runBlocking {
        a.enqueue(redirect(307, b.url("/t").toString()))
        b.enqueue(MockResponse().setBody(stored))
        client().use { it.publish(Message("t", message = "x"), NtfyClient.PublishMode.HEADERS) }
        val first = a.takeRequest()
        assertEquals("Bearer tk_secret", first.getHeader("Authorization"))
        val second = b.takeRequest()
        assertEquals("POST", second.method)
        assertEquals("x", second.body.readUtf8())
        assertNull(second.getHeader("Authorization"))
        assertNull(second.getHeader("X-Proxy-Key"))
    }

    @Test
    fun otherHostNameCountsAsCrossOrigin() = runBlocking {
        // Same port, different host name: 127.0.0.1 vs localhost.
        val sameServerOtherName = a.url("/t").newBuilder().host(if (a.hostName == "localhost") "127.0.0.1" else "localhost").build()
        a.enqueue(redirect(302, sameServerOtherName.toString()))
        a.enqueue(MockResponse().setBody(""))
        client().use { it.poll("t") }
        a.takeRequest()
        assertNull(a.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun sameOriginRedirectKeepsCredentials() = runBlocking {
        a.enqueue(redirect(308, "/elsewhere"))
        a.enqueue(MockResponse().setBody(stored))
        client().use { it.publish("t", "x") }
        a.takeRequest()
        val second = a.takeRequest()
        assertEquals("/elsewhere", second.path)
        assertEquals("Bearer tk_secret", second.getHeader("Authorization"))
        assertEquals("pk", second.getHeader("X-Proxy-Key"))
        assertEquals("POST", second.method)
    }

    @Test
    fun seeOtherTurnsAPostIntoAGet() = runBlocking {
        a.enqueue(redirect(303, "/t/json"))
        a.enqueue(MockResponse().setBody(stored))
        client().use { it.publish("t", "x") }
        a.takeRequest()
        val second = a.takeRequest()
        assertEquals("GET", second.method)
        assertEquals(0L, second.bodySize)
        assertNull(second.getHeader("Content-Type"))
    }

    @Test
    fun credentialsStayDroppedForTheRestOfTheChain() = runBlocking {
        a.enqueue(redirect(302, b.url("/hop").toString()))
        b.enqueue(redirect(302, a.url("/back").toString()))
        a.enqueue(MockResponse().setBody(""))
        client().use { it.poll("t") }
        a.takeRequest()
        b.takeRequest()
        assertNull(a.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun aClientYouPassInIsHardenedToo() = runBlocking {
        val mine = OkHttpClient.Builder().followRedirects(true).build()
        a.enqueue(redirect(302, b.url("/t/json").toString()))
        b.enqueue(MockResponse().setBody(""))
        val c = client(mine)
        c.poll("t")
        c.close()
        a.takeRequest()
        assertNull(b.takeRequest().getHeader("X-Proxy-Key"))
        // Closing the ntfy client leaves a client you passed in working.
        assertFalse(mine.dispatcher.executorService.isShutdown)
    }

    @Test
    fun tooManyRedirects() {
        repeat(25) { a.enqueue(redirect(302, "/loop")) }
        assertThrows<ProtocolException> { runBlocking { client().use { it.poll("t") } } }
    }

    @Test
    fun nonHttpLocationIsHandedBack() {
        a.enqueue(redirect(302, "ntfy://somewhere"))
        val e = assertThrows<NtfyException.Server> { runBlocking { client().use { it.poll("t") } } }
        assertEquals(302, e.status)
    }

    @Test
    fun subscribeRedirectDropsCredentials() = runBlocking {
        a.enqueue(redirect(302, b.url("/t/json").toString()))
        b.enqueue(MockResponse().setBody("""{"id":"o","time":1,"event":"open","topic":"t"}""" + "\n"))
        val events = client().use { c ->
            withTimeout(10_000) { c.subscribe(listOf("t"), options = SubscribeOptions(reconnect = false)).toList() }
        }
        assertEquals(listOf("o"), events.map { it.id })
        a.takeRequest()
        val r = b.takeRequest()
        assertNull(r.getHeader("Authorization"))
        assertNull(r.getHeader("X-Proxy-Key"))
    }

    @Test
    fun originRules() {
        fun ok(from: String, to: String) =
            CredentialStrippingRedirectInterceptor.allowsCredentials(from.toHttpUrl(), to.toHttpUrl())
        assertTrue(ok("https://ntfy.example.com/a", "https://NTFY.example.com/b"))
        assertTrue(ok("http://ntfy.example.com/", "https://ntfy.example.com/"))
        assertFalse(ok("https://ntfy.example.com/", "http://ntfy.example.com/"))
        assertFalse(ok("http://ntfy.example.com:8080/", "https://ntfy.example.com/"))
        assertFalse(ok("https://ntfy.example.com/", "https://ntfy.example.com:8443/"))
        assertFalse(ok("https://ntfy.example.com/", "https://evil.example.com/"))
        val i = CredentialStrippingRedirectInterceptor(listOf("x-proxy-key", "Authorization"))
        assertEquals(listOf("Authorization", "Proxy-Authorization", "Cookie", "x-proxy-key"), i.sensitiveHeaders)
    }

    @Test
    fun firstEventArrivesThroughTheRedirectToo() = runBlocking {
        a.enqueue(redirect(307, "/t/json"))
        a.enqueue(MockResponse().setBody("""{"id":"o","time":1,"event":"open","topic":"t"}""" + "\n"))
        val e = client().use { c -> withTimeout(10_000) { c.subscribe("t").first() } }
        assertEquals("o", e.id)
    }
}
