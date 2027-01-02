package io.github.brianm998.keylapse.app.whitebalance

import io.github.brianm998.keylapse.core.whitebalance.CameraColour
import io.github.brianm998.keylapse.metadata.CameraColourSource
import io.github.brianm998.keylapse.render.proxy.ProxyKey
import io.github.brianm998.keylapse.render.proxy.ProxyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Path
import java.util.Locale

/** The camera colour to convert with, and whether it is the built-in [CameraColour.TYPICAL] rather than the camera's own. */
data class CameraColourResult(val colour: CameraColour, val typical: Boolean)

/**
 * The camera colour of one open sequence, for the Re-create step. Read from the first frame that has a proxy (either
 * size; the lease is held while ExifTool reads) or is itself a DNG (only read). A found colour is remembered until
 * [close]; a null is not, because a proxy may be made later. When nothing can be read the answer is [CameraColour.TYPICAL], marked
 * typical, and it is logged. Never starts a converter and never writes anywhere.
 */
class SequenceCameraColour(
    private val sources: List<Path>,
    private val proxies: ProxyLookup,
    private val reader: CameraColourSource,
    private val log: (String) -> Unit = { System.err.println(it) },
) {
    private val mutex = Mutex()
    private var remembered: CameraColour? = null

    /** The camera's own colour, or the typical camera when there is no proxy, no ExifTool or the read failed. Runs off the calling thread. */
    suspend fun get(): CameraColourResult = mutex.withLock {
        val own = remembered ?: withContext(Dispatchers.IO) { find() }?.also { remembered = it }
        if (own != null) CameraColourResult(own, false)
        else {
            log("camera colour unavailable: converting with a typical camera")
            CameraColourResult(CameraColour.TYPICAL, true)
        }
    }

    /** Forgets the answer; call when the sequence closes. */
    fun close() {
        remembered = null
    }

    private suspend fun find(): CameraColour? {
        for (source in sources) {
            if (source.fileName.toString().lowercase(Locale.ROOT).endsWith(".dng")) return readOne(source)
            val lease = try { proxies.acquire(source) } catch (_: IOException) { null } ?: continue
            lease.use { return readOne(it.path) }
        }
        return null
    }

    private suspend fun readOne(dng: Path): CameraColour? {
        val reading = try { reader.read(dng) } catch (e: IOException) { null }
        if (reading?.colour == null) log("camera colour not read: ${reading?.reason ?: "read failed"}")
        return reading?.colour
    }

}

/** A proxy DNG kept from removal until closed. */
interface ProxyFile : AutoCloseable {
    val path: Path
}

/** Finds a stored proxy of a source frame, of either size, and holds it. */
fun interface ProxyLookup {
    fun acquire(source: Path): ProxyFile?

    companion object {
        val NONE = ProxyLookup { null }

        /**
         * Looks in a proxy folder that another part of the app owns, without opening a second store on it (which would
         * delete that part's unfinished files). Nothing is held: a proxy removed during the read makes that read fail,
         * which gives the typical camera.
         */
        fun ofFolder(dir: Path, converterVersion: String): ProxyLookup = ProxyLookup { source ->
            listOf(4, 8).firstNotNullOfOrNull { factor ->
                dir.resolve("${ProxyKey.of(source, converterVersion, factor).hash}.dng").takeIf { java.nio.file.Files.isRegularFile(it) }
            }?.let { found ->
                object : ProxyFile {
                    override val path: Path get() = found
                    override fun close() {}
                }
            }
        }

        fun of(store: ProxyStore, converterVersion: String): ProxyLookup = ProxyLookup { source ->
            listOf(4, 8).firstNotNullOfOrNull { factor ->
                store.acquire(ProxyKey.of(source, converterVersion, factor))
            }?.let { lease ->
                object : ProxyFile {
                    override val path: Path get() = lease.path
                    override fun close() = lease.close()
                }
            }
        }
    }
}

/**
 * The camera colour of an open sequence for Re-create, or null when it cannot be had (no ExifTool, no frame to read).
 * A null or a thrown error means the typical camera to the caller. One read per call; nothing is written outside the
 * working folder's logs.
 */
suspend fun openSequenceCameraColour(wiring: io.github.brianm998.keylapse.app.Wiring, project: io.github.brianm998.keylapse.project.Project): CameraColour? {
    return withContext(Dispatchers.IO) {
        val source = Path.of(project.sourceFolder)
        val work = io.github.brianm998.keylapse.project.WorkingFolder.create(wiring.workBase, io.github.brianm998.keylapse.app.state.Session.workName(source), source)
        val reader = wiring.cameraColourSource(work.logs) ?: return@withContext null
        val lookup = wiring.proxyConverter?.let { ProxyLookup.ofFolder(work.proxies, it.version) } ?: ProxyLookup.NONE
        SequenceCameraColour(project.frames.map { source.resolve(it.name) }, lookup, reader).get().colour
    }
}
