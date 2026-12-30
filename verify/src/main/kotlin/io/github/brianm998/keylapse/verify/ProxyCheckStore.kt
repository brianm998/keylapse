package io.github.brianm998.keylapse.verify

import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Properties

/**
 * Everything a proxy check result depends on. A change of any part is a different key, so the result is not used:
 * the engine and its exact version, this machine ([machineId], as in [VerificationStore]), the camera model, the
 * version of the DNG converter that made the proxies and the proxy format version.
 */
data class ProxyCheckKey(
    val engineId: String,
    val engineVersion: String,
    val machineId: String,
    val camera: String,
    val converterVersion: String,
    val formatVersion: Int,
) {
    init {
        require(engineId.isNotBlank() && engineVersion.isNotBlank() && machineId.isNotBlank() && camera.isNotBlank()) {
            "a proxy check key needs engine, version, machine and camera"
        }
    }
}

/**
 * Keeps proxy check results in one file, `proxy-check.properties`, in [folder] (next to the verification results,
 * which it never touches, so stored bit-depth results stay valid). A file that cannot be read in full is treated as
 * empty: "not checked", so full raws are used. Writes go to a temporary file that is then renamed.
 */
class ProxyCheckStore(private val folder: Path) {
    private val lock = Any()

    fun lookup(key: ProxyCheckKey): ProxyCheckResult? = synchronized(lock) { load()[key] }

    fun save(key: ProxyCheckKey, result: ProxyCheckResult) = synchronized(lock) {
        write(load() + (key to result))
    }

    private val file: Path get() = folder.resolve(FILE)

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)
    private fun dec(s: String) = URLDecoder.decode(s, Charsets.UTF_8)
    private fun encSet(s: Set<String>) = s.joinToString(",") { enc(it) }
    private fun decSet(s: String): Set<String> = if (s.isEmpty()) emptySet() else s.split(',').mapTo(LinkedHashSet()) { dec(it) }

    private fun load(): Map<ProxyCheckKey, ProxyCheckResult> = try {
        val p = Properties()
        Files.newBufferedReader(file).use { p.load(it) }
        if (p.getProperty("format") != FORMAT) {
            emptyMap()
        } else {
            val n = p.getProperty("count")!!.toInt()
            val out = LinkedHashMap<ProxyCheckKey, ProxyCheckResult>()
            for (i in 0 until n) {
                fun f(name: String) = p.getProperty("r$i.$name")!!
                val key = ProxyCheckKey(f("engine"), f("version"), f("machine"), f("camera"), f("converter"), f("format").toInt())
                val sizes = List(f("sizes").toInt()) { j ->
                    ProxySizeResult(
                        f("s$j.factor").toInt(), f("s$j.default").toBooleanStrict(), decSet(f("s$j.failed")),
                        decSet(f("s$j.checked")), f("s$j.message"),
                    )
                }
                out[key] = ProxyCheckResult(sizes)
            }
            out
        }
    } catch (_: Exception) {
        emptyMap()
    }

    private fun write(all: Map<ProxyCheckKey, ProxyCheckResult>) {
        val p = Properties()
        p.setProperty("format", FORMAT)
        p.setProperty("count", all.size.toString())
        var i = 0
        for ((k, r) in all) {
            p.setProperty("r$i.engine", k.engineId)
            p.setProperty("r$i.version", k.engineVersion)
            p.setProperty("r$i.machine", k.machineId)
            p.setProperty("r$i.camera", k.camera)
            p.setProperty("r$i.converter", k.converterVersion)
            p.setProperty("r$i.format", k.formatVersion.toString())
            p.setProperty("r$i.sizes", r.sizes.size.toString())
            r.sizes.forEachIndexed { j, s ->
                p.setProperty("r$i.s$j.factor", s.factor.toString())
                p.setProperty("r$i.s$j.default", s.defaultPassed.toString())
                p.setProperty("r$i.s$j.failed", encSet(s.failedControls))
                p.setProperty("r$i.s$j.checked", encSet(s.checkedControls))
                p.setProperty("r$i.s$j.message", s.message)
            }
            i++
        }
        Files.createDirectories(folder)
        val tmp = Files.createTempFile(folder, FILE, ".tmp")
        try {
            Files.newBufferedWriter(tmp).use { p.store(it, "Keylapse proxy accuracy results") }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: IOException) {
            throw e
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    companion object {
        const val FILE = "proxy-check.properties"
        private const val FORMAT = "keylapse-proxy-check-1"
    }
}
