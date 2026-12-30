package io.github.happyx94.ntfy

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import kotlin.math.abs

/**
 * Runs against a real ntfy server when NTFY_URL is set (CI starts one with scripts/start_ntfy.sh). With
 * NTFY_REQUIRED=1 a missing server fails the run instead of skipping it.
 */
class IntegrationTest {
    private val url = System.getenv("NTFY_URL").orEmpty()
    private lateinit var ntfy: NtfyClient

    private fun env(name: String): String = System.getenv(name).orEmpty()

    private fun topic() = "kt-" + UUID.randomUUID().toString().replace("-", "").take(16)

    @BeforeEach
    fun setUp() {
        if (env("NTFY_REQUIRED") == "1") check(url.isNotEmpty()) { "NTFY_URL is not set" }
        assumeTrue(url.isNotEmpty(), "NTFY_URL not set")
        ntfy = NtfyClient(url)
    }

    @AfterEach
    fun tearDown() {
        if (::ntfy.isInitialized) ntfy.close()
    }

    @Test
    fun publishJsonAndPollItBack() = runBlocking {
        val t = topic()
        val sent = ntfy.publish(
            Message(
                t, message = "disk at 91%", title = "nas", priority = Priority.HIGH, tags = listOf("warning", "cd"),
                click = "https://example.com/c", icon = "https://example.com/i.png",
                actions = listOf(
                    Action.View("Open", "https://example.com/v", clear = true),
                    Action.Http("Ack", "https://example.com/ack", method = "PUT", headers = mapOf("X-A" to "1"), body = "ok"),
                    Action.Copy("Copy", "abc123"),
                ),
            ),
        )
        assertTrue(sent.id.isNotEmpty())
        assertNotNull(sent.expires)
        val got = ntfy.poll(t).single()
        assertEquals(sent.id, got.id)
        assertEquals("disk at 91%", got.message)
        assertEquals("nas", got.title)
        assertEquals(Priority.HIGH, got.priority)
        assertEquals(listOf("warning", "cd"), got.tags)
        assertEquals("https://example.com/c", got.click)
        assertEquals(3, got.actions.size)
        val http = got.actions[1] as Action.Http
        assertEquals("PUT", http.method)
        assertEquals(mapOf("X-A" to "1"), http.headers)
        assertTrue(got.actions[0].clear)
        assertEquals("abc123", (got.actions[2] as Action.Copy).value)
    }

    @Test
    fun publishHeadersWithUnicodeAndNewlines() = runBlocking {
        val t = topic()
        ntfy.publish(
            Message(t, message = "line one\nline two \u00e9\u4e2d", title = "Caf\u00e9 \u2615", tags = listOf("tada"), markdown = true),
            NtfyClient.PublishMode.HEADERS,
        )
        val got = ntfy.poll(t).single()
        assertEquals("line one\nline two \u00e9\u4e2d", got.message)
        assertEquals("Caf\u00e9 \u2615", got.title)
        assertTrue(got.isMarkdown)
    }

    @Test
    fun auth() = runBlocking {
        val protected = env("NTFY_PROTECTED_TOPIC")
        assumeTrue(protected.isNotEmpty(), "no protected topic configured")
        val denied = assertThrows<NtfyException.Server> { runBlocking { ntfy.publish(protected, "nope") } }
        assertEquals(403, denied.status)
        NtfyClient(url, auth = NtfyClient.Auth.Token(env("NTFY_TOKEN"))).use { it.publish(protected, "by token") }
        NtfyClient(url, auth = NtfyClient.Auth.Basic(env("NTFY_USER"), env("NTFY_PASS"))).use { c ->
            c.publish(protected, "by password")
            val texts = c.poll(protected, Since.All).map { it.message }
            assertTrue(texts.containsAll(listOf("by token", "by password")), texts.toString())
        }
        val wrong = assertThrows<NtfyException.Server> {
            runBlocking { NtfyClient(url, auth = NtfyClient.Auth.Basic(env("NTFY_USER"), "wrong")).use { it.poll(protected) } }
        }
        assertEquals(401, wrong.status)
    }

    @Test
    fun attachmentUploadAndDownload() = runBlocking {
        val t = topic()
        val data = ByteArray(50_000) { (it * 31 % 251).toByte() }
        val sent = ntfy.publish(Message(t, message = "here", title = "file"), data, "blob.bin")
        val a = sent.attachment ?: error("no attachment")
        assertEquals("blob.bin", a.name)
        assertEquals(50_000L, a.size)
        val bytes = OkHttpClient().newCall(Request.Builder().url(a.url!!).build()).execute().use { it.body!!.bytes() }
        assertArrayEquals(data, bytes)
        assertEquals("here", ntfy.poll(t).single().message)
    }

    @Test
    fun textAttachmentWithoutFilenameStaysAFile() = runBlocking {
        val t = topic()
        val sent = ntfy.publish(Message(t, message = "log attached"), "short text".toByteArray())
        assertEquals("attachment", sent.attachment?.name)
        assertEquals("log attached", sent.message)
    }

    @Test
    fun subscribeGetsLiveMessages() = runBlocking {
        val t = topic()
        withTimeout(20_000) {
            val opened = kotlinx.coroutines.CompletableDeferred<Unit>()
            val got = async {
                ntfy.subscribe(listOf(t)).onEach { if (it.event == EventType.OPEN) opened.complete(Unit) }
                    .filter { it.isMessage }.first()
            }
            opened.await()
            ntfy.publish(t, "live one")
            assertEquals("live one", got.await().message)
        }
    }

