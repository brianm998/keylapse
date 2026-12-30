package io.github.brianm998.keylapse.corpus.github

import io.github.brianm998.keylapse.corpus.CorpusSequence
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One pack of a sequence as the catalogue lists it. */
@Serializable
data class RemotePack(val name: String, val release: String, val size: Long, val firstFrame: Int, val lastFrame: Int)

@Serializable
data class RemotePacks(val formatVersion: Int, val sequenceId: String, val packs: List<RemotePack>)

/**
 * The catalogue in the repository [DESIGN]: `sequences/<id>/sequence.json` (the manifest, settings and cases) and
 * `sequences/<id>/packs.json` (which pack holds which frames, and in which release). Both are written only after every
 * pack is in its release and verified; `sequence.json` is written last.
 */
object RemoteCatalogue {
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = false }
    private val NAME = Regex("[A-Za-z0-9._-]{1,200}")
    private val ID = Regex("[0-9a-f]{64}")

    fun isSequenceId(id: String) = ID.matches(id)

    fun sequencePath(id: String) = "sequences/$id/sequence.json"

    fun packsPath(id: String) = "sequences/$id/packs.json"

    fun encode(plan: UploadPlan): String = json.encodeToString(
        RemotePacks.serializer(),
        RemotePacks(1, plan.sequenceId, plan.packs.map { RemotePack(it.name, it.release, it.size, it.firstFrame, it.lastFrame) }),
    )

    /** Reads packs.json and checks it against [sequence]: names are plain, and the packs cover frames 1..n once, in order. */
    fun decode(text: String, sequence: CorpusSequence): RemotePacks {
        val packs = decodeLoose(text)
        if (packs.sequenceId != sequence.id) throw GithubRefused("The catalogue's pack list belongs to another sequence.")
        var next = 1
        for (p in packs.packs) {
            if (p.firstFrame != next || p.lastFrame < p.firstFrame) throw GithubRefused("The catalogue's pack list does not cover the frames in order.")
            next = p.lastFrame + 1
        }
        if (next != sequence.frames.size + 1) throw GithubRefused("The catalogue's pack list does not cover every frame.")
        return packs
    }

    /** Reads packs.json and checks the format and the names, without a manifest. Used to finish removing a sequence. */
    fun decodeLoose(text: String): RemotePacks {
        val packs = try {
            json.decodeFromString(RemotePacks.serializer(), text)
        } catch (e: Exception) {
            throw GithubRefused("The catalogue's pack list is damaged.")
        }
        if (packs.formatVersion != 1) throw GithubRefused("The catalogue's pack list is from another format version (${packs.formatVersion}).")
        if (!isSequenceId(packs.sequenceId)) throw GithubRefused("The catalogue's pack list has an invalid sequence ID.")
        for (p in packs.packs) {
            if (!NAME.matches(p.name) || !NAME.matches(p.release) || p.size <= 0) throw GithubRefused("The catalogue's pack list has an invalid entry.")
        }
        return packs
    }
}
