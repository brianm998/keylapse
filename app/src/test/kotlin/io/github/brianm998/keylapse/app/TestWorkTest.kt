package io.github.brianm998.keylapse.app

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.test.*

/** The end of a test waits for work that no longer listens to cancellation, such as a file write that has started. */
class TestWorkTest {
    /** Blocking work in [scope] that goes on after the scope is cancelled, then runs [write]. Returns once it runs. */
    private fun busyUntilCancelled(scope: CoroutineScope, write: () -> Unit) {
        val running = CountDownLatch(1)
        scope.launch(Dispatchers.IO) {
            val cancelled = CountDownLatch(1)
            launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { cancelled.countDown() }
            }
            running.countDown()
            cancelled.await()
            // Long enough that a teardown which does not wait is finished before the write.
            Thread.sleep(200)
            write()
        }
        running.await()
    }

    @Test
    fun closingTheRigWaitsForRunningWorkAndThenDeletesItsFolder() {
        val rig = TestRig()
        var wrote = false
        busyUntilCancelled(rig.scope) {
            Files.writeString(rig.root.resolve("late"), "x")
            wrote = true
        }
        rig.close()
        assertTrue(rig.scope.coroutineContext.job.isCompleted, "work of the rig still runs")
        assertTrue(wrote)
        assertFalse(Files.exists(rig.root))
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun aSceneIsWaitedForAfterItIsClosed() {
        val work = SceneWork()
        val running = CountDownLatch(1)
        val closed = CountDownLatch(1)
        var done = false
        val scene = ImageComposeScene(10, 10, Density(1f), coroutineContext = Dispatchers.Unconfined + work) {
            LaunchedEffect(Unit) {
                withContext(Dispatchers.IO) {
                    running.countDown()
                    closed.await()
                    Thread.sleep(200)
                    done = true
                }
            }
        }
        scene.render().close()
        running.await()
        scene.close()
        closed.countDown()
        work.awaitNone()
        assertTrue(done, "the effect's blocking work still runs")
    }
}
