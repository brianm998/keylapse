import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.Classpath
import org.gradle.process.CommandLineArgumentProvider

/**
 * Passes a classpath to the test JVM as `-D<name>=<path>` and tells Gradle only about the classpath's content,
 * not its absolute location, so that results can be reused from another worktree.
 */
class ClasspathArgumentProvider(
    @get:Classpath val classpath: FileCollection,
    private val name: String,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> = listOf("-D$name=${classpath.asPath}")
}
