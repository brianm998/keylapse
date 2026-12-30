package io.github.brianm998.keylapse.render

import io.github.brianm998.keylapse.engine.FakeEngine
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.FrameResult
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.render.preview.PreviewDetail
import io.github.brianm998.keylapse.render.preview.PreviewInput
import io.github.brianm998.keylapse.render.preview.PreviewInputProvider
import io.github.brianm998.keylapse.render.preview.PreviewSource
import io.github.brianm998.keylapse.render.preview.RunProxies
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.concurrent.CopyOnWriteArrayList

/** A fake engine that notes, in order, which frames were rendered from a proxy, and can fail proxy renders. */
class RecordingEngine(private val inner: FakeEngine, private val failProxy: Set<Int> = emptySet()) : RawEngine by inner {
    /** (frame, fromProxy) per preview render, in order. */
    val renders = CopyOnWriteArrayList<Pair<Int, Boolean>>()

    override suspend fun renderPreviews(jobs: List<FrameJob>, longEdge: Int): Flow<FrameResult> {
        val ok = jobs.filterNot { it.fromProxy && it.index in failProxy }
        for (job in jobs) renders += job.index to job.fromProxy
        val results = inner.renderPreviews(ok, longEdge)
        return flow {
            for (job in jobs) if (job !in ok) emit(FrameResult.Failed(job.index, "proxy render failed", retryable = false))
            results.collect { emit(it) }
        }
    }

    /** True when no full-raw render is followed by a proxy render: one source kind per attempt, proxies first. */
    fun sourcesAreSeparated(): Boolean {
        val flags = renders.map { it.second }
        val firstFull = flags.indexOf(false)
        return firstFull < 0 || flags.drop(firstFull).none { it }
    }
}

/** Proxies for every frame except [missing]; the "proxy" file is the raw itself, which is all the fake engine needs. */
class FakeRunProxies(private val missing: Set<Int> = emptySet(), private val detail: PreviewDetail? = PreviewDetail.EIGHTH) : RunProxies {
    var prepared = 0
        private set

    override val provider = object : PreviewInputProvider {
        override fun inputFor(job: FrameJob, detail: PreviewDetail) =
            if (job.index in missing) PreviewInput.Full else PreviewInput.Proxy(detail.factor)

        override fun open(job: FrameJob, input: PreviewInput) =
            if (input is PreviewInput.Proxy) PreviewSource(job.source, input) else null
    }

    override suspend fun prepare(jobs: List<FrameJob>, edge: Int): PreviewDetail? {
        prepared++
        return detail
    }
}
