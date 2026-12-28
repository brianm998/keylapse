package io.github.brianm998.keylapse.process

import java.io.BufferedWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * The log of one job: every line of standard output and error goes to a file as it arrives,
 * and the last [tailLines] lines are kept in memory. Safe to call from several threads.
 *
 * File lines look like `out| text`, `err| text` or `-- note`.
 */
class JobLog(val path: Path, private val tailLines: Int = DEFAULT_TAIL_LINES) : AutoCloseable {
    private val writer: BufferedWriter
    private val tail = ArrayDeque<String>()
    private var lastFlush = System.nanoTime()
    private var closed = false

    init {
        require(tailLines > 0) { "tailLines must be positive" }
        path.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)
    }

    /** One line of output from [stream] (`out` or `err`). */
    @Synchronized
    fun line(stream: String, text: String) {
        val entry = "$stream| $text"
        if (tail.size == tailLines) tail.removeFirst()
        tail.addLast(entry)
        write(entry)
    }

    /** A line written by the runner itself, such as the command or the way the job ended. */
    @Synchronized
    fun note(text: String) = write("-- $text")

    /** The last lines of output, oldest first, each prefixed with its stream. */
    @Synchronized
    fun tail(): List<String> = tail.toList()

    @Synchronized
    fun flush() {
        if (!closed) writer.flush()
        lastFlush = System.nanoTime()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        writer.flush()
        writer.close()
        closed = true
    }

    private fun write(entry: String) {
        if (closed) return
        writer.write(entry)
        writer.newLine()
        // Flush often enough that a hung job's log can be read, but not for every line.
        if (System.nanoTime() - lastFlush > FLUSH_INTERVAL_NANOS) flush()
    }

    companion object {
        const val DEFAULT_TAIL_LINES = 200
        private const val FLUSH_INTERVAL_NANOS = 200_000_000L
    }
}
