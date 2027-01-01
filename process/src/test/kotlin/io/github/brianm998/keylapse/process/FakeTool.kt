package io.github.brianm998.keylapse.process

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * A small program the tests start with the current JVM, so they behave the same on every system.
 *
 * Modes (first argument):
 * - `hang`: print nothing and sleep.
 * - `silent-hang`: same as hang, named for the stall tests.
 * - `exit CODE`: exit with CODE.
 * - `flood LINES`: write LINES lines to each of stdout and stderr, then exit 0.
 * - `args FILE ARG...`: write each ARG to FILE as UTF-8, one per line, and exit 0.
 * - `write FILE TEXT`: write TEXT to FILE and exit 0.
 * - `grow FILE`: append a byte to FILE every 50 ms forever, printing nothing.
 * - `spawn PIDFILE`: start a `hang` child, write its pid to PIDFILE, then hang.
 * - `progress N`: like `ffmpeg -progress pipe:1`: print frame=1..N blocks on stdout (with a malformed and a repeated
 *   line), one error line on stderr, and exit 0.
 * - `chatter`: print a line every 50 ms forever.
 */
object FakeTool {
    @JvmStatic
    fun main(args: Array<String>) {
        when (args[0]) {
            "hang", "silent-hang" -> Thread.sleep(Long.MAX_VALUE)
            "exit" -> exitProcess(args[1].toInt())
            "flood" -> {
                val n = args[1].toInt()
                val line = "x".repeat(100)
                val err = Thread {
                    for (i in 0 until n) System.err.println("e$i $line")
                    System.err.flush()
                }
                err.start()
                for (i in 0 until n) println("o$i $line")
                System.out.flush()
                err.join()
            }
            "args" -> Files.write(Path.of(args[1]), args.drop(2).joinToString("\n").toByteArray(StandardCharsets.UTF_8))
            "write" -> Files.write(Path.of(args[1]), args[2].toByteArray(StandardCharsets.UTF_8))
            "grow" -> {
                val file = File(args[1])
                while (true) {
                    file.appendBytes(byteArrayOf(1))
                    Thread.sleep(50)
                }
            }
            "spawn" -> {
                val child = ProcessBuilder(command("hang")).inheritIO().start()
                Files.writeString(Path.of(args[1]), child.pid().toString())
                println("spawned")
                System.out.flush()
                Thread.sleep(Long.MAX_VALUE)
            }
            "progress" -> {
                val n = args[1].toInt()
                System.err.println("real error from the tool")
                for (i in 1..n) {
                    println("frame=$i")
                    println("fps=25.0")
                    if (i == 2) println("frame=not-a-number")
                    if (i == 3) println("frame=3")
                    println("progress=" + if (i == n) "end" else "continue")
                    System.out.flush()
                }
                println("a line that is not progress")
                System.out.flush()
            }
            "chatter" -> while (true) {
                println("tick")
                System.out.flush()
                Thread.sleep(50)
            }
            else -> exitProcess(99)
        }
    }

    /** The command that starts this tool with the JVM running the tests. */
    fun command(vararg args: String): List<String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val classpath = System.getProperty("keylapse.test.classpath") ?: System.getProperty("java.class.path")
        return listOf(java, "-Xshare:auto", "-cp", classpath, FakeTool::class.java.name) + args
    }
}
