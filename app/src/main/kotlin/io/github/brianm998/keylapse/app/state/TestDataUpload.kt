package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.corpus.CorpusSequence
import io.github.brianm998.keylapse.corpus.github.GithubClient
import io.github.brianm998.keylapse.corpus.github.GithubConfig
import io.github.brianm998.keylapse.corpus.github.GithubCorpus
import io.github.brianm998.keylapse.corpus.github.GithubRefused
import io.github.brianm998.keylapse.corpus.github.PackPlanner
import java.io.IOException
import java.nio.file.Path

/**
 * The upload as the app runs it: the only code that builds [GithubClient] and [GithubCorpus]. The key comes from the
 * environment or [envFile]; the repository is [repository] when it is set, else the one in the file, else the default
 * name, which is resolved through the token's own account (the one request made before the upload starts).
 */
class GithubTestDataUpload(
    private val envFile: Path,
    private val repository: () -> String,
    private val env: () -> Map<String, String> = System::getenv,
    private val planner: PackPlanner = PackPlanner(),
) : TestDataUpload {
    private fun config(): GithubConfig? = try {
        GithubConfig.load(env(), envFile)
    } catch (_: GithubRefused) {
        null
    } catch (_: IOException) {
        null
    }

    override fun isConfigured(): Boolean = config() != null

    override fun upload(
        sequence: CorpusSequence,
        files: List<Path>,
        staging: Path,
        capBytes: Long,
        isCancelled: () -> Boolean,
        progress: (String) -> Unit,
    ): UploadOutcome {
        val config = config() ?: return UploadOutcome.NotConfigured
        val client = GithubClient(config.token)
        val name = repository().trim().ifEmpty { config.repository }
        val corpus = GithubCorpus(client, GithubCorpus.resolveRepository(client, name), planner)
        val result = corpus.upload(sequence, files, staging, capBytes, isCancelled, progress)
        return UploadOutcome.Done(result.packsUploaded, result.packsSkipped)
    }
}
