package io.github.brianm998.keylapse.app.thumbs

import io.github.brianm998.keylapse.engine.ControlSpec
import io.github.brianm998.keylapse.engine.FrameJob
import io.github.brianm998.keylapse.engine.RawEngine
import io.github.brianm998.keylapse.project.EngineRef
import io.github.brianm998.keylapse.render.preview.PreviewDetail
import io.github.brianm998.keylapse.render.proxy.ProxyInputProvider
import io.github.brianm998.keylapse.render.proxy.ProxyKey
import io.github.brianm998.keylapse.render.proxy.ProxyStore
import io.github.brianm998.keylapse.verify.ProxyCheck
import io.github.brianm998.keylapse.verify.ProxyCheckKey
import io.github.brianm998.keylapse.verify.ProxyCheckOutcome
import io.github.brianm998.keylapse.verify.ProxyCheckResult
import io.github.brianm998.keylapse.verify.ProxyCheckStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Path

/** What the accuracy check needs to know about the open sequence's files. */
internal data class ProxyFacts(
    /** The camera model of every frame, or null when it is unknown or the frames differ (then no proxy is used). */
    val camera: String?,
    /** The longest side of the raw in pixels, or null when it is unknown. */
    val rawEdge: Int?,
)

/**
 * Decides, per engine and version, when previews may be rendered from proxies (docs/technical-guide.md, "Raw
 * proxies"). Until [ProxyCheck] has passed for the engine, its exact version, this machine, the camera and the
 * proxy format, every frame uses the full raw. The check runs in the background, only while [idle] (no user render
 * waiting, nothing playing or exporting), and is stopped when the user needs the engine again.
 */
internal class ProxyAccuracy(
    private val store: ProxyStore,
    private val converterVersion: String,
    private val results: ProxyCheckStore,
    private val machineId: String,
    private val sources: List<Path>,
    private val facts: Flow<ProxyFacts>,
    /** How many frames have every proxy; the check starts once there is one, and again when there are twice as many after a "not checked". */
    private val proxyReady: Flow<Int>,
    private val idle: Flow<Boolean>,
    /** The long edge of the pictures that are shown, to pick the smallest proxy that is not blown up. */
    private val previewEdge: Int,
    private val log: (String) -> Unit = { System.err.println(it) },
) {
    /** One engine at one locked version. */
    inner class Gate(scope: CoroutineScope, private val ref: EngineRef, private val engine: RawEngine, private val controls: List<ControlSpec>) {
        private val _result = MutableStateFlow<ProxyCheckResult?>(null)
        private val _detail = MutableStateFlow(PreviewDetail.FULL)

        /** The stored or fresh result; null while the engine is not checked, and full raws are used. */
        val result: StateFlow<ProxyCheckResult?> get() = _result

        /** The detail the queues of this engine ask for: full until a check has passed, then the smallest proxy that is big enough. */
        val detail: StateFlow<PreviewDetail> get() = _detail

        val provider = ProxyInputProvider(store, converterVersion) { job, factor -> allows(job, factor) }

        fun allows(job: FrameJob, factor: Int): Boolean = _result.value?.allows(factor, job.settings, controls) == true

        init {
            scope.launch { follow() }
        }

        private fun publish(r: ProxyCheckResult?, f: ProxyFacts) {
            _result.value = r
            _detail.value = when {
                r == null -> PreviewDetail.FULL
                f.rawEdge != null && f.rawEdge / PreviewDetail.EIGHTH.factor >= previewEdge -> PreviewDetail.EIGHTH
                else -> PreviewDetail.QUARTER
            }
        }

        private suspend fun follow() {
            facts.collectLatest { f ->
                val camera = f.camera
                if (camera == null) {
                    publish(null, f)
                    return@collectLatest
                }
                val key = ProxyCheckKey(ref.id, ref.version, machineId, camera, converterVersion, ProxyKey.FORMAT_VERSION)
                publish(withContext(Dispatchers.IO) { results.lookup(key) }, f)
                var tried = 0
                while (_result.value == null) {
                    val (ready, _) = combine(proxyReady, idle) { r, i -> r to i }.first { (r, i) -> i && r >= maxOf(1, tried * 2) }
                    when (val outcome = runWhileIdle()) {
                        null -> Unit // the user needed the engine; wait for the next quiet moment
                        is ProxyCheckOutcome.NotChecked -> {
                            tried = ready
                            log("Proxies stay off for ${ref.id} ${ref.version}: ${outcome.reason}")
                        }
                        is ProxyCheckOutcome.Checked -> {
                            try {
                                withContext(Dispatchers.IO) { results.save(key, outcome.result) }
                            } catch (e: java.io.IOException) {
                                log("The proxy check result could not be stored: ${e.message}")
                            }
                            publish(outcome.result, f)
                            log("Proxy check for ${ref.id} ${ref.version}: " + outcome.result.sizes.joinToString("; ") {
                                "1/${it.factor} " + if (it.defaultPassed) "default passed, ${it.failedControls.size} control(s) failed" else "default failed"
                            })
                        }
                    }
                }
            }
        }

        /** Runs the check; null when it was stopped because the user needs the engine. */
        private suspend fun runWhileIdle(): ProxyCheckOutcome? = coroutineScope {
            val work = async(Dispatchers.IO) { runCheck() }
            val watcher = launch { idle.first { !it }; work.cancel() }
            try {
                work.await()
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                null
            } finally {
                watcher.cancel()
            }
        }

        private suspend fun runCheck(): ProxyCheckOutcome {
            val leases = ArrayList<AutoCloseable>()
            try {
                val have = sources.filter { s -> FACTORS.all { f -> hasProxy(s, f) } }
                val candidates = if (have.size <= MAX_FRAMES) have else List(MAX_FRAMES) { have[it * (have.size - 1) / (MAX_FRAMES - 1)] }
                return ProxyCheck.run(engine, ref.version, candidates, FACTORS, { raw, factor ->
                    val lease = try { store.acquire(ProxyKey.of(raw, converterVersion, factor)) } catch (_: java.io.IOException) { null }
                    lease?.also { leases += it }?.path
                }, controls)
            } finally {
                leases.forEach { it.close() }
            }
        }

        private fun hasProxy(source: Path, factor: Int) = try { store.has(ProxyKey.of(source, converterVersion, factor)) } catch (_: java.io.IOException) { false }
    }

    /** The gate of one engine; it stops with [scope], which is the engine's own. */
    fun gate(scope: CoroutineScope, ref: EngineRef, engine: RawEngine, controls: List<ControlSpec>) = Gate(scope, ref, engine, controls)

    private companion object {
        val FACTORS = listOf(4, 8)
        const val MAX_FRAMES = 12
    }
}

/** The facts of a sequence from what was read from its files. */
internal fun proxyFacts(infos: Collection<io.github.brianm998.keylapse.core.FrameInfo>, frames: Int): ProxyFacts {
    val cameras = infos.map { it.camera }.toSet()
    val camera = cameras.singleOrNull()?.takeIf { it.isNotBlank() && infos.size >= frames }
    val edge = infos.mapNotNull { i -> if (i.width != null && i.height != null) maxOf(i.width!!, i.height!!) else null }.minOrNull()
    return ProxyFacts(camera, edge)
}
