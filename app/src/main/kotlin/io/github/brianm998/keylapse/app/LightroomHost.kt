package io.github.brianm998.keylapse.app

import io.github.brianm998.keylapse.engine.adobe.lightroom.LightroomSession
import kotlinx.coroutines.sync.Mutex
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** What another program left for the user to know or do, passed on to whoever is showing something at the moment. */
class ProgramMessages {
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun listen(listener: (String) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    fun tell(text: String) = listeners.forEach { it(text) }
}

/** Lightroom Classic as the app uses it. Tests use their own, so none of them starts the real one. */
interface LightroomHost {
    val messages: ProgramMessages

    /**
     * Runs [work], in which Lightroom may be started several times, and opens the user's catalog again once, after it.
     * Only one at a time: a second throws [IllegalStateException] with a message for the user.
     */
    suspend fun asOneRun(work: suspend () -> Unit)

    /** Tidies up after a crash. Returns the user's catalog when Lightroom would otherwise open Keylapse's next. */
    suspend fun cleanUpAfterCrash(): Path?

    suspend fun openCatalog(catalog: Path)
}

internal class SessionHost(private val session: LightroomSession, override val messages: ProgramMessages) : LightroomHost {
    private val inUse = Mutex()

    override suspend fun asOneRun(work: suspend () -> Unit) {
        check(inUse.tryLock()) { "Keylapse is already using Lightroom Classic. Wait until that has finished." }
        try {
            session.openUserCatalogOnce(work)
        } finally {
            inUse.unlock()
        }
    }

    override suspend fun cleanUpAfterCrash() = session.cleanUpAfterCrash()

    override suspend fun openCatalog(catalog: Path) = session.openUserCatalog(catalog)
}
