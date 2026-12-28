package io.github.brianm998.keylapse.cli

const val VERSION = "0.1.0-SNAPSHOT"

fun usage(): String = "keylapse $VERSION\nUsage: keylapse [--version | --help]"

fun main(args: Array<String>) {
    println(usage())
    if (args.isNotEmpty() && args[0] !in setOf("--version", "--help", "-h")) {
        System.err.println("Unknown argument: ${args[0]}")
        kotlin.system.exitProcess(2)
    }
}
