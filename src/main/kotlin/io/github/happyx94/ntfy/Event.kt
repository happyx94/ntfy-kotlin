package io.github.happyx94.ntfy

/** The kind of event the server sent. Unknown kinds from newer servers keep their wire name. */
public class EventType private constructor(
    /** Wire name, for example `message` or `message_delete`. */
    public val value: String,
) {
    override fun equals(other: Any?): Boolean = other is EventType && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    public companion object {
        @JvmField public val OPEN: EventType = EventType("open")
        @JvmField public val KEEPALIVE: EventType = EventType("keepalive")
        @JvmField public val MESSAGE: EventType = EventType("message")
        @JvmField public val MESSAGE_DELETE: EventType = EventType("message_delete")
        @JvmField public val MESSAGE_CLEAR: EventType = EventType("message_clear")
        @JvmField public val POLL_REQUEST: EventType = EventType("poll_request")

        private val known = listOf(OPEN, KEEPALIVE, MESSAGE, MESSAGE_DELETE, MESSAGE_CLEAR, POLL_REQUEST)

        /** The type for a wire name. */
        @JvmStatic
        public fun of(value: String): EventType = known.firstOrNull { it.value == value } ?: EventType(value)
    }
}

/** A file attached to a message. */
public class Attachment(
    public val name: String,
    public val url: String?,
    /** MIME type; only set for files uploaded to the server. */
    public val type: String?,
    /** Size in bytes; only set for files uploaded to the server. */
    public val size: Long?,
    /** When the server deletes the file, in Unix seconds; only set for files uploaded to the server. */
    public val expires: Long?,
) {
    private fun fields() = listOf(name, url, type, size, expires)

    override fun equals(other: Any?): Boolean = other is Attachment && fields() == other.fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String = "Attachment(name=$name, type=$type, size=$size)"

    internal companion object {
        fun fromJson(m: Map<String, Any?>) =
            Attachment(m.str("name") ?: "", m.str("url"), m.str("type"), m.long("size"), m.long("expires"))
    }
}

/**
 * One message or control event, as returned by publish, poll and subscribe.
 * See [the JSON message format](https://docs.ntfy.sh/subscribe/api/#json-message-format).
 *
 * Times are Unix seconds, which keeps the library free of `java.time` on older Android versions.
 */
public class Event(
    public val id: String,
    /** When the message was published, in Unix seconds. */
    public val time: Long,
    /** When the server drops the message from its cache, in Unix seconds. Null for messages sent with cache off. */
    public val expires: Long?,
    public val event: EventType,
    /** Topic, or a comma-separated list of topics for `open` events on a multi-topic subscription. */
    public val topic: String,
    public val sequenceId: String?,
    public val message: String?,
    public val title: String?,
    public val tags: List<String>,
    public val priority: Priority?,
    public val click: String?,
    public val icon: String?,
    public val actions: List<Action>,
    public val attachment: Attachment?,
    /** `text/markdown` when the message was published as Markdown. */
    public val contentType: String?,
) {
    /** True for `message` events. */
    public val isMessage: Boolean get() = event == EventType.MESSAGE

    /** True if the message was published as Markdown. */
    public val isMarkdown: Boolean get() = contentType?.lowercase()?.startsWith("text/markdown") == true

    private fun fields(): List<Any?> = listOf(
        id, time, expires, event, topic, sequenceId, message, title, tags, priority, click, icon, actions,
        attachment, contentType,
    )

    override fun equals(other: Any?): Boolean = other is Event && fields() == other.fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String = "Event(id=$id, event=$event, topic=$topic, time=$time)"

    internal companion object {
        /** Lenient on purpose: a field a newer server adds or changes shouldn't break the stream. */
        fun fromJson(m: Map<String, Any?>): Event {
            @Suppress("UNCHECKED_CAST")
            val actions = (m["actions"] as? List<*>)?.mapNotNull { a ->
                (a as? Map<*, *>)?.let { Action.fromJson(it as Map<String, Any?>) }
            } ?: emptyList()
            return Event(
                id = m.str("id") ?: "",
                time = m.long("time") ?: 0,
                expires = m.long("expires"),
                event = EventType.of(m.str("event") ?: "message"),
                topic = m.str("topic") ?: "",
                sequenceId = m.str("sequence_id"),
                message = m.str("message"),
                title = m.str("title"),
                tags = m.strings("tags"),
                priority = m.long("priority")?.let { p -> if (p in 1..5) Priority.of(p.toInt()) else null },
                click = m.str("click"),
                icon = m.str("icon"),
                actions = actions,
                attachment = m.obj("attachment")?.let { Attachment.fromJson(it) },
                contentType = m.str("content_type"),
            )
        }

        /** Parses one line of ntfy JSON. Throws [NtfyException.InvalidResponse] if it isn't a JSON object. */
        fun parse(line: String): Event {
            val v = try {
                Json.parse(line)
            } catch (e: IllegalArgumentException) {
                throw NtfyException.InvalidResponse("bad line in JSON stream")
            }
            @Suppress("UNCHECKED_CAST")
            val m = v as? Map<String, Any?> ?: throw NtfyException.InvalidResponse("expected a JSON object")
            return fromJson(m)
        }
    }
}

/** Where a poll or subscription starts reading the server's cache. */
public sealed class Since {
    internal abstract val value: String

    /** Everything the server still has. */
    public object All : Since() {
        override val value: String get() = "all"
        override fun toString(): String = "Since.All"
    }

    /** Only the newest cached message. */
    public object Latest : Since() {
        override val value: String get() = "latest"
        override fun toString(): String = "Since.Latest"
    }

    /** Messages after this message id. */
    public class Id(public val id: String) : Since() {
        override val value: String get() = id
        override fun equals(other: Any?): Boolean = other is Id && other.id == id
        override fun hashCode(): Int = id.hashCode()
        override fun toString(): String = "Since.Id($id)"
    }

    /** Messages published at or after this Unix time, in seconds. */
    public class Time(public val epochSeconds: Long) : Since() {
        override val value: String get() = epochSeconds.toString()
        override fun equals(other: Any?): Boolean = other is Time && other.epochSeconds == epochSeconds
        override fun hashCode(): Int = epochSeconds.hashCode()
        override fun toString(): String = "Since.Time($epochSeconds)"
    }

    /** Messages from the last [seconds]. */
    public class Duration(public val seconds: Long) : Since() {
        override val value: String get() = "${maxOf(0, seconds)}s"
        override fun equals(other: Any?): Boolean = other is Duration && other.seconds == seconds
        override fun hashCode(): Int = seconds.hashCode()
        override fun toString(): String = "Since.Duration($seconds)"
    }
}

/** Server-side filters for poll and subscribe. Priorities match any; tags must all match. */
public class Filter(
    public val id: String? = null,
    public val message: String? = null,
    public val title: String? = null,
    public val priorities: List<Priority> = emptyList(),
    public val tags: List<String> = emptyList(),
) {
    internal fun queryItems(): List<Pair<String, String>> {
        val q = ArrayList<Pair<String, String>>()
        id?.let { q += "id" to it }
        message?.let { q += "message" to it }
        title?.let { q += "title" to it }
        if (priorities.isNotEmpty()) q += "priority" to priorities.joinToString(",") { it.value.toString() }
        if (tags.isNotEmpty()) q += "tags" to tags.joinToString(",")
        return q
    }

    private fun fields() = listOf(id, message, title, priorities, tags)

    override fun equals(other: Any?): Boolean = other is Filter && fields() == other.fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String = "Filter(${queryItems().joinToString { "${it.first}=${it.second}" }})"
}
