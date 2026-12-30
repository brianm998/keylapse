package io.github.brianm998.keylapse.app.state

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A lock under which state changes without running anyone else's code.
 *
 * Setting a [MutableStateFlow] wakes its collectors, which calls their dispatchers, and a dispatcher may take a lock of
 * its own: Compose's holds one while it runs a task, and that task can be waiting for this lock. So a [Published] flow
 * made here has its new value at once, but wakes its collectors only once this lock is released. Nothing waits for
 * another thread to do that: whoever releases the lock publishes what is current then.
 */
internal class PublishingLock {
    @PublishedApi internal val monitor = Any()
    private val flows = CopyOnWriteArrayList<Published<*>>()

    fun <T> flow(initial: T): Published<T> = Published(initial).also { flows += it }

    inline fun <T> locked(block: () -> T): T = try {
        synchronized(monitor) { block() }
    } finally {
        publish()
    }

    /** Wakes the collectors of changed flows. Does nothing while this thread holds the lock: its release publishes. */
    fun publish() {
        if (!Thread.holdsLock(monitor)) flows.forEach { it.publish() }
    }
}

/**
 * A [StateFlow] whose [value] can be set under a [PublishingLock]. [value] is always the latest one; collectors get it
 * when [PublishingLock.publish] runs. Like [MutableStateFlow], it keeps the old value when the new one is equal.
 */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
internal class Published<T>(initial: T) : StateFlow<T> {
    private val told = MutableStateFlow(initial)

    @Volatile
    private var latest = initial

    override var value: T
        get() = latest
        set(new) { if (new != latest) latest = new }

    override val replayCache: List<T> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<T>): Nothing = told.collect(collector)

    /** Safe from several threads at once, and never ends on an older value than [value]. */
    fun publish() {
        while (told.value != latest) told.update { latest }
    }
}
