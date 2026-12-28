package io.github.brianm998.keylapse.process

import java.nio.file.Path

/** Windows refuses command lines over 32,767 characters; stay well under that. */
const val WINDOWS_SAFE_COMMAND_LENGTH = 30_000

/**
 * The most characters one command line may hold on any system. It is the Windows limit,
 * because that is the smallest of the three.
 */
const val DEFAULT_MAX_COMMAND_LENGTH = WINDOWS_SAFE_COMMAND_LENGTH

/**
 * The most characters [argument] can take up on a command line: its own length, a worst-case
 * backslash for every quote or backslash, two quote marks and the separating space.
 */
fun commandLengthOf(argument: String): Int =
    argument.length + argument.count { it == '"' || it == '\\' } + 3

/**
 * Splits [items] into consecutive batches so each batch has at most [maxCount] items and the
 * arguments fit in [maxCommandLength] characters together with [fixedArguments] (the program
 * and the arguments every batch repeats). Order is kept, and no batch is empty.
 *
 * An item that cannot fit even alone raises [IllegalArgumentException], because running it
 * would fail anyway.
 */
fun <T> batchArguments(
    items: List<T>,
    argumentOf: (T) -> String,
    fixedArguments: List<String> = emptyList(),
    maxCount: Int = Int.MAX_VALUE,
    maxCommandLength: Int = DEFAULT_MAX_COMMAND_LENGTH,
): List<List<T>> {
    require(maxCount > 0) { "maxCount must be positive" }
    val fixedLength = fixedArguments.sumOf { commandLengthOf(it) }
    require(fixedLength < maxCommandLength) { "The fixed arguments alone are too long for one command" }
    val batches = ArrayList<List<T>>()
    var current = ArrayList<T>()
    var length = fixedLength
    for (item in items) {
        val cost = commandLengthOf(argumentOf(item))
        require(fixedLength + cost <= maxCommandLength) {
            "One argument is too long for a command line: ${argumentOf(item).take(80)}"
        }
        if (current.isNotEmpty() && (current.size == maxCount || length + cost > maxCommandLength)) {
            batches += current
            current = ArrayList()
            length = fixedLength
        }
        current += item
        length += cost
    }
    if (current.isNotEmpty()) batches += current
    return batches
}

/** [batchArguments] for a list of files. */
fun batchFiles(
    files: List<Path>,
    fixedArguments: List<String> = emptyList(),
    maxCount: Int = Int.MAX_VALUE,
    maxCommandLength: Int = DEFAULT_MAX_COMMAND_LENGTH,
): List<List<Path>> =
    batchArguments(files, { it.toString() }, fixedArguments, maxCount, maxCommandLength)
