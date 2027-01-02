package io.github.brianm998.keylapse.render.preview

import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.RawEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.file.Path
import kotlin.math.abs

sealed interface PreviewStatus {
    /**
     * A picture is ready. [draft]: it was rendered from a proxy (about 1500 px) and not from the raw. [fullComing]:
     * a draft whose full preview is wanted and on its way; only then does the Frame view mark the picture as a draft.
     * [picture] names the frame and its settings without saying draft or full: the draft and the full preview of the
     * same settings have the same [picture], so a reader can tell that nothing new has to be measured or shown.
     */
    data class Ready(val file: Path, val draft: Boolean = false, val fullComing: Boolean = false, val picture: String? = null) : PreviewStatus {
        init { require(!fullComing || draft) { "only a draft has a full preview coming" } }
    }
    data object Waiting : PreviewStatus
    data object Rendering : PreviewStatus
    data class Failed(val reason: String) : PreviewStatus
}

/** How long a frame must have been current and unchanged before its full preview starts (scrubbing and playback start none). */
const val FULL_PREVIEW_PAUSE_MS = 300L

/** How far down its list a queue may start new work. Work already running is stopped only by [NONE]. */
enum class Reach(internal val maxRank: Int) {
    /** Everything: the current frame, the frames soon needed, the visible ones and the rest. */
    ALL(3),

    /** Only frames somebody needs now or soon; the rest of the sequence waits. */
    NEEDED(2),

    /** Nothing starts, and batches that are running are cancelled (their frames go back to waiting). */
    NONE(-1),
}

/** How many frames go to the engine in one call. */
data class BatchPolicy(
    /** When the current or a visible frame is waiting: small, so the user sees results soon. */
    val userBatch: Int = 2,
    /** For frames nobody is looking at: larger, so engine start-up is paid less often. */
    val backgroundBatch: Int = 12,
) {
    init { require(userBatch >= 1 && backgroundBatch >= 1) { "batch sizes must be at least 1" } }
}

/**
 * Renders previews for a sequence in priority order: the current frame, then the frames needed soon (playback
 * read-ahead), then visible frames, then the rest.
 *
 * Call [setFrames] with the frames as they are now (after every edit) and [setViewport] when the user
 * scrolls. Only frames whose [PreviewKey] has no cached file are rendered. A result is applied only if
 * its key is still the frame's key, so an old preview never replaces a newer one; a batch whose frames
 * have all changed is cancelled. Files of current and visible frames are held in use in the cache.
 *
 * [maxParallel] bounds the engine calls at once. docs/spikes/rawtherapee-mac.md measured that one
 * process already uses several cores and that gains stop near the performance core count (12 there,
 * four within 30 %), so the default is half the processors, between 1 and 12.
 */
