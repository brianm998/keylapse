package io.github.brianm998.keylapse.render.preview

import io.github.brianm998.keylapse.core.SettingValue
import io.github.brianm998.keylapse.engine.FrameJob
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Everything that decides what a preview looks like. Two equal keys always give the same picture,
 * so a preview with an unchanged key is never rendered again. The frame's position is not part of
 * the key: the same source with the same settings gives the same preview wherever it sits.
 */
data class PreviewKey(
    val source: String,
    val sourceSize: Long,
    val sourceModifiedMillis: Long,
    val engineId: String,
    val engineVersion: String,
    val settings: Map<String, SettingValue>,
    val previewSize: Int,
    /** What the picture was rendered from. A picture from a proxy never answers a request for a full one. */
    val input: PreviewInput = PreviewInput.Full,
    /** [io.github.brianm998.keylapse.engine.RawEngine.previewRevision] of the engine. */
    val revision: Int = 1,
) {
    /** A stable text form: settings sorted by name, doubles written exactly. */
    val canonical: String by lazy {
        buildString {
            append("v1\n")
            append("source=").append(source).append('\n')
            append("size=").append(sourceSize).append('\n')
            append("modified=").append(sourceModifiedMillis).append('\n')
            append("engine=").append(engineId).append('\n')
            append("version=").append(engineVersion).append('\n')
            append("preview=").append(previewSize).append('\n')
            // Written only for proxies, so the key of a full raw (and its cached preview) is as before.
            if (input is PreviewInput.Proxy) append("input=proxy:").append(input.factor).append(":format").append(input.formatVersion).append('\n')
            // Written only when raised, so the cached previews of the other engines stay valid.
            if (revision != 1) append("revision=").append(revision).append('\n')
            for ((name, value) in settings.toSortedMap()) {
                append("set ").append(name.length).append(':').append(name).append('=')
                when (value) {
                    is SettingValue.Numeric -> append("n").append(java.lang.Double.doubleToLongBits(value.value))
                    is SettingValue.Text -> append("t").append(value.value.length).append(':').append(value.value)
                }
                append('\n')
            }
        }
    }

    /** Hex SHA-256 of [canonical]; used as the cache file name. */
    val hash: String by lazy {
        MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** Reads the source's size and modified time. Throws [java.io.IOException] if the source is missing. */
        fun of(
            job: FrameJob, engineId: String, engineVersion: String, previewSize: Int, input: PreviewInput = PreviewInput.Full,
            revision: Int = 1,
        ): PreviewKey = PreviewKey(
            source = job.source.toAbsolutePath().normalize().toString(),
            sourceSize = Files.size(job.source),
            sourceModifiedMillis = Files.getLastModifiedTime(job.source).toMillis(),
            engineId = engineId,
            engineVersion = engineVersion,
            settings = job.settings,
            previewSize = previewSize,
            input = input,
            revision = revision,
        )
    }
}

internal fun Path.isJpeg(): Boolean = try {
    val size = Files.size(this)
    if (size < 4) false else Files.newByteChannel(this).use { ch ->
        val b = java.nio.ByteBuffer.allocate(2)
        ch.read(b)
        val head = b.array().copyOf()
        b.clear()
        ch.position(size - 2)
        ch.read(b)
        head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() &&
            b.array()[0] == 0xFF.toByte() && b.array()[1] == 0xD9.toByte()
    }
} catch (_: java.io.IOException) {
    false
}
