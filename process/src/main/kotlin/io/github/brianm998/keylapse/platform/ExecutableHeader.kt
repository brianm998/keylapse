package io.github.brianm998.keylapse.platform

enum class CpuArch { X86_64, ARM64, X86, OTHER, NEUTRAL }

/** Reads Mach-O (thin and fat), ELF and PE headers, and "#!" scripts, without calling `file`. */
object ExecutableHeader {
    /** The architectures in [head] (the first bytes of the file), or null if the format is not recognised. */
    fun architectures(head: ByteArray): Set<CpuArch>? {
        if (head.size >= 2 && head[0] == '#'.code.toByte() && head[1] == '!'.code.toByte()) return setOf(CpuArch.NEUTRAL)
        if (head.size >= 20 && u8(head, 0) == 0x7F && head[1] == 'E'.code.toByte() &&
            head[2] == 'L'.code.toByte() && head[3] == 'F'.code.toByte()
        ) {
            val big = u8(head, 5) == 2
            val machine = u16(head, 18, big)
            return setOf(
                when (machine) {
                    0x3E -> CpuArch.X86_64
                    0xB7 -> CpuArch.ARM64
                    0x03 -> CpuArch.X86
                    else -> CpuArch.OTHER
                },
            )
        }
        if (head.size >= 8) {
            val magicBE = u32(head, 0, true)
            when (magicBE) {
                0xCFFAEDFEL, 0xCEFAEDFEL -> return setOf(machO(u32(head, 4, false)))
                0xCAFEBABEL, 0xCAFEBABFL -> return fat(head, entrySize = if (magicBE == 0xCAFEBABEL) 20 else 32)
            }
        }
        if (head.size >= 0x40 && head[0] == 'M'.code.toByte() && head[1] == 'Z'.code.toByte()) {
            val pe = u32(head, 0x3C, false).toInt()
            if (pe < 0 || pe + 6 > head.size) return null
            if (head[pe] != 'P'.code.toByte() || head[pe + 1] != 'E'.code.toByte() ||
                head[pe + 2].toInt() != 0 || head[pe + 3].toInt() != 0
            ) {
                return null
            }
            return setOf(
                when (u16(head, pe + 4, false)) {
                    0x8664 -> CpuArch.X86_64
                    0xAA64 -> CpuArch.ARM64
                    0x14C -> CpuArch.X86
                    else -> CpuArch.OTHER
                },
            )
        }
        return null
    }

    private fun machO(cpuType: Long): CpuArch = when (cpuType) {
        0x01000007L -> CpuArch.X86_64
        0x0100000CL -> CpuArch.ARM64
        7L -> CpuArch.X86
        else -> CpuArch.OTHER
    }

    private fun fat(head: ByteArray, entrySize: Int): Set<CpuArch>? {
        val count = u32(head, 4, true)
        // Java class files share the 0xCAFEBABE magic; their next field is a version of 45 or more.
        if (count < 1 || count > 20) return null
        val result = mutableSetOf<CpuArch>()
        for (i in 0 until count.toInt()) {
            val off = 8 + i * entrySize
            if (off + 4 > head.size) return null
            result += machO(u32(head, off, true))
        }
        return result
    }

    private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xFF
    private fun u16(b: ByteArray, o: Int, big: Boolean): Int =
        if (big) (u8(b, o) shl 8) or u8(b, o + 1) else (u8(b, o + 1) shl 8) or u8(b, o)

    private fun u32(b: ByteArray, o: Int, big: Boolean): Long {
        var v = 0L
        for (i in 0 until 4) {
            val byte = u8(b, if (big) o + i else o + 3 - i).toLong()
            v = (v shl 8) or byte
        }
        return v
    }
}
