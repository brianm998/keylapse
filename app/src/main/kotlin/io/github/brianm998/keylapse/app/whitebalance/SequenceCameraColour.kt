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

/**
 * The camera colour of one open sequence, for the Re-create step. Read from the first frame that has a proxy (either
 * size; the lease is held while ExifTool reads) or is itself a DNG (only read). A found colour is remembered until
 * [close]; a null is not, because a proxy may be made later. Never starts a converter and never writes anywhere.
 */
class SequenceCameraColour(
    private val sources: List<Path>,
    private val proxies: ProxyLookup,
    private val reader: CameraColourSource,
    private val log: (String) -> Unit = { System.err.println(it) },
) {
    private val mutex = Mutex()
    private var remembered: CameraColour? = null

    /** The colour, or null when there is no proxy, no ExifTool or the read failed. Runs off the calling thread. */
    suspend fun get(): CameraColour? = mutex.withLock {
        remembered ?: withContext(Dispatchers.IO) { find() }?.also { remembered = it }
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
