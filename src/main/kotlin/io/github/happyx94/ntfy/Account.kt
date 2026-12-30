package io.github.happyx94.ntfy

/**
 * The logged-in user as the server sees them (`GET /v1/account`). Without credentials the server answers for the
 * anonymous user, named `*`.
 */
public class Account @JvmOverloads constructor(
    public val username: String,
    /** `admin`, `user` or `anonymous`. */
    public val role: String,
    /**
     * When the user last accepted the server's terms of service, in Unix seconds, at sign-up or through
     * [NtfyClient.acceptTerms]. Null if they never did (an admin created the account, say) or the server doesn't
     * report it.
     */
    public val termsAccepted: Long? = null,
) {
    /** True for the anonymous user, when the client isn't logged in. */
    public val isAnonymous: Boolean get() = role == "anonymous"

    /** True for an admin. */
    public val isAdmin: Boolean get() = role == "admin"

    /**
     * True when the user has to accept the server's current terms of service: the terms changed
     * ([ServerConfig.termsLastUpdated]) and the user hasn't accepted them since. Admins and the anonymous user never
     * do. Once [ServerConfig.termsAcceptDeadline] has passed, such a user can't use any topic until they call
     * [NtfyClient.acceptTerms].
     *
     * An acceptance in the same second as the change counts as not yet: the server keeps finer times than it reports,
     * so this errs toward asking once more rather than a surprise lockout.
     */
    public fun mustAcceptTerms(config: ServerConfig): Boolean {
        val updated = config.termsLastUpdated ?: return false
        if (isAdmin || isAnonymous) return false
        val accepted = termsAccepted ?: return true
        return accepted <= updated
    }

    private fun fields(): List<Any?> = listOf(username, role, termsAccepted)

    override fun equals(other: Any?): Boolean = other is Account && fields() == other.fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String = "Account(username=$username, role=$role, termsAccepted=$termsAccepted)"

    internal companion object {
        fun fromJson(m: Map<String, Any?>) = Account(
            username = m.str("username") ?: throw NtfyException.InvalidResponse("account without a username"),
            role = m.str("role") ?: "",
            termsAccepted = m.unixTime("terms_accepted"),
        )
    }
}
