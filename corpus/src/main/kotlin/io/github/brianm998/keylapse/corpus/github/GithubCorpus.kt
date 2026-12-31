package io.github.brianm998.keylapse.corpus.github

import io.github.brianm998.keylapse.corpus.CorpusFile
import io.github.brianm998.keylapse.corpus.CorpusFormatException
import io.github.brianm998.keylapse.corpus.CorpusSequence
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

@Serializable
private data class RepoDto(@SerialName("private") val isPrivate: Boolean? = null)

@Serializable
private data class UserDto(val login: String)

@Serializable
private data class ReleaseDto(val id: Long)

@Serializable
private data class AssetDto(val id: Long, val name: String, val size: Long, val state: String? = null)

@Serializable
private data class ContentDto(val sha: String, val content: String? = null, val encoding: String? = null)

@Serializable
private data class ListedDto(val name: String, val type: String? = null)

@Serializable
private data class DeleteDto(val message: String, val sha: String)

@Serializable
private data class PutDto(val message: String, val content: String, val sha: String? = null)

@Serializable
private data class NewReleaseDto(
    @SerialName("tag_name") val tagName: String,
    val name: String,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
)

class UploadResult(val plan: UploadPlan, val packsUploaded: Int, val packsSkipped: Int)

class FetchResult(val frames: List<Path>, val packsDownloaded: Int, val packsReused: Int)

/**
 * The private repository that holds the corpus [DESIGN]. Photos are packs in release files; the catalogue is ordinary files.
 * Uploads and downloads go pack by pack and continue where they stopped. Nothing is logged here; [progress] gets plain text.
 */
