package io.github.happyx94.ntfy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.random.Random

class ModelTest {
    @Test
    fun jsonRoundTrip() {
        val text = """{"a":[1,-2.5,true,false,null,"x\"\\\/\n\u00e9\ud83d\ude00"],"b":{},"c":[],"d":1e3}"""
        @Suppress("UNCHECKED_CAST")
        val m = Json.parse(text) as Map<String, Any?>
        assertEquals(listOf(1L, -2.5, true, false, null, "x\"\\/\n\u00e9\ud83d\ude00"), m["a"])
        assertEquals(1000.0, m["d"])
        assertEquals("""{"a":"q\"\n\u0001","b":[1,2]}""", Json.write(mapOf("b" to listOf(1, 2), "a" to "q\"\n\u0001")))
    }

    @Test
    fun jsonRejectsBadInput() {
        for (bad in listOf("", "{", "[1,]", "{\"a\"}", "tru", "01", "1.", "\"\u0001\"", "{} x", "\"\\x\"")) {
            assertThrows<IllegalArgumentException>(bad) { Json.parse(bad) }
        }
        assertThrows<IllegalArgumentException> { Json.parse("[".repeat(100) + "]".repeat(100)) }
    }

    @Test
    fun messageJsonBody() {
        val m = Message(
            "alerts", message = "disk 91%", title = "nas", priority = Priority.HIGH, tags = listOf("warning"),
            click = "https://example.com", markdown = true, sequenceId = "disk-1", cache = false, firebase = false,
            actions = listOf(Action.View("Open", "https://example.com/x", clear = true)),
        )
        assertEquals(
            """{"actions":[{"action":"view","clear":true,"label":"Open","url":"https://example.com/x"}],""" +
                """"cache":"no","click":"https://example.com","firebase":"no","markdown":true,"message":"disk 91%",""" +
                """"priority":4,"sequence_id":"disk-1","tags":["warning"],"title":"nas","topic":"alerts"}""",
            m.jsonBody(),
        )
    }

    @Test
    fun headerFields() {
        val m = Message("t", title = "Hi", priority = Priority.MIN, tags = listOf("a", "b"), markdown = true, delay = "30m")
        assertEquals(
            listOf("X-Title" to "Hi", "X-Priority" to "1", "X-Tags" to "a,b", "X-Markdown" to "yes", "X-Delay" to "30m"),
            m.headerFields(),
        )
    }

    @Test
    fun headerValueEncoding() {
        assertEquals("plain text", headerValue("plain text"))
        assertEquals("=?UTF-8?B?w6k=?=", headerValue("\u00e9"))
        assertEquals("=?UTF-8?B?YQpi?=", headerValue("a\nb"))
        // A literal encoded-word marker is encoded too, so the server can't misread it.
        assertTrue(headerValue("=?x").startsWith("=?UTF-8?B?"))
    }

    @Test
    fun actionsRoundTrip() {
        val actions = listOf(
            Action.View("V", "https://a", clear = true),
            Action.Http("H", "https://b", method = "PUT", headers = mapOf("X-A" to "1"), body = "{}"),
            Action.Broadcast("B", intent = "io.x", extras = mapOf("k" to "v")),
            Action.Copy("C", "123"),
        )
        for (a in actions) assertEquals(a, Action.fromJson(a.toJson()))
        val other = Action.fromJson(mapOf("action" to "dance", "label" to "D", "speed" to 3L, "clear" to true))
        assertEquals(Action.Other("dance", "D", mapOf("speed" to "3", "clear" to "true")), other)
        assertTrue(other.clear)
        assertThrows<IllegalArgumentException> { other.toJson() }
        // A view without a url can't be a view.
        assertTrue(Action.fromJson(mapOf("action" to "view", "label" to "x")) is Action.Other)
    }

