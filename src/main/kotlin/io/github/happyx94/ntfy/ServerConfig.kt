package io.github.happyx94.ntfy

/**
 * The parts of the server's public settings (`GET /v1/config`) that a client needs for logins and terms of
 * service. Times are Unix seconds, like [Event.time].
 */
public class ServerConfig @JvmOverloads constructor(
    /** The web app offers logins. */
    public val enableLogin: Boolean = false,
    /** Anyone can create an account. */
    public val enableSignup: Boolean = false,
    /** The server's terms of service. Null if not set. */
    public val termsUrl: String? = null,
    /**
     * When the terms of service last changed (ntfy 2.41+). Users who haven't accepted them since are asked to, see
     * [Account.mustAcceptTerms]. Null if not set.
     */
    public val termsLastUpdated: Long? = null,
    /**
     * When users who haven't accepted the current terms lose access to all topics (ntfy 2.41+). From then on the
     * server refuses their topic requests with 403 and code 40303 ([NtfyException.Server.isTermsNotAccepted]) and
     * ends their subscriptions, until they call [NtfyClient.acceptTerms]. Null if there is no deadline.
     */
    public val termsAcceptDeadline: Long? = null,
) {
    private fun fields(): List<Any?> = listOf(enableLogin, enableSignup, termsUrl, termsLastUpdated, termsAcceptDeadline)

    override fun equals(other: Any?): Boolean = other is ServerConfig && fields() == other.fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String =
        "ServerConfig(enableLogin=$enableLogin, enableSignup=$enableSignup, termsUrl=$termsUrl, " +
            "termsLastUpdated=$termsLastUpdated, termsAcceptDeadline=$termsAcceptDeadline)"

    internal companion object {
        fun fromJson(m: Map<String, Any?>) = ServerConfig(
            enableLogin = m.bool("enable_login") ?: false,
            enableSignup = m.bool("enable_signup") ?: false,
            termsUrl = m.str("terms_url")?.ifEmpty { null },
            termsLastUpdated = m.unixTime("terms_last_updated"),
            termsAcceptDeadline = m.unixTime("terms_accept_deadline"),
        )
    }
}

/** A Unix time in seconds, where 0 or a missing key means not set. */
internal fun Map<String, Any?>.unixTime(key: String): Long? = long(key)?.takeIf { it > 0 }
