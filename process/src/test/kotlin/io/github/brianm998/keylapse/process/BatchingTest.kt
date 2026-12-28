package io.github.brianm998.keylapse.process

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BatchingTest {
    private val names = (1..10).map { "f$it" }

    @Test
    fun `splits by count and keeps order`() {
        val batches = batchArguments(names, { it }, maxCount = 4)
        assertEquals(listOf(4, 4, 2), batches.map { it.size })
        assertEquals(names, batches.flatten())
    }

    @Test
    fun `splits by total command length`() {
        // Each "fN" costs 2 + 3 = 5 (6 for f10); fixed "prog" costs 7.
        val batches = batchArguments(names, { it }, fixedArguments = listOf("prog"), maxCommandLength = 23)
        assertEquals(names, batches.flatten())
        for (b in batches) assertTrue(7 + b.sumOf { commandLengthOf(it) } <= 23)
        assertTrue(batches.size > 1)
    }

    @Test
    fun `long paths stay under the windows limit`() {
        val files = (1..2000).map { Path.of("some", "folder with spaces", "photo $it ${"x".repeat(100)}.tif") }
        val batches = batchFiles(files, fixedArguments = listOf("tool", "-o", "out"))
        assertEquals(files, batches.flatten())
        assertTrue(batches.size > 1)
        for (b in batches) {
            val length = listOf("tool", "-o", "out").sumOf { commandLengthOf(it) } + b.sumOf { commandLengthOf(it.toString()) }
            assertTrue(length <= WINDOWS_SAFE_COMMAND_LENGTH)
        }
        assertTrue(WINDOWS_SAFE_COMMAND_LENGTH < 32_000)
    }

    @Test
    fun `empty input gives no batches and one oversize item is refused`() {
        assertEquals(emptyList(), batchArguments(emptyList<String>(), { it }))
        assertFailsWith<IllegalArgumentException> { batchArguments(listOf("x".repeat(50)), { it }, maxCommandLength = 20) }
    }

    @Test
    fun `quotes and backslashes count extra`() {
        assertEquals(1 + 3, commandLengthOf("a"))
        assertEquals(2 + 2 + 3, commandLengthOf("\"\\"))
    }
}
