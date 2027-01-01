package io.github.brianm998.keylapse.platform

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

private fun elf(machine: Int) = ByteArray(64).also {
    it[0] = 0x7F; it[1] = 'E'.code.toByte(); it[2] = 'L'.code.toByte(); it[3] = 'F'.code.toByte()
    it[4] = 2; it[5] = 1; it[18] = machine.toByte(); it[19] = (machine shr 8).toByte()
}

private fun machO(cpu: Long) = ByteArray(32).also {
    it[0] = 0xCF.toByte(); it[1] = 0xFA.toByte(); it[2] = 0xED.toByte(); it[3] = 0xFE.toByte()
    for (i in 0 until 4) it[4 + i] = (cpu shr (8 * i)).toByte()
}

private fun fat(vararg cpus: Long) = ByteArray(8 + 20 * cpus.size).also {
    it[0] = 0xCA.toByte(); it[1] = 0xFE.toByte(); it[2] = 0xBA.toByte(); it[3] = 0xBE.toByte()
    it[7] = cpus.size.toByte()
    cpus.forEachIndexed { n, c -> for (i in 0 until 4) it[8 + 20 * n + i] = (c shr (8 * (3 - i))).toByte() }
}

private fun pe(machine: Int) = ByteArray(256).also {
    it[0] = 'M'.code.toByte(); it[1] = 'Z'.code.toByte(); it[0x3C] = 0x80.toByte()
    it[0x80] = 'P'.code.toByte(); it[0x81] = 'E'.code.toByte()
    it[0x84] = machine.toByte(); it[0x85] = (machine shr 8).toByte()
}

private val X64 = 0x01000007L
private val ARM = 0x0100000CL

class ExecutableHeaderTest {
    @Test
    fun `reads each format`() {
        assertEquals(setOf(CpuArch.X86_64), ExecutableHeader.architectures(elf(0x3E)))
        assertEquals(setOf(CpuArch.ARM64), ExecutableHeader.architectures(elf(0xB7)))
        assertEquals(setOf(CpuArch.X86_64), ExecutableHeader.architectures(machO(X64)))
        assertEquals(setOf(CpuArch.ARM64), ExecutableHeader.architectures(machO(ARM)))
        assertEquals(setOf(CpuArch.X86_64, CpuArch.ARM64), ExecutableHeader.architectures(fat(X64, ARM)))
        assertEquals(setOf(CpuArch.X86_64), ExecutableHeader.architectures(pe(0x8664)))
        assertEquals(setOf(CpuArch.ARM64), ExecutableHeader.architectures(pe(0xAA64)))
        assertEquals(setOf(CpuArch.NEUTRAL), ExecutableHeader.architectures("#!/usr/bin/perl\n".toByteArray()))
    }

    @Test
    fun `rejects unknown data and java class files`() {
        assertNull(ExecutableHeader.architectures("hello world".toByteArray()))
        assertNull(ExecutableHeader.architectures(bytes(0xCA, 0xFE, 0xBA, 0xBE, 0, 0, 0, 0x41)))
        assertNull(ExecutableHeader.architectures(ByteArray(0)))
    }
}

class FakeEnv(
    val files: MutableMap<Path, ByteArray> = mutableMapOf(),
    val outputs: MutableMap<Path, ProbeOutput?> = mutableMapOf(),
) : ToolEnvironment {
    fun add(path: String, head: ByteArray, out: String = "1.2.3\n", exit: Int = 0): Path {
        val p = Path.of(path)
        files[p] = head
        outputs[p] = ProbeOutput(exit, out)
        return p
    }

    override fun isExecutableFile(path: Path) = path in files
    override fun readHead(path: Path, max: Int) = files[path]
    override fun run(path: Path, args: List<String>) = outputs[path]
}

class ToolDiscoveryTest {
    private val home = Path.of("/home/u")

    private fun mac(env: FakeEnv) = ToolDiscovery(OperatingSystem.MACOS, MacToolLocator(home), env)
    private fun linux(env: FakeEnv) = ToolDiscovery(OperatingSystem.LINUX, LinuxToolLocator(home), env)
    private fun windows(env: FakeEnv) =
        ToolDiscovery(OperatingSystem.WINDOWS, WindowsToolLocator(Path.of("C:\\Users\\u"), emptyMap()), env)

