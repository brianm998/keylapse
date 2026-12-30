package io.github.brianm998.keylapse.corpus.github

/** Thrown when GitHub or the setup refuses an action, or a transfer stops. The message is meant for the user and never holds the token. */
open class GithubRefused(message: String) : Exception(message)

/** A transfer that stopped (connection lost, cancelled). Run it again: finished packs are kept. */
class GithubInterrupted(message: String) : GithubRefused(message)

/** The access token. It prints as a mask; only [GithubClient] reads the value, to build the Authorization header. */
class GithubToken(private val value: String) {
    init {
        if (value.isBlank()) throw GithubRefused("The corpus token is empty.")
        if (value.any { it.isISOControl() || it == ' ' }) {
            throw GithubRefused("The corpus token has spaces or control characters; check the file or variable it came from.")
        }
    }

    internal fun reveal(): String = value

    override fun toString(): String = "GithubToken(***)"
}
