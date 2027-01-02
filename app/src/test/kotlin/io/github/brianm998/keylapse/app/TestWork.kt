package io.github.brianm998.keylapse.app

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