    @Test
    fun pollSinceIdAndFilters() = runBlocking {
        val t = topic()
        val first = ntfy.publish(Message(t, message = "one", priority = Priority.LOW))
        delay(1_100)
        ntfy.publish(Message(t, message = "two", priority = Priority.HIGH, tags = listOf("x")))
        assertEquals(listOf("two"), ntfy.poll(t, Since.Id(first.id)).map { it.message })
        assertEquals(listOf("two"), ntfy.poll(listOf(t), filter = Filter(priorities = listOf(Priority.HIGH))).map { it.message })
        assertEquals(listOf("two"), ntfy.poll(listOf(t), filter = Filter(tags = listOf("x"))).map { it.message })
        assertEquals(listOf("one", "two"), ntfy.poll(t, Since.All).map { it.message })
    }

    @Test
    fun sequencesClearAndDelete() = runBlocking {
        val t = topic()
        ntfy.publish(Message(t, message = "v1", sequenceId = "job-1"))
        val v2 = ntfy.publish(Message(t, message = "v2", sequenceId = "job-1"))
        assertEquals("job-1", v2.sequenceId)
        ntfy.clear(t, "job-1")
        ntfy.delete(t, "job-1")
        val kinds = ntfy.poll(t, Since.All).map { it.event }
        assertTrue(kinds.contains(EventType.MESSAGE), kinds.toString())
    }

    @Test
    fun scheduledMessagesShowUpOnlyWhenAskedFor() = runBlocking {
        val t = topic()
        ntfy.publish(Message(t, message = "later", delay = "1h"))
        assertEquals(0, ntfy.poll(t).size)
        assertEquals(listOf("later"), ntfy.poll(listOf(t), scheduled = true).map { it.message })
    }

    // The terms tests expect the servers start_ntfy.sh sets up, and two of them store an acceptance, so they pass
    // once per server start.

    @Test
    fun configShowsTheTerms() = runBlocking {
        assumeTerms()
        val cfg = ntfy.serverConfig()
        assertTrue(cfg.enableLogin)
        assertEquals("https://example.com/terms", cfg.termsUrl)
        // start_ntfy.sh sets 2026-01-01 and 2099-01-01 (UTC).
        assertEquals(1_767_225_600L, cfg.termsLastUpdated)
        assertEquals(4_070_908_800L, cfg.termsAcceptDeadline)
        assertTrue(ntfy.account().isAnonymous)
        assertFalse(ntfy.account().mustAcceptTerms(cfg))
    }

    @Test
    fun acceptTermsAfterTheyChanged() = runBlocking {
        assumeTerms()
        val user = env("NTFY_TERMS_USER")
        val cfg = ntfy.serverConfig()
        NtfyClient(url, auth = NtfyClient.Auth.Basic(user, env("NTFY_TERMS_PASS"))).use { c ->
            // Created on the command line, so the user never accepted anything. The deadline is far off, so
            // topics still work.
            var me = c.account()
            assertEquals(user, me.username)
            assertNull(me.termsAccepted)
            assertTrue(me.mustAcceptTerms(cfg))
            c.publish(topic(), "still allowed")

            c.acceptTerms()
            me = c.account()
            val accepted = me.termsAccepted ?: error("termsAccepted not set")
            assertTrue(abs(accepted - System.currentTimeMillis() / 1000) < 300, "accepted at $accepted")
            assertFalse(me.mustAcceptTerms(cfg))
            // Accepting again is fine.
            c.acceptTerms()
        }
        val anon = assertThrows<NtfyException.Server> { runBlocking { ntfy.acceptTerms() } }
        assertEquals(401, anon.status)
    }

    /** Against the second server from start_ntfy.sh, whose terms deadline has passed. */
    @Test
    fun lockedOutUntilTermsAccepted() = runBlocking {
        val lateUrl = env("NTFY_LATE_URL")
        if (env("NTFY_REQUIRED") == "1") check(lateUrl.isNotEmpty()) { "NTFY_LATE_URL must be set in CI" }
        assumeTrue(lateUrl.isNotEmpty(), "NTFY_LATE_URL not set")
        NtfyClient(lateUrl, auth = NtfyClient.Auth.Basic(env("NTFY_LATE_USER"), env("NTFY_LATE_PASS"))).use { late ->
            val t = topic()
            val cfg = late.serverConfig()
            assertNotNull(cfg.termsAcceptDeadline)
            assertTrue(late.account().mustAcceptTerms(cfg))
            // Admins keep their access past the deadline.
            NtfyClient(lateUrl, auth = NtfyClient.Auth.Basic(env("NTFY_LATE_ADMIN_USER"), env("NTFY_LATE_ADMIN_PASS"))).use {
                assertFalse(it.account().mustAcceptTerms(cfg))
                it.publish(t, "admin")
            }

            fun expectLocked(what: String, e: NtfyException.Server) {
                assertTrue(e.isTermsNotAccepted, "$what: $e")
                assertEquals(403, e.status, what)
                assertEquals("https://example.com/terms", e.link, what)
            }
            expectLocked("publish", assertThrows { runBlocking { late.publish(t, "before") } })
            expectLocked("poll", assertThrows { runBlocking { late.poll(t) } })
            // A new subscription ends on the 403 instead of reconnecting. An open one that the server closes at the
            // deadline gets the same 403 on its reconnect; that path takes server time and isn't tested here.
            expectLocked(
                "subscribe",
                assertThrows { runBlocking { withTimeout(20_000) { late.subscribe(t).collect {} } } },
            )

            late.acceptTerms()
            assertEquals("after", late.publish(t, "after").message)
            assertFalse(late.account().mustAcceptTerms(cfg))
        }
    }

    private fun assumeTerms() {
        val user = env("NTFY_TERMS_USER")
        if (env("NTFY_REQUIRED") == "1") check(user.isNotEmpty()) { "NTFY_TERMS_USER must be set in CI" }
        assumeTrue(user.isNotEmpty(), "NTFY_TERMS_USER not set")
    }
}