    @Test
    fun `bundle between override and PATH on every platform`() {
        for (os in OperatingSystem.entries) {
            val locator = Platform.forSystem(os, home, emptyMap()).tools
            val env = FakeEnv()
            val bundle = Path.of("app resources", "tools")
            val discovery = ToolDiscovery(os, locator, env, bundle)
            for (tool in Tool.entries) {
                val name = locator.executableNames(tool).first()
                val path = env.add("system/$name", elf(0x3E))
                val packaged = env.add(bundle.resolve(name).toString(), elf(0x3E))
                val result = assertIs<ToolResult.Found>(discovery.find(tool, null, "system"))
                assertEquals(if (tool == Tool.RAWTHERAPEE) path else packaged, result.path)
                if (tool != Tool.RAWTHERAPEE) assertEquals(ToolSource.BUNDLED, result.source)
                val user = env.add("custom/$name", elf(0x3E))
                assertEquals(user, assertIs<ToolResult.Found>(discovery.find(tool, user.parent, "system")).path)
                env.outputs[user] = null
                assertIs<ToolResult.Broken>(discovery.find(tool, user, "system"))
                env.outputs[packaged] = null
                assertEquals(path, assertIs<ToolResult.Found>(discovery.find(tool, null, "system")).path)
            }
        }
    }

    @Test
    fun `user path wins over PATH`() {
        val env = FakeEnv()
        val user = env.add("/custom/ffmpeg", elf(0x3E), "ffmpeg version 7.1 Copyright")
        env.add("/usr/bin/ffmpeg", elf(0x3E))
        val r = assertIs<ToolResult.Found>(linux(env).find(Tool.FFMPEG, Path.of("/custom/ffmpeg"), "/usr/bin"))
        assertEquals(user, r.path)
        assertEquals("7.1", r.version)
        assertEquals(ToolSource.USER_PATH, r.source)
    }

    @Test
    fun `user folder is searched for the program`() {
        val env = FakeEnv()
        val p = env.add("/custom/ffprobe", elf(0xB7))
        val r = assertIs<ToolResult.Found>(linux(env).find(Tool.FFPROBE, Path.of("/custom")))
        assertEquals(p, r.path)
        assertEquals(setOf(CpuArch.ARM64), r.architectures)
    }

    @Test
    fun `PATH then usual places`() {
        val env = FakeEnv()
        val usual = env.add("/usr/local/bin/ffmpeg", elf(0x3E))
        assertEquals(ToolSource.USUAL_PLACE, assertIs<ToolResult.Found>(linux(env).find(Tool.FFMPEG, null, "/nope:/bin")).source)
        val onPath = env.add("/opt/x/ffmpeg", elf(0x3E))
        val r = assertIs<ToolResult.Found>(linux(env).find(Tool.FFMPEG, null, "/nope:/opt/x"))
        assertEquals(onPath, r.path)
        assertEquals(ToolSource.PATH, r.source)
        assertNotNull(usual)
    }

    @Test
    fun `missing lists what was searched`() {
        val r = assertIs<ToolResult.Missing>(linux(FakeEnv()).find(Tool.EXIFTOOL, null, "/a"))
        assertTrue(Path.of("/a/exiftool") in r.searched)
        assertTrue(Path.of("/usr/bin/exiftool") in r.searched)
    }

    @Test
    fun `broken reasons`() {
        val env = FakeEnv()
        env.add("/usr/bin/ffmpeg", "just text".toByteArray())
        assertEquals("not a recognised program file", assertIs<ToolResult.Broken>(linux(env).find(Tool.FFMPEG)).reason)
        env.add("/usr/bin/ffprobe", elf(0x3E), exit = 3)
        assertTrue(assertIs<ToolResult.Broken>(linux(env).find(Tool.FFPROBE)).reason.contains("3"))
        env.add("/usr/bin/exiftool", "#!/usr/bin/perl".toByteArray())
        env.outputs[Path.of("/usr/bin/exiftool")] = null
        assertIs<ToolResult.Broken>(linux(env).find(Tool.EXIFTOOL))
    }