    @Test
    fun eventDecodingIsLenient() {
        val e = Event.parse(
            """{"id":"abc","time":1700000000,"expires":1700003600,"event":"message","topic":"t","message":"m",""" +
                """"tags":["a",1],"priority":9,"actions":[{"action":"copy","label":"c","value":"v"},"junk"],""" +
                """"attachment":{"name":"f.txt","url":"https://x/f","type":"text/plain","size":12,"expires":1},""" +
                """"content_type":"text/markdown","new_field":{"x":1}}""",
        )
        assertEquals("abc", e.id)
        assertEquals(1700000000L, e.time)
        assertEquals(listOf("a"), e.tags)
        assertNull(e.priority)
        assertEquals(listOf<Action>(Action.Copy("c", "v")), e.actions)
        assertEquals(12L, e.attachment?.size)
        assertTrue(e.isMessage)
        assertTrue(e.isMarkdown)

        val odd = Event.parse("""{"event":"something_new","time":"soon"}""")
        assertEquals(EventType.of("something_new"), odd.event)
        assertEquals("something_new", odd.event.value)
        assertEquals(0L, odd.time)
        assertFalse(odd.isMessage)

        assertThrows<NtfyException.InvalidResponse> { Event.parse("<html>") }
        assertThrows<NtfyException.InvalidResponse> { Event.parse("[1]") }
    }

    @Test
    fun priorities() {
        assertEquals(Priority.MAX, Priority.URGENT)
        assertEquals(Priority.HIGH, Priority.of(4))
        assertNull(Priority.of(0))
    }

    @Test
    fun sinceAndFilter() {
        assertEquals("all", Since.All.value)
        assertEquals("latest", Since.Latest.value)
        assertEquals("abc", Since.Id("abc").value)
        assertEquals("1700000000", Since.Time(1700000000).value)
        assertEquals("90s", Since.Duration(90).value)
        assertEquals("0s", Since.Duration(-5).value)
        assertEquals(
            listOf("message" to "a;b", "priority" to "4,5", "tags" to "x,y"),
            Filter(message = "a;b", priorities = listOf(Priority.HIGH, Priority.MAX), tags = listOf("x", "y")).queryItems(),
        )
    }

    @Test
    fun names() {
        assertTrue(validName("a-B_9"))
        assertTrue(validName("x".repeat(64)))
        assertFalse(validName("x".repeat(65)))
        assertFalse(validName(""))
        assertFalse(validName("a/b"))
        assertFalse(validName("\u00e9"))
    }

    @Test
    fun serverErrors() {
        val e = NtfyException.from(403, """{"code":40301,"http":403,"error":"forbidden","link":"https://ntfy.sh/docs"}""")
        assertEquals(403, e.status)
        assertEquals(40301, e.code)
        assertEquals("forbidden", e.error)
        assertEquals("https://ntfy.sh/docs", e.link)
        assertFalse(e.isTransient)
        val html = NtfyException.from(502, "<html>" + "x".repeat(1000))
        assertEquals(300, html.error.length)
        assertTrue(html.isTransient)
        assertEquals("HTTP 429", NtfyException.from(429, "  ").error)
        assertTrue(NtfyException.from(408, "").isTransient)
    }

    @Test
    fun subscriptionStateResumesAndDedupes() {
        val s = SubscriptionState(null)
        val open = Event.parse("""{"id":"o","time":100,"event":"open","topic":"t"}""")
        assertEquals(open, s.accept(open, false))
        assertEquals(Since.Time(100), s.cursor)
        val m1 = Event.parse("""{"id":"m1","time":101,"expires":200,"event":"message","topic":"t"}""")
        assertEquals(m1, s.accept(m1, false))
        assertEquals(Since.Id("m1"), s.cursor)
        assertNull(s.accept(m1, false))
        val uncached = Event.parse("""{"id":"m2","time":102,"event":"message","topic":"t"}""")
        s.accept(uncached, false)
        assertEquals(Since.Time(102), s.cursor)
        val ka = Event.parse("""{"id":"k","time":103,"event":"keepalive","topic":"t"}""")
        assertNull(s.accept(ka, false))
        assertEquals(ka, s.accept(ka, true))
        // A second open keeps the cursor.
        s.accept(Event.parse("""{"id":"o2","time":500,"event":"open","topic":"t"}"""), false)
        assertEquals(Since.Time(102), s.cursor)
        assertEquals(2, s.messagesThisConnection)
    }

