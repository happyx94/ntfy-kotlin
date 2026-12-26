package io.github.happyx94.ntfy

/** Message priority. ntfy sends 1 to 5 on the wire; 3 is the default. */
public enum class Priority(public val value: Int) {
    MIN(1),
    LOW(2),
    DEFAULT(3),
    HIGH(4),
    MAX(5);

    public companion object {
        /** Alias for [MAX]; ntfy calls it "urgent" in its docs and filters. */
        @JvmField
        public val URGENT: Priority = MAX

        /** The priority for a wire value, or null for anything outside 1 to 5. */
        @JvmStatic
        public fun of(value: Int): Priority? = entries.firstOrNull { it.value == value }
    }
}

/**
 * A message to publish.
 *
 * Only [topic] is required. Everything else maps to one ntfy publish parameter; see
 * [the ntfy publish docs](https://docs.ntfy.sh/publish/) for what each one does on the phone.
 *
 * ```kotlin
 * val m = Message("backups", message = "Nightly backup failed", title = "nas01").apply {
 *     priority = Priority.HIGH
 *     tags = listOf("warning", "floppy_disk")
 *     actions = listOf(Action.View("Logs", "https://nas01.example.com/logs"))
 * }
 * ```
 *
 * The client reads the fields when you publish, so a message can be changed and sent again.
 */
public class Message(
    /** Topic to publish to: 1 to 64 letters, digits, `-` or `_`. */
    public var topic: String,
    /**
     * Body. The server uses "triggered" when it's empty. Bodies over the server's message limit (4096 bytes by
     * default) are turned into an attachment by the server.
     */
    public var message: String? = null,
    public var title: String? = null,
    public var priority: Priority? = null,
    /** Tags. Names that match an emoji short code, such as `warning` or `tada`, show as emojis. */
    public var tags: List<String> = emptyList(),
    /** Opened when the notification is tapped. */
    public var click: String? = null,
    /** URL of a file to attach, as an alternative to uploading one. */
    public var attach: String? = null,
    /** File name shown for the attachment. */
    public var filename: String? = null,
    public var icon: String? = null,
    /** Render [message] as Markdown (web app and desktop only). */
    public var markdown: Boolean = false,
    /** Up to three action buttons. */
    public var actions: List<Action> = emptyList(),
    /** Delayed delivery: a duration (`30m`), a Unix time stamp, or natural language (`tomorrow, 10am`). */
    public var delay: String? = null,
    /** IANA time zone used to read a natural language [delay]. */
    public var timezone: String? = null,
    /** Also send as e-mail to this address, if the server allows it. */
    public var email: String? = null,
    /** Also place a phone call to this number (or `yes`), if the server allows it. */
    public var call: String? = null,
    /** Publish into this sequence to update an earlier notification. Same rules as a topic name. */
    public var sequenceId: String? = null,
    /** Set to `false` to keep the message out of the server's cache. */
    public var cache: Boolean = true,
    /** Set to `false` to skip Firebase delivery. */
    public var firebase: Boolean = true,
) {
    private fun fields(): List<Any?> = listOf(
        topic, message, title, priority, tags, click, attach, filename, icon, markdown, actions, delay, timezone,
        email, call, sequenceId, cache, firebase,
    )

    override fun equals(other: Any?): Boolean = other is Message && fields() == other.fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String = "Message(topic=$topic, title=$title, priority=$priority)"

    /** Body for publishing as JSON to the server root. */
    internal fun jsonBody(): String {
        val o = LinkedHashMap<String, Any?>()
        o["topic"] = topic
        message?.let { o["message"] = it }
        title?.let { o["title"] = it }
        priority?.let { o["priority"] = it.value }
        if (tags.isNotEmpty()) o["tags"] = tags
        click?.let { o["click"] = it }
        attach?.let { o["attach"] = it }
        filename?.let { o["filename"] = it }
        icon?.let { o["icon"] = it }
        if (markdown) o["markdown"] = true
        if (actions.isNotEmpty()) o["actions"] = actions.map { it.toJson() }
        delay?.let { o["delay"] = it }
        timezone?.let { o["timezone"] = it }
        email?.let { o["email"] = it }
        call?.let { o["call"] = it }
        sequenceId?.let { o["sequence_id"] = it }
        if (!cache) o["cache"] = "no"
        if (!firebase) o["firebase"] = "no"
        return Json.write(o)
    }

    /**
     * Publish parameters as headers. [message] is not included; it goes in the body, or in `X-Message` when the
     * body is an attachment.
     */
    internal fun headerFields(): List<Pair<String, String>> {
        val h = ArrayList<Pair<String, String>>()
        title?.let { h += "X-Title" to it }
        priority?.let { h += "X-Priority" to it.value.toString() }
        if (tags.isNotEmpty()) h += "X-Tags" to tags.joinToString(",")
        click?.let { h += "X-Click" to it }
        attach?.let { h += "X-Attach" to it }
        filename?.let { h += "X-Filename" to it }
        icon?.let { h += "X-Icon" to it }
        if (markdown) h += "X-Markdown" to "yes"
        if (actions.isNotEmpty()) h += "X-Actions" to Json.write(actions.map { it.toJson() })
        delay?.let { h += "X-Delay" to it }
        timezone?.let { h += "X-Timezone" to it }
        email?.let { h += "X-Email" to it }
        call?.let { h += "X-Call" to it }
        sequenceId?.let { h += "X-Sequence-ID" to it }
        if (!cache) h += "X-Cache" to "no"
        if (!firebase) h += "X-Firebase" to "no"
        return h
    }

    internal fun snapshot(): Message = Message(
        topic, message, title, priority, tags.toList(), click, attach, filename, icon, markdown, actions.toList(),
        delay, timezone, email, call, sequenceId, cache, firebase,
    )
}