    @Test
    fun `broken user program is not replaced`() {
        val env = FakeEnv()
        env.add("/custom/ffmpeg", elf(0x3E), exit = 1)
        env.add("/usr/bin/ffmpeg", elf(0x3E))
        assertIs<ToolResult.Broken>(linux(env).find(Tool.FFMPEG, Path.of("/custom/ffmpeg"), "/usr/bin"))
    }

    @Test
    fun `intel only program is flagged on a mac but not elsewhere`() {
        val env = FakeEnv()
        env.add("/usr/local/bin/ffmpeg", machO(X64))
        env.add("/opt/homebrew/bin/ffprobe", fat(X64, ARM))
        env.add("/usr/local/bin/exiftool", "#!/usr/bin/perl\n".toByteArray())
        assertTrue(assertIs<ToolResult.Found>(mac(env).find(Tool.FFMPEG)).intelOnly)
        assertFalse(assertIs<ToolResult.Found>(mac(env).find(Tool.FFPROBE)).intelOnly)
        val script = assertIs<ToolResult.Found>(mac(env).find(Tool.EXIFTOOL))
        assertFalse(script.intelOnly)
        assertEquals(setOf(CpuArch.NEUTRAL), script.architectures)
        val lenv = FakeEnv()
        lenv.add("/usr/bin/ffmpeg", elf(0x3E))
        assertFalse(assertIs<ToolResult.Found>(linux(lenv).find(Tool.FFMPEG)).intelOnly)
    }

    @Test
    fun `mac app bundle is searched for rawtherapee`() {
        val env = FakeEnv()
        val p = env.add("/Applications/RawTherapee.app/Contents/MacOS/rawtherapee-cli", machO(ARM), "RawTherapee, version 5.11")
        val r = assertIs<ToolResult.Found>(mac(env).find(Tool.RAWTHERAPEE))
        assertEquals(p, r.path)
        assertEquals("5.11", r.version)
    }

    @Test
    fun `windows uses exe names and semicolon PATH`() {
        val env = FakeEnv()
        val p = env.add("C:\\ffmpeg\\bin/ffmpeg.exe", pe(0x8664))
        val r = assertIs<ToolResult.Found>(windows(env).find(Tool.FFMPEG, null, "C:\\other;C:\\ffmpeg\\bin"))
        assertEquals(p, r.path)
        assertEquals(setOf(CpuArch.X86_64), r.architectures)
    }
}

class AppDirsTest {
    @Test
    fun `each system has its own folders`() {
        val mac = MacAppDirs(Path.of("/Users/u"))
        assertEquals(Path.of("/Users/u/Library/Application Support/Keylapse"), mac.dataDir)
        assertEquals(Path.of("/Users/u/Library/Caches/Keylapse"), mac.cacheDir)
        val home = Path.of("/home/u")
        assertEquals(Path.of("/home/u/.local/share/keylapse"), LinuxAppDirs(home, emptyMap()).dataDir)
        assertEquals(Path.of("/home/u/.cache/keylapse"), LinuxAppDirs(home, emptyMap()).cacheDir)
        val xdg = LinuxAppDirs(home, mapOf("XDG_DATA_HOME" to "/x/d", "XDG_CACHE_HOME" to "/x/c"))
        assertEquals(Path.of("/x/d/keylapse"), xdg.dataDir)
        assertEquals(Path.of("/x/c/keylapse"), xdg.cacheDir)
        val win = WindowsAppDirs(home, mapOf("APPDATA" to "/r", "LOCALAPPDATA" to "/l"))
        assertEquals(Path.of("/r/Keylapse"), win.dataDir)
        assertEquals(Path.of("/l/Keylapse/Cache"), win.cacheDir)
        assertEquals(Path.of("/Users/u/.config/keylapse"), mac.configDir)
        assertEquals(Path.of("/home/u/.config/keylapse"), LinuxAppDirs(home, mapOf("XDG_DATA_HOME" to "/x/d")).configDir)
        assertEquals(Path.of("/home/u/.config/keylapse"), win.configDir)
    }