    @Test
    fun dedupeWindowIsBounded() {
        val s = SubscriptionState(null)
        repeat(600) { s.accept(Event.parse("""{"id":"m$it","time":1,"expires":2,"event":"message"}"""), false) }
        // The oldest ids fell out of the window, the newest are still remembered.
        assertTrue(s.accept(Event.parse("""{"id":"m0","time":1,"expires":2,"event":"message"}"""), false) != null)
        assertNull(s.accept(Event.parse("""{"id":"m599","time":1,"expires":2,"event":"message"}"""), false))
    }

    @Test
    fun backoffStaysInBounds() {
        val o = SubscribeOptions(initialDelayMillis = 1000, maxDelayMillis = 60_000)
        for (f in 0..40) {
            val d = backoffMillis(o, f, Random(f))
            val base = minOf(60_000.0, 1000.0 * Math.pow(2.0, minOf(f, 30).toDouble()))
            assertTrue(d >= (base * 0.5).toLong() && d <= base.toLong(), "failures=$f delay=$d")
        }
        assertTrue(backoffMillis(SubscribeOptions(maxDelayMillis = Long.MAX_VALUE), 30) <= 86_400_000)
        assertThrows<IllegalArgumentException> { SubscribeOptions(idleTimeoutMillis = 0) }
    }

    @Test
    fun queryEncoding() {
        assertEquals("a%3Bb%2Bc%20d,e~", NtfyClient.encodeQueryValue("a;b+c d,e~"))
        assertEquals("%C3%A9", NtfyClient.encodeQueryValue("\u00e9"))
    }

    @Test
    fun serverConfigReadsTermsDates() {
        @Suppress("UNCHECKED_CAST")
        fun cfg(text: String) = ServerConfig.fromJson(Json.parse(text) as Map<String, Any?>)
        val c = cfg("""{"enable_login":true,"terms_url":"https://example.com/terms","terms_last_updated":1798000000,"terms_accept_deadline":1799000000}""")
        assertTrue(c.enableLogin)
        assertFalse(c.enableSignup)
        assertEquals("https://example.com/terms", c.termsUrl)
        assertEquals(1_798_000_000L, c.termsLastUpdated)
        assertEquals(1_799_000_000L, c.termsAcceptDeadline)
        val unset = cfg("""{"terms_url":"","terms_last_updated":0,"terms_accept_deadline":0}""")
        assertNull(unset.termsUrl)
        assertNull(unset.termsLastUpdated)
        assertNull(unset.termsAcceptDeadline)
        assertEquals(ServerConfig(), cfg("{}"))
    }

    @Test
    fun accountReadsTermsAccepted() {
        @Suppress("UNCHECKED_CAST")
        fun account(text: String) = Account.fromJson(Json.parse(text) as Map<String, Any?>)
        assertEquals(Account("kim", "user", 1_798_000_100L), account("""{"username":"kim","role":"user","terms_accepted":1798000100}"""))
        assertNull(account("""{"username":"kim","role":"user"}""").termsAccepted)
        assertNull(account("""{"username":"kim","role":"user","terms_accepted":0}""").termsAccepted)
        assertTrue(account("""{"username":"*","role":"anonymous"}""").isAnonymous)
        assertThrows<NtfyException.InvalidResponse> { account("""{"role":"user"}""") }
    }

    @Test
    fun mustAcceptTerms() {
        val updated = 1_798_000_000L
        val cfg = ServerConfig(termsUrl = "https://example.com/terms", termsLastUpdated = updated)
        val noChange = ServerConfig(termsUrl = "https://example.com/terms")

        val never = Account("kim", "user")
        assertTrue(never.mustAcceptTerms(cfg))
        assertFalse(never.mustAcceptTerms(noChange), "nothing to accept without terms_last_updated")
        assertTrue(Account("kim", "user", updated - 1).mustAcceptTerms(cfg))
        // The same second counts as not yet, since the server keeps finer times than it reports.
        assertTrue(Account("kim", "user", updated).mustAcceptTerms(cfg))
        assertFalse(Account("kim", "user", updated + 1).mustAcceptTerms(cfg))

        assertFalse(Account("root", "admin").mustAcceptTerms(cfg), "admins are exempt")
        assertFalse(Account("*", "anonymous").mustAcceptTerms(cfg))
    }
}
