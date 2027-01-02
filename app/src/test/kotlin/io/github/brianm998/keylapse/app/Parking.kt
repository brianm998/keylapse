package io.github.brianm998.keylapse.app

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext

/**
 * Parks what the thread [parkFrom] dispatches until [release]; everything else runs on the default dispatcher. It makes
 * chosen coroutines late, so that a test gets an unlucky order every time.
 */
class Parking : CoroutineDispatcher() {
    private val parked = ConcurrentLinkedQueue<Pair<CoroutineContext, Runnable>>()
    @Volatile var parkFrom: Thread? = null

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (Thread.currentThread() === parkFrom) parked += context to block else Dispatchers.Default.dispatch(context, block)
    }

    fun release() {
        while (true) {
            val (context, block) = parked.poll() ?: return
            Dispatchers.Default.dispatch(context, block)
        }
    }
}