    @Test
    fun `one place picks the system`() {
        val env = emptyMap<String, String>()
        val home = Path.of("/h")
        assertTrue(Platform.forSystem(OperatingSystem.MACOS, home, env).cloner is MacFileCloner)
        assertTrue(Platform.forSystem(OperatingSystem.LINUX, home, env).cloner is LinuxFileCloner)
        assertTrue(Platform.forSystem(OperatingSystem.WINDOWS, home, env).cloner is WindowsFileCloner)
        assertEquals(FileDialogKind.NATIVE_PANEL, Platform.forSystem(OperatingSystem.MACOS, home, env).fileDialog)
        assertEquals(FileDialogKind.SWING, Platform.forSystem(OperatingSystem.LINUX, home, env).fileDialog)
        assertEquals(FileDialogKind.SWING, Platform.forSystem(OperatingSystem.WINDOWS, home, env).fileDialog)
        assertEquals(OperatingSystem.MACOS, OperatingSystem.fromName("Mac OS X"))
        assertEquals(OperatingSystem.WINDOWS, OperatingSystem.fromName("Windows 11"))
        assertEquals(OperatingSystem.LINUX, OperatingSystem.fromName("Linux"))
    }

    @Test
    fun `free space is reported for a missing folder via its parent`() {
        val dir = Files.createTempDirectory("ks")
        val free = FileStoreDiskSpace.freeBytes(dir.resolve("a/b"))
        assertNotNull(free)
        assertTrue(free > 0)
    }
}

class FileClonerTest {
    private fun setup(): Triple<Path, Path, Path> {
        val root = Files.createTempDirectory("kc")
        val src = root.resolve("in").createDirectories().resolve("a.bin")
        src.writeText("hello")
        return Triple(root, src, root.resolve("out").createDirectories())
    }

    @Test
    fun `uses the clone command when it works`() {
        val (_, src, out) = setup()
        var seen: List<String>? = null
        val runner = CommandRunner { cmd ->
            seen = cmd
            Files.copy(src, Path.of(cmd.last())); 0
        }
        val m = MacFileCloner(runner, SourceFolderGuard()).clone(src, out.resolve("b.bin"))
        assertEquals(CloneMethod.CLONED, m)
        assertEquals(listOf("cp", "-c"), seen!!.take(2))
        assertEquals("hello", out.resolve("b.bin").readText())
    }

    @Test
    fun `falls back to a copy when the command fails or lies`() {
        val (_, src, out) = setup()
        val fails = CommandRunner { 1 }
        assertEquals(CloneMethod.COPIED, LinuxFileCloner(fails, SourceFolderGuard()).clone(src, out.resolve("b")))
        val lies = CommandRunner { 0 } // exit 0 but nothing written
        assertEquals(CloneMethod.COPIED, MacFileCloner(lies, SourceFolderGuard()).clone(src, out.resolve("c")))
        val missing = CommandRunner { null }
        assertEquals(CloneMethod.COPIED, MacFileCloner(missing, SourceFolderGuard()).clone(src, out.resolve("d")))
        assertEquals(CloneMethod.COPIED, WindowsFileCloner(SourceFolderGuard()).clone(src, out.resolve("e")))
        assertEquals("hello", out.resolve("e").readText())
    }

    @Test
    fun `refuses to write inside a source folder`() {
        val (root, src, _) = setup()
        root.resolve("in").resolve(".keylapse-source").createFile()
        var ran = false
        val cloner = MacFileCloner({ ran = true; 0 }, SourceFolderGuard())
        assertFailsWith<SourceFolderViolation> { cloner.clone(src, root.resolve("in").resolve("sub").resolve("x")) }
        assertFailsWith<SourceFolderViolation> { WindowsFileCloner(SourceFolderGuard()).clone(src, root.resolve("in").resolve("x")) }
        assertFalse(ran)
        assertFalse(Files.exists(root.resolve("in").resolve("x")))
    }
}

