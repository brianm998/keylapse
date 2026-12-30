package io.github.brianm998.keylapse.corpus.github

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodySubscribers
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/** Status and text of a GitHub answer. */
class GithubReply(val status: Int, val body: String)

/**
 * The only code that sends requests to GitHub [DESIGN]. The token goes in the Authorization header and nowhere else,
 * and only to the configured API and upload origins. Redirects are followed here, by hand, and a redirect to another
 * origin (the file storage behind a release download) is followed without the token. Messages are fixed text: they never
 * hold a header, a body or the token.
 */
class GithubClient(
    private val token: GithubToken,
    private val apiBase: URI = URI("https://api.github.com"),
    private val uploadBase: URI = URI("https://uploads.github.com"),
) {
    private val http: HttpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(30))
        .build()

    private val trusted = setOf(origin(apiBase), origin(uploadBase))

    override fun toString(): String = "GithubClient(api=$apiBase)"

    /** A JSON request to the API. A status in [accept] is returned instead of refused (for example 404 when looking something up). */
    fun request(method: String, path: String, jsonBody: String? = null, accept: Set<Int> = emptySet()): GithubReply {
        val publisher = if (jsonBody == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(jsonBody)
        val headers = buildMap {
            put("Accept", "application/vnd.github+json")
            if (jsonBody != null) put("Content-Type", "application/json")
        }
        val r = exchange(method, resolve(apiBase, path), headers, publisher, accept) { BodySubscribers.ofString(Charsets.UTF_8) }
        return GithubReply(r.statusCode(), r.body() ?: "")
    }

    /** Uploads [file] as the body of a POST to the upload host. Never redirected. */
    fun upload(path: String, file: Path): GithubReply {
        val headers = mapOf("Accept" to "application/vnd.github+json", "Content-Type" to "application/octet-stream")
        val r = exchange("POST", resolve(uploadBase, path), headers, HttpRequest.BodyPublishers.ofFile(file), emptySet()) {
            BodySubscribers.ofString(Charsets.UTF_8)
        }
        return GithubReply(r.statusCode(), r.body() ?: "")
    }

    /** Downloads a release asset to [target], following the redirect to the file storage without the token. */
    fun download(path: String, target: Path) {
        exchange("GET", resolve(apiBase, path), mapOf("Accept" to "application/octet-stream"), HttpRequest.BodyPublishers.noBody(), emptySet()) {
            BodySubscribers.ofFile(target)
        }
    }

    private fun <T : Any> exchange(
        method: String,
        start: URI,
        headers: Map<String, String>,
        publisher: HttpRequest.BodyPublisher,
        accept: Set<Int>,
        onSuccess: (HttpResponse.ResponseInfo) -> HttpResponse.BodySubscriber<T>,
    ): HttpResponse<T?> {
        var uri = start
        for (hop in 0..MAX_REDIRECTS) {
            val builder = HttpRequest.newBuilder(uri).method(method, publisher).header("User-Agent", "keylapse-corpus")
            headers.forEach { (k, v) -> builder.header(k, v) }
            val isTrusted = origin(uri) in trusted
            if (isTrusted) builder.header("Authorization", "Bearer ${token.reveal()}")
            val handler = HttpResponse.BodyHandler<T?> { info ->
                if (info.statusCode() in 200..299) BodySubscribers.mapping(onSuccess(info)) { it } else BodySubscribers.replacing(null)
            }
            val response = try {
                http.send(builder.build(), handler)
            } catch (e: IOException) {
                throw GithubInterrupted("The connection to GitHub stopped (${e.javaClass.simpleName}); run it again to continue.")
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw GithubInterrupted("The transfer was interrupted.")
            }
            val status = response.statusCode()
            if (status in REDIRECTS && method == "GET") {
                val location = response.headers().firstValue("Location").orElse(null)
                    ?: throw GithubRefused("GitHub sent a redirect without a target.")
                uri = try {
                    uri.resolve(location)
                } catch (e: IllegalArgumentException) {
                    throw GithubRefused("GitHub sent a redirect that could not be read.")
                }
                if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host == null) {
                    throw GithubRefused("GitHub sent a redirect to an address that is not used.")
                }
                continue
            }
            if (status !in 200..299 && status !in accept) throw refusal(status, response, isTrusted)
            return response
        }
        throw GithubRefused("GitHub redirected more than $MAX_REDIRECTS times; stopped.")
    }

    private fun refusal(status: Int, response: HttpResponse<*>, fromGithub: Boolean): GithubRefused {
        if (!fromGithub) return GithubRefused("The file server behind GitHub refused the download (status $status); run it again.")
        val h = response.headers()
        val remaining = h.firstValue("x-ratelimit-remaining").orElse(null)
        val rateLimited = status == 429 || (status == 403 && (remaining == "0" || h.firstValue("retry-after").isPresent))
        return when {
            status == 401 ->
                GithubRefused("GitHub rejected the token: it has expired or been revoked. Make a new one and update $TOKEN_HINT.")
            rateLimited -> GithubRefused("GitHub's rate limit is reached; ${waitText(h.firstValue("x-ratelimit-reset").orElse(null), h.firstValue("retry-after").orElse(null))} Packs already transferred are kept.")
            status == 403 || status == 404 ->
                GithubRefused("GitHub says the repository or file is not visible to this token: it may not exist, or the token lacks rights (it needs read and write access to contents of the corpus repository).")
            status == 422 -> GithubRefused("GitHub refused the request as invalid (status 422), for example because a file of that name exists.")
            else -> GithubRefused("GitHub answered with status $status.")
        }
    }

    private fun waitText(reset: String?, retryAfter: String?): String {
        reset?.toLongOrNull()?.let { return "try again after ${Instant.ofEpochSecond(it)}." }
        retryAfter?.toLongOrNull()?.let { return "try again in $it seconds." }
        return "try again later."
    }

    companion object {
        const val MAX_REDIRECTS = 5
        private const val TOKEN_HINT = "KEYLAPSE_CORPUS_TOKEN"
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)

        private fun resolve(base: URI, path: String): URI = URI.create(base.toString().trimEnd('/') + path)

        private fun origin(uri: URI): String {
            val scheme = uri.scheme?.lowercase() ?: ""
            val port = if (uri.port >= 0) uri.port else if (scheme == "https") 443 else 80
            return "$scheme://${uri.host?.lowercase()}:$port"
        }
    }
}
