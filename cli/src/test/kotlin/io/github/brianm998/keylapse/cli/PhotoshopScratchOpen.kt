package io.github.brianm998.keylapse.cli

/** The preparation step of the Photoshop acceptance check: opening its own scratch image. */
object PhotoshopScratchOpen {
    const val STEP = "preparing the check (opening its scratch image in Photoshop)"

    /**
     * `osascript` arguments that open [path]. The path is passed as an argument, never inside the script text, so spaces and quotes
     * stay harmless. It is made an alias before the `tell`, because Photoshop rejects a bare `POSIX file` (error 1230).
     */
    fun arguments(bundleId: String, path: String): List<String> = listOf(
        "-e", "on run argv",
        "-e", "set f to (POSIX file (item 1 of argv)) as alias",
        "-e", """tell application id "$bundleId" to open f""",
        "-e", "end run",
        path,
    )

    /** Runs a preparation [action]; a failure is a problem of the check, not of the product, so it becomes [NotRun] naming the step. */
    fun prepare(action: () -> Unit) {
        try {
            action()
        } catch (e: NotRun) {
            throw e
        } catch (e: Throwable) {
            throw NotRun("$STEP failed, so Photoshop finals were never tried: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