/** An action button on a notification. See [action buttons](https://docs.ntfy.sh/publish/#action-buttons). */
public sealed class Action {
    public abstract val label: String

    /** Dismiss the notification after the action runs. */
    public abstract val clear: Boolean

    /** Open a website or app link. */
    public class View(
        override val label: String,
        public val url: String,
        override val clear: Boolean = false,
    ) : Action()

    /** Send an HTTP request from the phone. The method defaults to POST on the phone. */
    public class Http(
        override val label: String,
        public val url: String,
        public val method: String? = null,
        public val headers: Map<String, String> = emptyMap(),
        public val body: String? = null,
        override val clear: Boolean = false,
    ) : Action()

    /** Send an Android broadcast intent. */
    public class Broadcast(
        override val label: String,
        public val intent: String? = null,
        public val extras: Map<String, String> = emptyMap(),
        override val clear: Boolean = false,
    ) : Action()

    /** Copy a value to the clipboard. */
    public class Copy(
        override val label: String,
        public val value: String,
        override val clear: Boolean = false,
    ) : Action()

    /** An action type this library doesn't know yet, as received from the server. Publishing one throws. */
    public class Other(
        public val type: String,
        override val label: String,
        /** The action's other string fields. */
        public val fields: Map<String, String>,
    ) : Action() {
        override val clear: Boolean get() = fields["clear"] == "true"
    }

    internal fun toJson(): Map<String, Any?> {
        val o = LinkedHashMap<String, Any?>()
        when (this) {
            is View -> {
                o["action"] = "view"; o["label"] = label; o["url"] = url
            }
            is Http -> {
                o["action"] = "http"; o["label"] = label; o["url"] = url
                method?.let { o["method"] = it }
                if (headers.isNotEmpty()) o["headers"] = headers
                body?.let { o["body"] = it }
            }
            is Broadcast -> {
                o["action"] = "broadcast"; o["label"] = label
                intent?.let { o["intent"] = it }
                if (extras.isNotEmpty()) o["extras"] = extras
            }
            is Copy -> {
                o["action"] = "copy"; o["label"] = label; o["value"] = value
            }
            is Other -> throw IllegalArgumentException("can't publish unknown action type ${type.take(40)}")
        }
        if (clear) o["clear"] = true
        return o
    }

    private fun fields(): List<Any?> = when (this) {
        is View -> listOf("view", label, url, clear)
        is Http -> listOf("http", label, url, method, headers, body, clear)
        is Broadcast -> listOf("broadcast", label, intent, extras, clear)
        is Copy -> listOf("copy", label, value, clear)
        is Other -> listOf("other", type, label, fields)
    }

    override fun equals(other: Any?): Boolean = other is Action && fields() == other.fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String = "Action(${fields().take(3).joinToString()})"

    internal companion object {
        fun fromJson(m: Map<String, Any?>): Action {
            val type = m.str("action") ?: ""
            val label = m.str("label") ?: ""
            val clear = m.bool("clear") ?: false
            val url = m.str("url")
            return when {
                type == "view" && url != null -> View(label, url, clear)
                type == "http" && url != null ->
                    Http(label, url, m.str("method"), m.stringMap("headers"), m.str("body"), clear)
                type == "broadcast" -> Broadcast(label, m.str("intent"), m.stringMap("extras"), clear)
                type == "copy" -> Copy(label, m.str("value") ?: "", clear)
                else -> {
                    val fields = LinkedHashMap<String, String>()
                    for ((k, v) in m) {
                        if (k == "action" || k == "label") continue
                        when (v) {
                            is String -> fields[k] = v
                            is Boolean, is Long, is Double -> fields[k] = v.toString()
                        }
                    }
                    Other(type, label, fields)
                }
            }
        }
    }
}
