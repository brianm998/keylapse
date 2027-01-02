package io.github.brianm998.keylapse.app

import io.github.brianm998.keylapse.app.thumbs.EngineQueues
import io.github.brianm998.keylapse.render.preview.PreviewStatus
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/*
 * Ending the background work of a test. Cancelling only asks: a render or a file write that is running goes on until
 * it next suspends. A test that returns before that leaves a thread in its @TempDir, which JUnit then cannot delete
 * (on Windows it is an IOException), and what that thread throws afterwards fails a later test. So every test waits.
 */

/** Cancels everything started in this scope and returns once no thread runs any of it. */
fun CoroutineScope.cancelAndWait() {
    val job = coroutineContext.job
    runBlocking { withTimeout(30_000) { job.cancelAndJoin() } }
}

/** [runTest] that also waits for what was started in `backgroundScope`: runTest cancels it and does not wait. */
fun runTestAndWait(body: suspend TestScope.() -> Unit) = runTest {
    try {
        body()
    } finally {
        backgroundScope.coroutineContext.job.cancelAndJoin()
    }
}

/**
 * Renders [scene] until [min] frames have been drawn and two in a row are the same picture, so an effect that needs
 * one more frame on a loaded runner is drawn before the caller looks. Gives up with an error after [max] frames.
 */
fun settleScene(scene: ImageComposeScene, min: Int = 3, max: Int = 300) {
    var previous: IntArray? = null
    for (n in 1..max) {
        val image = scene.render()
        val px = try { image.toComposeImageBitmap().toPixelMap().buffer } finally { image.close() }
        if (n >= min && previous?.contentEquals(px) == true) return
        previous = px
    }
    throw AssertionError("the scene still changed after $max frames")
}

/** A picture of this engine is being rendered now; frames that only wait (held back on purpose) do not count. */
internal fun EngineQueues.rendering() = all().any { q -> q.statuses.value.values.any { it == PreviewStatus.Rendering } }

/**
 * Waits until [busy] has been false and [calls] unchanged for [checks] consecutive checks, each after yielding the
 * other threads. It replaces a fixed delay before an assertion that nothing more happens: it ends on the state of the
 * work, and a loaded runner only makes it longer.
 */
suspend fun awaitQuiet(what: String, checks: Int = 20, busy: () -> Boolean, calls: () -> Int) {
    var last = -1
    var stable = 0
    var n = -1
    try {
        withTimeout(60_000) {
            while (stable < checks) {
                n = calls()
                if (n == last && !busy()) stable++ else { stable = 0; last = n }
                kotlinx.coroutines.yield()
                Thread.sleep(1)
            }
        }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("timed out waiting for $what to go quiet (calls $n, busy ${busy()})")
    }
}

/**
 * Counts the threads running a coroutine of a Compose scene. Give it to the scene's context and call [awaitNone] after
 * closing the scene: closing cancels its effects, and a scene's job cannot be joined from outside.
 */
class SceneWork : ThreadContextElement<Unit> {
    companion object Key : CoroutineContext.Key<SceneWork>

    private val running = AtomicInteger()

    override val key: CoroutineContext.Key<*> get() = Key

    override fun updateThreadContext(context: CoroutineContext) {
        running.incrementAndGet()
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: Unit) {
        running.decrementAndGet()
    }

    /** Returns once no thread runs the scene's work. */
    fun awaitNone() = runBlocking { withTimeout(30_000) { while (running.get() > 0) kotlinx.coroutines.delay(1) } }
}