class PrivateFilesTest {
    @Test
    fun `a private temp file is owner only from its creation`(@org.junit.jupiter.api.io.TempDir dir: Path) {
        val os = OperatingSystem.fromName(System.getProperty("os.name"))
        val file = PrivateFiles.createOwnerOnly(os, dir, "x-", ".tmp")
        assertTrue(java.nio.file.Files.isRegularFile(file))
        if (os != OperatingSystem.WINDOWS) {
            assertEquals(
                "rw-------",
                java.nio.file.attribute.PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(file)),
            )
        } else {
            val acl = java.nio.file.Files.getFileAttributeView(file, java.nio.file.attribute.AclFileAttributeView::class.java)
            assertEquals(1, acl.acl.size)
        }
    }

    // ---- opening finished files ----

    private class Calls : ProgramLauncher {
        val commands = ArrayList<Pair<List<String>, Boolean>>()
        var fail: (List<String>) -> Boolean = { false }

        override fun launch(command: List<String>, trustExit: Boolean): String? {
            commands += command to trustExit
            return if (fail(command)) NO_PROGRAM else null
        }
    }

    // Windows forbids double quotes in names, so it gets the same name without them.
    private val awkward =
        if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
            Path.of("/Users/ann/My Videos/it's, quoted Zürich – 日本/clip, v2.mov")
        } else {
            Path.of("/Users/ann/My Videos/it's, \"quoted\" Zürich – 日本/clip, v2.mov")
        }

    private fun opener(os: OperatingSystem, calls: Calls, desktop: DesktopOpener = DesktopOpener { true }, exists: Boolean = true) =
        Platform.forSystem(os, Path.of("/home/u"), emptyMap(), launcher = calls, desktop = desktop, exists = { exists }).opener

    @Test fun macOpensAndRevealsWithOpenAndOneArgumentPerPath() {
        val calls = Calls()
        val o = opener(OperatingSystem.MACOS, calls)
        assertEquals("Show in Finder", o.revealLabel)
        assertNull(o.open(awkward))
        assertNull(o.reveal(awkward))
        val a = awkward.toAbsolutePath().toString()
        assertEquals(listOf(listOf("/usr/bin/open", a), listOf("/usr/bin/open", "-R", a)), calls.commands.map { it.first })
    }

    @Test fun windowsOpensThroughDesktopAndRevealsWithSelectWithoutReadingTheExitCode() {
        val calls = Calls()
        val opened = ArrayList<java.io.File>()
        val o = opener(OperatingSystem.WINDOWS, calls, DesktopOpener { opened += it; true })
        assertEquals("Show in File Explorer", o.revealLabel)
        assertNull(o.open(awkward))
        assertEquals(listOf(awkward.toAbsolutePath().toFile()), opened)
        assertNull(o.reveal(awkward))
        assertEquals(listOf(listOf("explorer.exe", "/select,${awkward.toAbsolutePath()}") to false), calls.commands)
        assertEquals("No program could open this file.", opener(OperatingSystem.WINDOWS, calls, DesktopOpener { false }).open(awkward))
    }

    @Test fun linuxOpensWithXdgOpenAndRevealsThroughTheFileManagerServiceThenTheParentFolder() {
        val calls = Calls()
        val o = opener(OperatingSystem.LINUX, calls)
        assertEquals("Show in folder", o.revealLabel)
        assertNull(o.open(awkward))
        assertNull(o.reveal(awkward))
        val a = awkward.toAbsolutePath()
        assertEquals(listOf("xdg-open", a.toString()), calls.commands[0].first)
        val show = calls.commands[1].first
        assertEquals("gdbus", show[0])
        assertTrue("org.freedesktop.FileManager1.ShowItems" in show)
        assertEquals("['${a.toUri()}']", show[show.size - 2])
        assertTrue(show[show.size - 2].contains("%20"), "the space is escaped in the URI")
        assertEquals(2, calls.commands.size)

        calls.commands.clear()
        calls.fail = { it[0] == "gdbus" }
        assertNull(o.reveal(awkward))
        assertEquals(listOf("xdg-open", a.parent.toString()), calls.commands.last().first)
    }

    @Test fun aMissingFileIsNotOpenedOnAnySystemAndAFailingLauncherGivesTheReason() {
        for (os in OperatingSystem.entries) {
            val calls = Calls()
            val o = opener(os, calls, exists = false)
            assertEquals("This file is no longer there.", o.open(awkward))
            assertEquals("This file is no longer there.", o.reveal(awkward))
            assertTrue(calls.commands.isEmpty())
        }
        val failing = Calls().apply { fail = { true } }
        assertEquals("No program could open this file.", opener(OperatingSystem.MACOS, failing).open(awkward))
        assertEquals("No program could open this file.", opener(OperatingSystem.LINUX, failing).open(awkward))
    }
}