class PreviewQueue(
    private val scope: CoroutineScope,
    private val engine: RawEngine,
    private val engineVersion: String,
    private val cache: PreviewCache,
    private val previewSize: Int,
    private val maxParallel: Int = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 12),
    private val batches: BatchPolicy = BatchPolicy(),
    /** Chooses proxies for previews (see [PreviewInputProvider]). Without it every preview is rendered from the original. */
    private val inputs: PreviewInputProvider? = null,
    detail: PreviewDetail = PreviewDetail.FULL,
    /** When false a failed render from a proxy is a failed frame; a run that must not mix sources starts again itself. */
    private val fallbackToOriginal: Boolean = true,
) {
    private class Entry(var job: FrameJob, var key: PreviewKey?, var status: PreviewStatus) {
        var lease: PreviewCache.Lease? = null

        /**
         * Set while the full preview of a frame that shows a draft is waiting or rendering: the draft's file, key and
         * lease. [key] is then the full key, and the draft stays the picture until the full one is ready.
         */
        var draftFile: Path? = null
        var draftKey: PreviewKey? = null
        var draftLease: PreviewCache.Lease? = null

        private var identFor: PreviewKey? = null
        private var identHash: String? = null
        var published: PreviewStatus = status

        /** Names the frame's settings, whatever the picture was rendered from. */
        fun ident(): String? {
            val k = key ?: return null
            if (identFor != k) { identFor = k; identHash = k.copy(input = PreviewInput.Full).hash }
            return identHash
        }

        fun closeDraft() {
            draftLease?.close()
            draftLease = null
            draftFile = null
            draftKey = null
        }

        /** The batch rendering this frame. A frame can leave and return while its old batch is still stopping. */
        var owner: Batch? = null
    }

    /** All members of a batch have the same [input] ([PreviewInput.Full] or one proxy kind): one engine call never mixes them. */
    private class Batch(val members: Map<Int, PreviewKey>, val input: PreviewInput) {
        lateinit var job: Job
        val sources = HashMap<Int, PreviewSource>()
    }

    private val lock = Any()
    private val entries = HashMap<Int, Entry>()
    private val running = HashSet<Batch>()
    private var current: Int? = null
    private var visible: Set<Int> = emptySet()
    private var soon: Set<Int> = emptySet()
    private var held = false
    private var fullWanted: Set<Int> = emptySet()
    private var armed: Set<Int> = emptySet()
    private var armTimer: Job? = null
    private var reach = Reach.ALL
    private var detail = detail
    private var frames: List<FrameJob> = emptyList()

    /** Originals whose proxy failed to render: the proxy is not used again for them in this session. */
    private val badProxies = HashSet<String>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val state = MutableStateFlow<Map<Int, PreviewStatus>>(emptyMap())

    /** Status of every frame given to [setFrames]. */
    val statuses: StateFlow<Map<Int, PreviewStatus>> get() = state

    /** Status of one frame; null while it is not in the sequence. */
    fun status(index: Int): Flow<PreviewStatus?> = state.map { it[index] }.distinctUntilChanged()

    init {
        require(maxParallel >= 1) { "maxParallel must be at least 1" }
        scope.launch {
            for (ignored in wake) {
                while (isActive) {
                    // Publish the job together with its members. A concurrent edit can
                    // otherwise cancel an uninitialised job or substitute newer inputs.
                    val batch = synchronized(lock) { nextBatch()?.also { prepareBatch(it) } } ?: break
                    batch.job.start()
                }
            }
        }
    }

    /** Replaces the frames. Unchanged frames keep their status; changed ones go back to waiting. */
    fun setFrames(jobs: List<FrameJob>) {
        synchronized(lock) {
            frames = jobs
            val old = HashMap(entries)
            entries.clear()
            var edited = false
            for (job in jobs) {
                val prior = old.remove(job.index)
                if (job.index in fullWanted && prior != null && (prior.job.settings != job.settings || prior.job.source != job.source)) edited = true
                val wanted = inputFor(job)
                val key = try {
                    PreviewKey.of(job, engine.id, engineVersion, previewSize, wanted, engine.previewRevision)
                } catch (e: java.io.IOException) {
                    prior?.lease?.close()
                    prior?.closeDraft()
                    entries[job.index] = Entry(job, null, PreviewStatus.Failed("source unavailable: ${e.message}"))
                    continue
                }
                // A ready picture from the original is as good as one from a proxy: it stays when a proxy appears.
                val keepFull = prior != null && prior.status is PreviewStatus.Ready && prior.key?.input == PreviewInput.Full &&
                    prior.key == key.copy(input = PreviewInput.Full)
                // A full preview that is on its way for a shown draft goes on, as long as the draft is still the one wanted.
                val upgrading = prior != null && prior.draftFile != null && prior.key == key.copy(input = PreviewInput.Full) &&
                    (wanted !is PreviewInput.Proxy || prior.draftKey == key)
                if (prior != null && (prior.key == key || keepFull || upgrading)) {
                    val kept = if (keepFull || upgrading) prior!!.key else key
                    prior.job = job
                    prior.key = kept
                    entries[job.index] = prior
                    continue
                }
                prior?.lease?.close()
                prior?.closeDraft()
                // A full preview that is already cached is used, whatever the frame could be drafted from.
                val full = if (wanted is PreviewInput.Proxy) {
                    val fullKey = key.copy(input = PreviewInput.Full)
                    cache.lookup(fullKey)?.let { fullKey to it }
                } else null
                val hit = full ?: cache.lookup(key)?.let { key to it }
                entries[job.index] = Entry(job, hit?.first ?: key, if (hit != null) PreviewStatus.Ready(hit.second) else PreviewStatus.Waiting)
            }
            old.values.forEach { it.lease?.close(); it.closeDraft() }
            if (edited) rearm()
            changed()
        }
    }

    /** Frames whose full preview is wanted once they have rested: restarts the pause. Call under [lock]. */
    private fun rearm() {
        armTimer?.cancel()
        armTimer = null
        armed = emptySet()
        val wanted = fullWanted
        if (wanted.isEmpty() || inputs == null) return
        armTimer = scope.launch {
            delay(FULL_PREVIEW_PAUSE_MS)
            synchronized(lock) {
                if (fullWanted == wanted) { armed = wanted; changed() }
            }
        }
    }

    private fun publish() {
        state.value = entries.mapValues { (i, e) -> shown(i, e) }
    }

    /** What the frame's status says to readers: a draft that waits for its full preview is still a ready picture. */
    private fun shown(index: Int, e: Entry): PreviewStatus {
        val s = e.status
        val next: PreviewStatus = when {
            s is PreviewStatus.Ready -> {
                val draft = e.key?.input is PreviewInput.Proxy
                PreviewStatus.Ready(s.file, draft, draft && index in fullWanted, e.ident())
            }
            e.draftFile != null && (s == PreviewStatus.Waiting || s == PreviewStatus.Rendering) ->
                PreviewStatus.Ready(e.draftFile!!, true, true, e.ident())
            e.draftFile != null && s is PreviewStatus.Failed -> PreviewStatus.Ready(e.draftFile!!, true, false, e.ident())
            else -> s
        }
        if (next == e.published) return e.published
        e.published = next
        return next
    }

    private fun originalOf(job: FrameJob) = job.source.toAbsolutePath().normalize().toString()

    private fun inputFor(job: FrameJob): PreviewInput {
        val provider = inputs ?: return PreviewInput.Full
        if (originalOf(job) in badProxies) return PreviewInput.Full
        return provider.inputFor(job, detail)
    }

    /** Wants another level of detail; every frame is keyed again, so pictures of another detail are not shown. */
    fun setDetail(detail: PreviewDetail) {
        synchronized(lock) {
            if (this.detail == detail) return
            this.detail = detail
        }
        setFrames(synchronized(lock) { frames })
    }

    /**
     * Tells the queue what the user is looking at; waiting work is reordered at once. [soon] are frames that
     * will be needed next (playback read-ahead); they come after [current] and before [visible].
     *
     * [full] are the frames the user looks at closely (the current frame, the Compare reference); empty during
     * playback. Every frame is drawn from its proxy first, where it has one. A frame in [full] also gets its full
     * preview, but only once [FULL_PREVIEW_PAUSE_MS] passed with [full] and the frame's settings unchanged. Frames
     * not in [full] stay at the draft unless a full preview of them is cached. A full preview that is running for a
     * frame that has left [full] is cancelled.
     */
    fun setViewport(current: Int?, visible: Set<Int>, soon: Set<Int> = emptySet(), full: Set<Int> = emptySet()) {
        synchronized(lock) {
            if (this.current == current && this.visible == visible && this.soon == soon && fullWanted == full) return
            this.current = current
            this.visible = visible
            this.soon = soon
            if (fullWanted != full) { fullWanted = full; rearm() }
            changed()
        }
    }

    /**
     * Limits what may start (see [Reach]). Used to keep this queue out of the way of more urgent work and of
     * playback. Frames that are not started stay waiting and are rendered once the limit is lifted.
     */
    fun setReach(reach: Reach) {
        synchronized(lock) {
            if (this.reach == reach) return
            this.reach = reach
            changed()
        }
    }

    /**
     * While [hold] is true only the current frame is rendered; every other waiting frame stays waiting and
     * is rendered once the hold ends. Work already running is not stopped.
     */
    fun setHold(hold: Boolean) {
        synchronized(lock) {
            if (held == hold) return
            held = hold
            changed()
        }
    }

    /** Puts failed frames back to waiting. */
    fun retryFailed() {
        synchronized(lock) {
            for ((i, e) in entries.toMap()) {
                if (e.key != null && e.status is PreviewStatus.Failed) e.status = PreviewStatus.Waiting
            }
            changed()
        }
    }

    /**
     * A frame that shows a draft and has rested in [armed] starts its full preview (the draft stays on screen until it
     * is ready); one that is no longer in [armed] goes back to its draft, which cancels a full render nobody wants.
     */
    private fun settleDrafts() {
        if (inputs == null) return
        for ((i, e) in entries) {
            val key = e.key ?: continue
            if (e.draftFile == null) {
                if (i !in armed || e.status !is PreviewStatus.Ready || key.input !is PreviewInput.Proxy) continue
                val fullKey = try {
                    PreviewKey.of(e.job, engine.id, engineVersion, previewSize, PreviewInput.Full, engine.previewRevision)
                } catch (_: java.io.IOException) {
                    continue
                }
                val file = (e.status as PreviewStatus.Ready).file
                val hit = cache.lookup(fullKey)
                if (hit != null) {
                    e.lease?.close()
                    e.lease = null
                    e.key = fullKey
                    e.status = PreviewStatus.Ready(hit)
                } else {
                    // The draft's lease passes to the draft slot, so its file stays while it is on screen.
                    e.draftFile = file
                    e.draftKey = key
                    e.draftLease = e.lease
                    e.lease = null
                    e.key = fullKey
                    e.owner = null
                    e.status = PreviewStatus.Waiting
                }
            } else if (i !in armed) {
                val back = e.draftKey
                val file = e.draftFile
                if (back == null || file == null) continue
                e.key = back
                e.owner = null
                e.status = PreviewStatus.Ready(file)
                e.lease = e.draftLease
                e.draftLease = null
                e.draftFile = null
                e.draftKey = null
            }
        }
    }

    private fun changed() {
        settleDrafts()
        // Cancel batches that no longer have any frame they are the answer for.
        for (b in running.toList()) {
            val useful = reach != Reach.NONE && b.members.keys.any { i -> entries[i]?.let { it.owner === b && it.status == PreviewStatus.Rendering } == true }
            if (!useful) b.job.cancel()
        }
        for ((i, e) in entries) {
            val want = e.status is PreviewStatus.Ready && e.key != null && rank(i) < 3
            if (want && e.lease == null) e.lease = e.key?.let { cache.acquire(it) }
            if (!want) { e.lease?.close(); e.lease = null }
            val wantDraft = e.draftFile != null && rank(i) < 3
            if (wantDraft && e.draftLease == null) e.draftLease = e.draftKey?.let { cache.acquire(it) }
            if (!wantDraft) { e.draftLease?.close(); e.draftLease = null }
        }
        publish()
        wake.trySend(Unit)
    }

    private fun rank(index: Int): Int = when {
        index == current -> 0
        index in soon -> 1
        index in visible -> 2
        else -> 3
    }

    /**
     * Where work on a frame comes in the order: 0 the current frame (its draft, or its picture where it has no proxy),
     * 1 drafts of the frames needed soon and the visible ones, 2 the full preview of a frame that shows a draft, 3 the rest.
     * Without proxies this is [rank].
     */
    private fun bucket(index: Int, e: Entry): Int {
        if (e.draftFile != null) return 2
        val r = rank(index)
        return if (e.key?.input is PreviewInput.Proxy && r in 1..2) 1 else r
    }

    private fun nextBatch(): Batch? {
        if (running.size >= maxParallel) return null
        val c = current
        val limit = if (held) minOf(0, reach.maxRank) else reach.maxRank
        while (true) {
            val waiting = entries.entries
                .filter { it.value.status == PreviewStatus.Waiting && it.value.key != null && bucket(it.key, it.value) <= limit }
                .sortedWith(compareBy({ bucket(it.key, it.value) }, { if (c == null) it.key else abs(it.key - c) }, { it.key }))
            if (waiting.isEmpty()) return null
            val user = bucket(waiting.first().key, waiting.first().value) < 3
            val take = waiting.filter { (bucket(it.key, it.value) < 3) == user }.take(if (user) batches.userBatch else batches.backgroundBatch)
            // A proxy may have appeared or gone since the key was made: look again, and key the frame by what is used.
            val members = LinkedHashMap<Int, PreviewKey>()
            val sources = HashMap<Int, PreviewSource>()
            var kind: PreviewInput? = null
            var progressed = false
            for ((i, e) in take) {
                // The full preview of a frame that shows a draft always comes from the original.
                val wanted = if (e.draftFile != null) PreviewInput.Full else inputFor(e.job)
                val source = if (wanted is PreviewInput.Proxy) inputs?.open(e.job, wanted) else null
                val input = source?.input ?: PreviewInput.Full
                val key = e.key!!
                if (key.input != input) {
                    val rekeyed = try {
                        PreviewKey.of(e.job, engine.id, engineVersion, previewSize, input, engine.previewRevision)
                    } catch (ex: java.io.IOException) {
                        source?.close()
                        e.closeDraft()
                        e.status = PreviewStatus.Failed("source unavailable: ${ex.message}")
                        progressed = true
                        continue
                    }
                    e.key = rekeyed
                    val hit = cache.lookup(rekeyed)
                    if (hit != null) {
                        source?.close()
                        e.status = PreviewStatus.Ready(hit)
                        progressed = true
                        continue
                    }
                }
                if (kind != null && kind != input) { source?.close(); continue }
                kind = input
                members[i] = e.key!!
                if (source != null) sources[i] = source
            }
            if (members.isEmpty()) {
                if (!progressed) return null
                publish()
                continue
            }
            val batch = Batch(members, kind!!)
            batch.sources.putAll(sources)
            for (i in members.keys) entries.getValue(i).apply { status = PreviewStatus.Rendering; owner = batch }
            running.add(batch)
            publish()
            return batch
        }
    }

    private fun prepareBatch(batch: Batch) {
        // Rendering from a proxy: the same job pointing at the proxy file. The index and settings stay the frame's own.
        val jobs = batch.members.keys.sorted().map { i ->
            val job = entries.getValue(i).job
            val source = batch.sources[i]
            if (source == null) job else job.copy(source = source.file, fromProxy = true)
        }
        batch.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val seen = HashSet<Int>()
                engine.renderPreviews(jobs, previewSize).collect { result ->
                    seen.add(result.index)
                    apply(batch, result)
                }
                for (i in batch.members.keys - seen) {
                    apply(batch, FrameResult.Failed(i, "engine returned no result", retryable = true))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                for (i in batch.members.keys) apply(batch, FrameResult.Failed(i, "engine failed: ${e.message}", retryable = true))
            }
        }
        batch.job.invokeOnCompletion {
            batch.sources.values.forEach { it.close() }
            synchronized(lock) {
                running.remove(batch)
                // Frames of a cancelled batch that are still its own go back to waiting. One that a newer
                // batch is rendering is left alone, or the two would cancel and restart each other.
                for (i in batch.members.keys) {
                    val e = entries[i] ?: continue
                    if (e.owner === batch && e.status == PreviewStatus.Rendering) e.status = PreviewStatus.Waiting
                }
                changed()
            }
        }
    }

    /**
     * A render from a proxy failed: render that frame once more from the original, and use no proxy for it again
     * in this session. Returns false when the frame is no longer the batch's to decide.
     */
    private fun retryFromOriginal(batch: Batch, index: Int, key: PreviewKey): Boolean = synchronized(lock) {
        val e = entries[index] ?: return false
        if (e.key != key || e.owner !== batch || e.status is PreviewStatus.Ready) return false
        badProxies.add(originalOf(e.job))
        val full = try {
            PreviewKey.of(e.job, engine.id, engineVersion, previewSize, PreviewInput.Full, engine.previewRevision)
        } catch (_: java.io.IOException) {
            return false
        }
        e.key = full
        e.owner = null
        val hit = cache.lookup(full)
        e.status = if (hit != null) PreviewStatus.Ready(hit) else PreviewStatus.Waiting
        changed()
        true
    }

    private fun apply(batch: Batch, result: FrameResult) {
        val key = batch.members[result.index] ?: return
        val outcome: PreviewStatus = when (result) {
            is FrameResult.Failed -> {
                if (fallbackToOriginal && batch.input is PreviewInput.Proxy && retryFromOriginal(batch, result.index, key)) return
                PreviewStatus.Failed(result.reason)
            }
            is FrameResult.Ok -> try {
                PreviewStatus.Ready(cache.put(key, result.file))
            } catch (e: java.io.IOException) {
                PreviewStatus.Failed("bad preview: ${e.message}")
            }
        }
        synchronized(lock) {
            val e = entries[result.index] ?: return
            // A result for an older key is kept in the cache (it is a valid picture for that key) but never shown.
            if (e.key != key || e.status is PreviewStatus.Ready) return
            // An old batch may still deliver the right picture, but its failure says nothing about a newer render.
            if (outcome is PreviewStatus.Failed && e.owner !== batch) return
            e.status = outcome
            // The full preview has arrived: the draft is not needed any more, and the frame never goes back to it.
            if (outcome is PreviewStatus.Ready) e.closeDraft()
            changed()
        }
    }
}
