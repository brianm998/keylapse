package io.github.brianm998.keylapse.engine

/** Systems the project builds for. Kept here so engine-api needs no I/O module. */
enum class HostSystem { MACOS, LINUX, WINDOWS }

enum class AdobeProgram { DNG_CONVERTER, PHOTOSHOP, LIGHTROOM }

enum class Proof { PROVEN, UNPROVEN }

/**
 * Which Adobe programs may be offered on which system. A path is offered only when it is
 * [Proof.PROVEN] there; evidence is in docs/spikes. Windows stays unproven until
 * docs/spikes/adobe-windows.md records a run on a Windows x86_64 machine.
 * Lightroom is proven on the Mac by Gate A of docs/plans/lightroom-finals.md. It is offered, never the default.
 */
object AdobeSupport {
    private val table: Map<Pair<AdobeProgram, HostSystem>, Proof> = mapOf(
        (AdobeProgram.DNG_CONVERTER to HostSystem.MACOS) to Proof.PROVEN,
        (AdobeProgram.PHOTOSHOP to HostSystem.MACOS) to Proof.PROVEN,
        (AdobeProgram.LIGHTROOM to HostSystem.MACOS) to Proof.PROVEN,
    )

    fun proof(program: AdobeProgram, host: HostSystem): Proof = table[program to host] ?: Proof.UNPROVEN

    fun offered(program: AdobeProgram, host: HostSystem): Boolean = proof(program, host) == Proof.PROVEN
}