class GithubCorpus(
    private val client: GithubClient,
    /** `owner/name`. */
    private val repository: String,
    private val planner: PackPlanner = PackPlanner(),
) {
    init {
        if (!REPO.matches(repository)) throw GithubRefused("The repository must be written owner/name.")
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val repoPath get() = "/repos/$repository"

    /** Size, pack count, release count and whether the upload fits the limits and [capBytes]. Reads no photo. */
    fun plan(sequence: CorpusSequence, capBytes: Long?): UploadPlan = planner.plan(sequence.id, sequence.frames, capBytes)

    /**
     * Uploads [sequence] whose frames are the local [frameFiles] (sequence order). Refuses before any upload when the plan does
     * not fit or the repository is not confirmed private. Packs already in their release (name and size) are kept. The
     * catalogue is written only when every pack is there and verified.
     */
    fun upload(
        sequence: CorpusSequence,
        frameFiles: List<Path>,
        staging: Path,
        capBytes: Long?,
        isCancelled: () -> Boolean = { false },
        progress: (String) -> Unit = {},
    ): UploadResult {
        if (frameFiles.size != sequence.frames.size) throw GithubRefused("The number of local frames does not match the manifest.")
        val plan = plan(sequence, capBytes)
        if (!plan.fits) throw GithubRefused("Upload refused: " + plan.problems.joinToString(" "))
        requirePrivate()
        Files.createDirectories(staging)
        var uploaded = 0
        var skipped = 0
        val releases = HashMap<String, Long>()
        for (tag in plan.releaseTags) releases[tag] = ensureRelease(tag)
        for (pack in plan.packs) {
            if (isCancelled()) throw GithubInterrupted("Cancelled; the packs uploaded so far are kept.")
            val releaseId = releases.getValue(pack.release)
            val existing = listAssets(releaseId).filter { it.name == pack.name }
            if (existing.any { isComplete(it, pack.size) }) {
                skipped++
                progress("Pack ${pack.number} of ${plan.packCount} is already there.")
                continue
            }
            for (stale in existing) client.request("DELETE", "$repoPath/releases/assets/${stale.id}", accept = setOf(404))
            val part = staging.resolve("${pack.name}.part")
            try {
                PackFormat.write(part, sequence.frames.subList(pack.firstFrame - 1, pack.lastFrame), frameFiles.subList(pack.firstFrame - 1, pack.lastFrame))
                if (Files.size(part) != pack.size) throw GithubRefused("The pack was built with an unexpected size.")
                val reply = client.upload("$repoPath/releases/$releaseId/assets?name=${pack.name}", part)
                val asset = decode<AssetDto>(reply.body)
                if (asset.size != pack.size) throw GithubRefused("GitHub stored pack ${pack.number} with a different size; run it again.")
            } finally {
                Files.deleteIfExists(part)
            }
            uploaded++
            progress("Uploaded pack ${pack.number} of ${plan.packCount}.")
        }
        for (pack in plan.packs) {
            val ok = listAssets(releases.getValue(pack.release)).any { it.name == pack.name && isComplete(it, pack.size) }
            if (!ok) throw GithubRefused("Pack ${pack.number} is not in its release; run the upload again.")
        }
        putFile(RemoteCatalogue.packsPath(sequence.id), RemoteCatalogue.encode(plan))
        putFile(RemoteCatalogue.sequencePath(sequence.id), CorpusFile.encode(sequence))
        progress("The catalogue is updated.")
        return UploadResult(plan, uploaded, skipped)
    }

    /**
     * Downloads the packs that hold frames [start]..[end] (1-based) of [sequenceId] into [packDir] and extracts those frames
     * into [frameDir]. A pack already in [packDir] that verifies is kept; an interrupted download is discarded.
     */
    fun fetchCase(
        sequenceId: String,
        start: Int,
        end: Int,
        packDir: Path,
        frameDir: Path,
        isCancelled: () -> Boolean = { false },
        progress: (String) -> Unit = {},
    ): FetchResult {
        if (!RemoteCatalogue.isSequenceId(sequenceId)) throw GithubRefused("That is not a sequence ID.")
        val sequence = try {
            CorpusFile.decode(getFile(RemoteCatalogue.sequencePath(sequenceId))?.second?.toString(Charsets.UTF_8) ?: throw notThere())
        } catch (e: CorpusFormatException) {
            throw GithubRefused("The catalogue's manifest is not usable: ${e.message}")
        }
        if (sequence.id != sequenceId) throw GithubRefused("The catalogue's manifest belongs to another sequence.")
        val packs = RemoteCatalogue.decode(getFile(RemoteCatalogue.packsPath(sequenceId))?.second?.toString(Charsets.UTF_8) ?: throw notThere(), sequence)
        if (start < 1 || end < start || end > sequence.frames.size) throw GithubRefused("The case $start-$end is outside the sequence's ${sequence.frames.size} frames.")
        Files.createDirectories(packDir)
        val needed = packs.packs.filter { it.lastFrame >= start && it.firstFrame <= end }
        val assetsByTag = HashMap<String, Map<String, AssetDto>>()
        val out = ArrayList<Path>()
        var downloaded = 0
        var reused = 0
        for ((i, pack) in needed.withIndex()) {
            if (isCancelled()) throw GithubInterrupted("Cancelled; the packs downloaded so far are kept.")
            val frames = sequence.frames.subList(pack.firstFrame - 1, pack.lastFrame)
            val local = packDir.resolve(pack.name)
            if (Files.isRegularFile(local) && PackFormat.verify(local, frames)) {
                reused++
            } else {
                Files.deleteIfExists(local)
                val assets = assetsByTag.getOrPut(pack.release) { assetsOf(pack.release) }
                val asset = assets[pack.name]?.takeIf { isComplete(it, pack.size) }
                    ?: throw GithubRefused("Pack ${pack.name} is not in release ${shortTag(pack.release)}; the upload may be unfinished.")
                val part = packDir.resolve("${pack.name}.part")
                try {
                    Files.deleteIfExists(part)
                    client.download("$repoPath/releases/assets/${asset.id}", part)
                    if (Files.size(part) != pack.size || !PackFormat.verify(part, frames)) {
                        throw GithubRefused("Pack ${pack.name} did not arrive intact; run it again.")
                    }
                    Files.move(part, local)
                } finally {
                    Files.deleteIfExists(part)
                }
                downloaded++
            }
            val names = (maxOf(start, pack.firstFrame)..minOf(end, pack.lastFrame)).map { sequence.frames[it - 1].name }
            out += PackFormat.extract(local, names, frameDir)
            progress("Pack ${i + 1} of ${needed.size} is ready.")
        }
        return FetchResult(out, downloaded, reused)
    }

    /** The IDs the catalogue has a folder for, including unfinished or half-removed ones. Empty when there is no catalogue yet. */
    fun remoteIds(): List<String> {
        val r = client.request("GET", "$repoPath/contents/sequences", accept = setOf(404))
        if (r.status == 404) return emptyList()
        val listed = try {
            json.decodeFromString<List<ListedDto>>(r.body)
        } catch (e: Exception) {
            throw GithubRefused("GitHub's answer could not be read.")
        }
        return listed.filter { it.type != "file" && RemoteCatalogue.isSequenceId(it.name) }.map { it.name }.sorted()
    }

    /** The manifest of [id] in the catalogue, or null when there is none (never finished, or being removed). */
    fun remoteManifest(id: String): CorpusSequence? {
        if (!RemoteCatalogue.isSequenceId(id)) throw GithubRefused("That is not a sequence ID.")
        val bytes = getFile(RemoteCatalogue.sequencePath(id))?.second ?: return null
        val sequence = try {
            CorpusFile.decode(bytes.toString(Charsets.UTF_8))
        } catch (e: CorpusFormatException) {
            throw GithubRefused("The catalogue's manifest is not usable: ${e.message}")
        }
        if (sequence.id != id) throw GithubRefused("The catalogue's manifest belongs to another sequence.")
        return sequence
    }

    /** Replaces the manifest (settings and cases) of a sequence that is already complete in the catalogue. */
    fun updateManifest(sequence: CorpusSequence) {
        if (getFile(RemoteCatalogue.sequencePath(sequence.id)) == null) throw notThere()
        putFile(RemoteCatalogue.sequencePath(sequence.id), CorpusFile.encode(sequence))
    }

    /** Names of everything [deleteSequence] would delete: the two catalogue files and the packs listed in packs.json. */
    fun removalList(id: String): List<String> {
        if (!RemoteCatalogue.isSequenceId(id)) throw GithubRefused("That is not a sequence ID.")
        val out = ArrayList<String>()
        if (getFile(RemoteCatalogue.sequencePath(id)) != null) out += RemoteCatalogue.sequencePath(id)
        val packs = readPacks(id)
        if (packs != null) {
            out += packs.packs.map { "pack ${it.name} (release ${it.release})" }
            out += RemoteCatalogue.packsPath(id)
        }
        return out
    }

    /**
     * Deletes a sequence from the repository: the manifest first (so it stops being listed), then the packs named in
     * packs.json, then packs.json. Only those names are touched. Run again after an interruption: what is gone is skipped.
     */
    fun deleteSequence(id: String, progress: (String) -> Unit = {}) {
        if (!RemoteCatalogue.isSequenceId(id)) throw GithubRefused("That is not a sequence ID.")
        deleteFile(RemoteCatalogue.sequencePath(id))
        val packs = readPacks(id)
        if (packs != null) {
            val byRelease = packs.packs.groupBy { it.release }
            for ((tag, list) in byRelease) {
                val release = client.request("GET", "$repoPath/releases/tags/$tag", accept = setOf(404))
                if (release.status == 404) continue
                val assets = listAssets(decode<ReleaseDto>(release.body).id)
                for (pack in list) {
                    for (a in assets.filter { it.name == pack.name }) {
                        client.request("DELETE", "$repoPath/releases/assets/${a.id}", accept = setOf(404))
                    }
                    progress("Deleted pack ${pack.name}.")
                }
            }
            deleteFile(RemoteCatalogue.packsPath(id))
        }
        progress("The catalogue no longer lists ${id.take(12)}.")
    }

    /** The pack list of [id] in the catalogue, or null when there is none. Reads only packs.json. */
    fun remotePacks(id: String): RemotePacks? {
        if (!RemoteCatalogue.isSequenceId(id)) throw GithubRefused("That is not a sequence ID.")
        return readPacks(id)
    }

    private fun readPacks(id: String): RemotePacks? {
        val bytes = getFile(RemoteCatalogue.packsPath(id))?.second ?: return null
        return RemoteCatalogue.decodeLoose(bytes.toString(Charsets.UTF_8)).also {
            if (it.sequenceId != id) throw GithubRefused("The catalogue's pack list belongs to another sequence.")
        }
    }

    private fun deleteFile(path: String) {
        val current = getFile(path) ?: return
        val body = json.encodeToString(DeleteDto.serializer(), DeleteDto("Corpus catalogue: remove $path", current.first))
        client.request("DELETE", "$repoPath/contents/$path", body, accept = setOf(404))
    }

    private fun shortTag(tag: String) = tag.takeLast(8)

    private fun notThere() = GithubRefused("The catalogue has no such sequence (or it was not finished uploading).")

    private fun isComplete(a: AssetDto, size: Long) = a.size == size && (a.state == null || a.state == "uploaded")

    private fun requirePrivate() {
        val repo = decode<RepoDto>(client.request("GET", repoPath).body)
        when (repo.isPrivate) {
            true -> Unit
            false -> throw GithubRefused("The repository $repository is public. The corpus holds real photos, so nothing is uploaded; make it private first.")
            null -> throw GithubRefused("GitHub did not say whether $repository is private; nothing is uploaded.")
        }
    }

    private fun ensureRelease(tag: String): Long {
        val found = client.request("GET", "$repoPath/releases/tags/$tag", accept = setOf(404))
        if (found.status == 200) return decode<ReleaseDto>(found.body).id
        val body = json.encodeToString(NewReleaseDto.serializer(), NewReleaseDto(tag, tag))
        return decode<ReleaseDto>(client.request("POST", "$repoPath/releases", body).body).id
    }

    private fun assetsOf(tag: String): Map<String, AssetDto> {
        val id = decode<ReleaseDto>(client.request("GET", "$repoPath/releases/tags/$tag").body).id
        return listAssets(id).associateBy { it.name }
    }

    private fun listAssets(releaseId: Long): List<AssetDto> {
        val all = ArrayList<AssetDto>()
        var page = 1
        while (true) {
            val chunk = decodeList(client.request("GET", "$repoPath/releases/$releaseId/assets?per_page=$PAGE&page=$page").body)
            all += chunk
            if (chunk.size < PAGE) return all
            page++
        }
    }

    private fun getFile(path: String): Pair<String, ByteArray>? {
        val r = client.request("GET", "$repoPath/contents/$path", accept = setOf(404))
        if (r.status == 404) return null
        val c = decode<ContentDto>(r.body)
        if (c.encoding != "base64" || c.content == null) throw GithubRefused("GitHub did not return the file's content inline (it may be over 1 MB).")
        return c.sha to Base64.getMimeDecoder().decode(c.content)
    }

    private fun putFile(path: String, text: String) {
        val current = getFile(path)
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (current != null && current.second.contentEquals(bytes)) return
        val body = json.encodeToString(PutDto.serializer(), PutDto("Corpus catalogue: $path", Base64.getEncoder().encodeToString(bytes), current?.first))
        client.request("PUT", "$repoPath/contents/$path", body)
    }

    private inline fun <reified T> decode(text: String): T = try {
        json.decodeFromString(text)
    } catch (e: Exception) {
        throw GithubRefused("GitHub's answer could not be read.")
    }

    private fun decodeList(text: String): List<AssetDto> = try {
        json.decodeFromString(text)
    } catch (e: Exception) {
        throw GithubRefused("GitHub's answer could not be read.")
    }

    companion object {
        private const val PAGE = 100
        private val REPO = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")

        /** Resolves a bare repository name through the token's own account; `owner/name` is used as given. */
        fun resolveRepository(client: GithubClient, repository: String): String {
            if ('/' in repository) return repository
            val login = try {
                Json { ignoreUnknownKeys = true }.decodeFromString(UserDto.serializer(), client.request("GET", "/user").body).login
            } catch (e: IOException) {
                throw GithubRefused("GitHub's answer could not be read.")
            } catch (e: kotlinx.serialization.SerializationException) {
                throw GithubRefused("GitHub's answer could not be read.")
            }
            return "$login/$repository"
        }
    }
}
