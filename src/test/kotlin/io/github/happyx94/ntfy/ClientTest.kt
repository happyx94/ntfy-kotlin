package io.github.happyx94.ntfy

import kotlinx.coroutines.runBlocking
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
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class ClientTest {
    private lateinit var server: MockWebServer
    private lateinit var ntfy: NtfyClient

    private val stored = """{"id":"x1","time":1700000000,"expires":1700043200,"event":"message","topic":"t","message":"hi"}"""

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        ntfy = NtfyClient(server.url("/").toString(), auth = NtfyClient.Auth.Token("tk_secret"), headers = mapOf("X-Proxy" to "p1"))
    }

    @AfterEach
    fun tearDown() {
        ntfy.close()
        // A test that stalls a response on purpose leaves MockWebServer slow to stop; that is not a failure.
        runCatching { server.shutdown() }
    }

    private fun ok(body: String = stored) = MockResponse().setBody(body).setHeader("Content-Type", "application/json")

    @Test
    fun publishJson() = runBlocking {
        server.enqueue(ok())
        val e = ntfy.publish(Message("t", message = "hi", title = "T\u00e9", priority = Priority.LOW))
        assertEquals("x1", e.id)
        val r = server.takeRequest()
        assertEquals("POST", r.method)
        assertEquals("/", r.path)
        assertEquals("Bearer tk_secret", r.getHeader("Authorization"))
        assertEquals("p1", r.getHeader("X-Proxy"))
        assertTrue(r.getHeader("Content-Type")!!.startsWith("application/json"))
        assertEquals("{\"message\":\"hi\",\"priority\":2,\"title\":\"T\u00e9\",\"topic\":\"t\"}", r.body.readUtf8())
    }

    @Test
    fun publishHeaders() = runBlocking {
        server.enqueue(ok())
        ntfy.publish(Message("t", message = "line1\nline2 \u00e9", title = "Caf\u00e9", tags = listOf("a")), NtfyClient.PublishMode.HEADERS)
        val r = server.takeRequest()
        assertEquals("/t", r.path)
        assertEquals("line1\nline2 \u00e9", r.body.readUtf8())
        assertEquals("=?UTF-8?B?Q2Fmw6k=?=", r.getHeader("X-Title"))
        assertEquals("a", r.getHeader("X-Tags"))
        assertTrue(r.getHeader("Content-Type")!!.startsWith("text/plain"))
    }

    @Test
    fun publishTextShortcut() = runBlocking {
        server.enqueue(ok())
        ntfy.publish("t", "hello")
        assertEquals("""{"message":"hello","topic":"t"}""", server.takeRequest().body.readUtf8())
    }

    @Test
    fun uploadDefaultsToAFileName() = runBlocking {
        server.enqueue(ok())
        ntfy.publish(Message("t", message = "see file"), "tiny".toByteArray())
        val r = server.takeRequest()
        assertEquals("PUT", r.method)
        assertEquals("/t", r.path)
        assertEquals("attachment", r.getHeader("X-Filename"))
        assertEquals("see file", r.getHeader("X-Message"))
        assertEquals("tiny", r.body.readUtf8())
    }

    @Test
    fun uploadFileUsesItsName() = runBlocking {
        val dir = Files.createTempDirectory("ntfy")
        val f = File(dir.toFile(), "report.csv").apply { writeText("a,b\n") }
        try {
            server.enqueue(ok())
            ntfy.publish(Message("t"), f)
            val r = server.takeRequest()
            assertEquals("report.csv", r.getHeader("X-Filename"))
            assertNull(r.getHeader("X-Message"))
            assertEquals("a,b\n", r.body.readUtf8())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun badMessagesFailBeforeSending() = runBlocking {
        assertThrows<IllegalArgumentException> { runBlocking { ntfy.publish(Message("t", filename = "x.txt")) } }
        assertThrows<IllegalArgumentException> {
            runBlocking { ntfy.publish(Message("t", attach = "https://x/f"), ByteArray(1)) }
        }
        assertThrows<IllegalArgumentException> { runBlocking { ntfy.publish(Message("bad topic")) } }
        assertThrows<IllegalArgumentException> { runBlocking { ntfy.publish(Message("t", sequenceId = "a/b")) } }
        assertThrows<IllegalArgumentException> {
            runBlocking { ntfy.publish(Message("t", actions = listOf(Action.Other("x", "y", emptyMap())))) }
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun clearAndDelete() = runBlocking {
        server.enqueue(ok("{}"))
        server.enqueue(ok("{}"))
        ntfy.clear("t", "seq-1")
        ntfy.delete("t", "seq-1")
        val a = server.takeRequest()
        assertEquals("PUT /t/seq-1/clear", "${a.method} ${a.path}")
        val b = server.takeRequest()
        assertEquals("DELETE /t/seq-1", "${b.method} ${b.path}")
    }

    @Test
    fun pollParsesAndEncodesTheQuery() = runBlocking {
        server.enqueue(
            ok(
                """{"id":"o","time":1,"event":"open","topic":"a,b"}""" + "\n\n" + stored + "\r\n" +
                    """{"id":"k","time":2,"event":"keepalive","topic":"a"}""" + "\n",
            ),
        )
        val events = ntfy.poll(
            listOf("a", "b"), since = Since.Id("x0"), scheduled = true,
            filter = Filter(message = "a;b c+d", priorities = listOf(Priority.HIGH)),
        )
        assertEquals(listOf("x1"), events.map { it.id })
        val r = server.takeRequest()
        assertEquals("/a,b/json?poll=1&since=x0&message=a%3Bb%20c%2Bd&priority=4&scheduled=1", r.path)
    }

    @Test
    fun pollRejectsAGarbageBody() {
        server.enqueue(ok("<html>captive portal</html>"))
        assertThrows<NtfyException.InvalidResponse> { runBlocking { ntfy.poll("t") } }
    }

    @Test
    fun serverErrorsAreTyped() {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"code":40301,"http":403,"error":"forbidden"}"""))
        val e = assertThrows<NtfyException.Server> { runBlocking { ntfy.publish("t", "x") } }
        assertEquals(40301, e.code)
        assertFalse(e.message!!.contains("tk_secret"))
    }

    @Test
    fun publishNeedsAMessageObject() {
        server.enqueue(ok("ok"))
        assertThrows<NtfyException.InvalidResponse> { runBlocking { ntfy.publish("t", "x") } }
    }

    @Test
    fun basePathIsKept() = runBlocking {
        val c = NtfyClient(server.url("/ntfy/").toString())
        try {
            server.enqueue(ok())
            server.enqueue(ok())
            c.publish("t", "x")
            c.publish(Message("t"), NtfyClient.PublishMode.HEADERS)
            assertEquals("/ntfy/", server.takeRequest().path)
            val r = server.takeRequest()
            assertEquals("/ntfy/t", r.path)
            assertNull(r.getHeader("Authorization"))
        } finally {
            c.close()
        }
    }

    @Test
    fun basicAuthUsesUtf8() = runBlocking {
        val c = NtfyClient(server.url("/").toString(), auth = NtfyClient.Auth.Basic("al", "p\u00e4ss"))
        try {
            server.enqueue(ok())
            c.publish("t", "x")
            assertEquals("Basic YWw6cMOkc3M=", server.takeRequest().getHeader("Authorization"))
        } finally {
            c.close()
        }
    }

    @Test
    fun constructorChecks() {
        for (bad in listOf("ftp://x", "not a url", "https://u:p@ntfy.sh", "https://ntfy.sh/?a=1", "https://ntfy.sh/#f")) {
            assertThrows<IllegalArgumentException>(bad) { NtfyClient(bad) }
        }
        val e = assertThrows<IllegalArgumentException> { NtfyClient(auth = NtfyClient.Auth.Token("tk_a\r\nX-Evil: 1")) }
        assertFalse(e.message!!.contains("tk_a"))
        assertThrows<IllegalArgumentException> { NtfyClient(auth = NtfyClient.Auth.Token("")) }
        assertThrows<IllegalArgumentException> { NtfyClient(auth = NtfyClient.Auth.Basic("a:b", "c")) }
        assertThrows<IllegalArgumentException> { NtfyClient(auth = NtfyClient.Auth.Basic("a", "c\n")) }
        val h = assertThrows<IllegalArgumentException> { NtfyClient(headers = mapOf("X-Key" to "s3cret\n")) }
        assertFalse(h.message!!.contains("s3cret"))
        assertThrows<IllegalArgumentException> { NtfyClient(headers = mapOf("X Key" to "v")) }
        assertThrows<IllegalArgumentException> { NtfyClient(headers = mapOf("X-Key" to "caf\u00e9")) }
        assertThrows<IllegalArgumentException> { ntfy.subscribe(emptyList()) }
        assertThrows<IllegalArgumentException> { ntfy.subscribe("no spaces") }
    }

    @Test
    fun secretsStayOutOfToString() {
        assertEquals("Auth.Token(<redacted>)", NtfyClient.Auth.Token("tk_secret").toString())
        assertEquals("Auth.Basic(username=al, password=<redacted>)", NtfyClient.Auth.Basic("al", "pw").toString())
        assertFalse(ntfy.toString().contains("tk_secret"))
    }

    @Test
    fun cancellingCancelsTheRequest() = runBlocking {
        server.enqueue(ok().setHeadersDelay(10, TimeUnit.SECONDS))
        val started = System.nanoTime()
        val r = kotlinx.coroutines.withTimeoutOrNull(300) { ntfy.publish("t", "x") }
        assertNull(r)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
    }

    @Test
    fun acceptTermsPostsWithNoBody() = runBlocking {
        server.enqueue(ok("""{"success":true}"""))
        ntfy.acceptTerms()
        val r = server.takeRequest()
        assertEquals("POST", r.method)
        assertEquals("/v1/account/terms", r.path)
        assertEquals("Bearer tk_secret", r.getHeader("Authorization"))
        assertEquals(0L, r.bodySize)
    }

    @Test
    fun serverConfigAndAccount() = runBlocking {
        server.enqueue(ok("""{"enable_login":true,"terms_url":"https://example.com/terms","terms_last_updated":1798000000}"""))
        server.enqueue(ok("""{"username":"kim","role":"user","terms_accepted":1798000100}"""))
        val cfg = ntfy.serverConfig()
        val me = ntfy.account()
        assertEquals("/v1/config", server.takeRequest().path)
        assertEquals("/v1/account", server.takeRequest().path)
        assertEquals(1_798_000_000L, cfg.termsLastUpdated)
        assertEquals(1_798_000_100L, me.termsAccepted)
        assertFalse(me.mustAcceptTerms(cfg))

        server.enqueue(ok("[]"))
        assertThrows<NtfyException.InvalidResponse> { runBlocking { ntfy.account() } }
        Unit
    }

    @Test
    fun termsNotAcceptedError() = runBlocking {
        val body = """{"code":40303,"http":403,"error":"forbidden: please accept the Terms of Service in the web app, or via POST /v1/account/terms, to continue using the service","link":"https://example.com/terms"}"""
        server.enqueue(MockResponse().setResponseCode(403).setBody(body))
        val e = assertThrows<NtfyException.Server> { runBlocking { ntfy.publish("t", "hi") } }
        assertTrue(e.isTermsNotAccepted)
        assertEquals(40303, e.code)
        assertFalse(e.isTransient)
        assertEquals("https://example.com/terms", e.link)
        assertFalse(NtfyException.Server(403, 40301, "forbidden", null).isTermsNotAccepted)
        assertFalse(NtfyException.Server(403, null, "forbidden", null).isTermsNotAccepted)
    }
}
