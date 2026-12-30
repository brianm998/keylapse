package io.github.brianm998.keylapse.corpus.github

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** A request as the fake saw it. [headers] has lowercase names. */
class SeenRequest(val method: String, val uri: URI, val headers: Map<String, List<String>>) {
    val path: String get() = uri.rawPath
    fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()
    fun everything(): String = "$method $uri $headers"
}

class Reply(val status: Int, val headers: Map<String, String> = emptyMap(), val body: String = "")

/**
 * A loopback stand-in for the GitHub API (the repository, releases, assets, contents) and, on a second port, the file
 * storage that release downloads are redirected to. Faults are scripted through the vars.
 */
class FakeGithub(
    val token: String = "ghp_TESTTOKEN_0123456789abcdef", // mason:allow-secret
    val owner: String = "alice",
    val name: String = "keylapse-corpus",
    var isPrivate: Boolean = true,
) {
    class Asset(val id: Long, val name: String, var bytes: ByteArray, var state: String = "uploaded")
    class Release(val id: Long, val tag: String, val assets: MutableList<Asset> = ArrayList())

    private val api = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val storage = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val apiRequests = CopyOnWriteArrayList<SeenRequest>()
    val storageRequests = CopyOnWriteArrayList<SeenRequest>()
    val releases = LinkedHashMap<String, Release>()
    val files = LinkedHashMap<String, ByteArray>()
    private var nextId = 1L

    /** Answers instead of the normal handling when it returns a reply. */
    @Volatile var intercept: (SeenRequest) -> Reply? = { null }
    /** Number of asset uploads to take before the next one is cut (no answer, connection closed). Null: never. */
    @Volatile var cutUploadAfter: Int? = null
    /** Uploads of an asset of this name answer 500. */
    @Volatile var failingAsset: String? = null
    /** The next asset downloads stop after this many bytes (once per set). */
    @Volatile var cutDownloadAt: Int? = null
    @Volatile var uploadsSeen = 0

    val apiUri: URI get() = URI("http://127.0.0.1:${api.address.port}")
    val storageUri: URI get() = URI("http://127.0.0.1:${storage.address.port}")
    private val repoPath get() = "/repos/$owner/$name"

    init {
        val pool = Executors.newCachedThreadPool { r -> Thread(r).also { it.isDaemon = true } }
        api.executor = pool
        storage.executor = pool
        api.createContext("/") { guarded(it, apiRequests) { ex, seen -> handleApi(ex, seen) } }
        storage.createContext("/") { guarded(it, storageRequests) { ex, seen -> handleStorage(ex, seen) } }
        api.start()
        storage.start()
    }

    fun stop() {
        api.stop(0)
        storage.stop(0)
    }

    fun client(token: String = this.token): GithubClient = GithubClient(GithubToken(token), apiUri, apiUri)

    fun assetDownloads(): Int = storageRequests.count { it.path.startsWith("/blob/") }

    fun uploadRequests(): Int = apiRequests.count { it.method == "POST" && it.path.endsWith("/assets") }

    private fun guarded(ex: HttpExchange, log: MutableList<SeenRequest>, body: (HttpExchange, SeenRequest) -> Unit) {
        val seen = SeenRequest(ex.requestMethod, ex.requestURI, ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.toList() })
        log += seen
        try {
            body(ex, seen)
        } catch (_: IOException) {
            // the client or a scripted cut closed the connection
        } finally {
            try { ex.close() } catch (_: IOException) { }
        }
    }

    private fun send(ex: HttpExchange, reply: Reply) {
        val bytes = reply.body.toByteArray()
        reply.headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
        if (reply.status == 204 || reply.status == 302) {
            ex.sendResponseHeaders(reply.status, -1)
        } else {
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(reply.status, bytes.size.toLong())
            ex.responseBody.write(bytes)
        }
    }

    private fun json(status: Int, body: String) = Reply(status, body = body)

    private fun assetJson(a: Asset) = """{"id":${a.id},"name":"${a.name}","size":${a.bytes.size},"state":"${a.state}"}"""

    private fun handleApi(ex: HttpExchange, seen: SeenRequest) {
        intercept(seen)?.let { return send(ex, it) }
        if (seen.header("authorization") != "Bearer $token") return send(ex, json(401, """{"message":"Bad credentials"}"""))
        val path = seen.path
        val m = seen.method
        val body = ex.requestBody.readAllBytes()
        val rest = path.removePrefix(repoPath)
        val reply: Reply = when {
            path == "/user" -> json(200, """{"login":"$owner"}""")
            path == repoPath && m == "GET" -> json(200, """{"full_name":"$owner/$name","private":$isPrivate}""")
            !path.startsWith("$repoPath/") -> json(404, """{"message":"Not Found"}""")
            rest.startsWith("/releases/tags/") && m == "GET" -> {
                val r = releases[rest.removePrefix("/releases/tags/")]
                if (r == null) json(404, """{"message":"Not Found"}""") else json(200, """{"id":${r.id},"tag_name":"${r.tag}"}""")
            }
            rest == "/releases" && m == "POST" -> {
                val tag = Regex("\"tag_name\"\\s*:\\s*\"([^\"]+)\"").find(String(body))!!.groupValues[1]
                val r = releases.getOrPut(tag) { Release(nextId++, tag) }
                json(201, """{"id":${r.id},"tag_name":"${r.tag}"}""")
            }
            Regex("/releases/(\\d+)/assets").matches(rest) && m == "GET" -> {
                val r = releases.values.first { it.id == rest.split('/')[2].toLong() }
                val q = seen.uri.rawQuery.orEmpty().split('&').filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
                val per = q["per_page"]?.toInt() ?: 30
                val page = q["page"]?.toInt() ?: 1
                json(200, r.assets.drop((page - 1) * per).take(per).joinToString(",", "[", "]") { assetJson(it) })
            }
            Regex("/releases/(\\d+)/assets").matches(rest) && m == "POST" -> upload(ex, seen, rest, body)
            Regex("/releases/assets/(\\d+)").matches(rest) && m == "GET" -> {
                val a = findAsset(rest.substringAfterLast('/').toLong())
                when {
                    a == null -> json(404, "{}")
                    seen.header("accept") == "application/octet-stream" ->
                        Reply(302, mapOf("Location" to "$storageUri/blob/${a.id}"))
                    else -> json(200, assetJson(a))
                }
            }
            Regex("/releases/assets/(\\d+)").matches(rest) && m == "DELETE" -> {
                val id = rest.substringAfterLast('/').toLong()
                releases.values.forEach { r -> r.assets.removeIf { it.id == id } }
                Reply(204)
            }
            rest.startsWith("/contents/") && m == "GET" -> {
                val key = rest.removePrefix("/contents/")
                val bytes = files[key]
                val children = files.keys.filter { it.startsWith("$key/") }.map { it.removePrefix("$key/").substringBefore('/') }.distinct()
                if (bytes == null && children.isNotEmpty()) {
                    json(200, children.joinToString(",", "[", "]") { """{"name":"$it","type":"dir"}""" })
                } else if (bytes == null) json(404, """{"message":"Not Found"}""") else {
                    val b64 = Base64.getMimeEncoder(60, "\n".toByteArray()).encodeToString(bytes).replace("\n", "\\n")
                    json(200, """{"sha":"${sha(bytes)}","encoding":"base64","content":"$b64"}""")
                }
            }
            rest.startsWith("/contents/") && m == "DELETE" -> {
                val key = rest.removePrefix("/contents/")
                val old = files[key]
                val sentSha = Regex("\"sha\"\\s*:\\s*\"([^\"]*)\"").find(String(body))?.groupValues?.get(1)
                when {
                    old == null -> json(404, """{"message":"Not Found"}""")
                    sentSha != sha(old) -> json(409, """{"message":"sha does not match"}""")
                    else -> { files.remove(key); json(200, "{}") }
                }
            }
            rest.startsWith("/contents/") && m == "PUT" -> {
                val key = rest.removePrefix("/contents/")
                val text = String(body)
                val content = Regex("\"content\"\\s*:\\s*\"([^\"]*)\"").find(text)!!.groupValues[1]
                val sentSha = Regex("\"sha\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)
                val old = files[key]
                if (old != null && sentSha != sha(old)) json(409, """{"message":"sha does not match"}""") else {
                    files[key] = Base64.getDecoder().decode(content)
                    json(if (old == null) 201 else 200, "{}")
                }
            }
            else -> json(404, """{"message":"Not Found"}""")
        }
        send(ex, reply)
    }

    private fun sha(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-1").digest(b).joinToString("") { "%02x".format(it) }

    private fun findAsset(id: Long) = releases.values.flatMap { it.assets }.firstOrNull { it.id == id }

    private fun upload(ex: HttpExchange, seen: SeenRequest, rest: String, body: ByteArray): Reply {
        val release = releases.values.first { it.id == rest.split('/')[2].toLong() }
        val assetName = seen.uri.rawQuery.orEmpty().substringAfter("name=").substringBefore('&')
        val n = uploadsSeen++
        if (assetName == failingAsset) return json(500, """{"message":"boom"}""")
        if (cutUploadAfter != null && n >= cutUploadAfter!!) {
            ex.close()
            throw IOException("cut")
        }
        if (release.assets.any { it.name == assetName }) return json(422, """{"message":"already_exists"}""")
        val a = Asset(nextId++, assetName, body)
        release.assets += a
        return json(201, assetJson(a))
    }

    private fun handleStorage(ex: HttpExchange, seen: SeenRequest) {
        val a = if (seen.path.startsWith("/blob/")) findAsset(seen.path.removePrefix("/blob/").toLong()) else null
        if (a == null) return send(ex, Reply(404))
        val cut = cutDownloadAt
        ex.sendResponseHeaders(200, a.bytes.size.toLong())
        if (cut != null && cut < a.bytes.size) {
            cutDownloadAt = null
            ex.responseBody.write(a.bytes, 0, cut)
            ex.responseBody.flush()
            ex.close()
            throw IOException("cut")
        }
        ex.responseBody.write(a.bytes)
    }
}
