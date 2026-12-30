package io.github.brianm998.keylapse.corpus.github

import java.nio.file.Files
import java.nio.file.Path

/** Token and repository of the private corpus store [DESIGN]. */
class GithubConfig(val token: GithubToken, val repository: String) {
    override fun toString(): String = "GithubConfig(repository=$repository, token=***)"

    companion object {
        const val TOKEN_KEY = "KEYLAPSE_CORPUS_TOKEN"
        /** What the Settings window wrote before [TOKEN_KEY] was used; read from the file only, after [TOKEN_KEY]. */
        const val OLD_TOKEN_KEY = "GITHUB_TOKEN"
        const val REPO_KEY = "KEYLAPSE_CORPUS_REPO"
        const val DEFAULT_REPO = "keylapse-corpus"

        /**
         * Reads [TOKEN_KEY] and [REPO_KEY] from [env] first, then from [file] (`KEY=value` lines, optional `export`,
         * optional quotes, `#` comments; other keys are ignored, but an older `GITHUB_TOKEN` line in the file is used when there is no [TOKEN_KEY] anywhere). A missing token gives a message that names the variable.
         */
        fun load(env: Map<String, String>, file: Path?): GithubConfig {
            val fromFile = if (file != null && Files.isRegularFile(file)) parse(Files.readAllLines(file)) else emptyMap()
            fun value(key: String) = env[key]?.trim()?.takeIf { it.isNotEmpty() } ?: fromFile[key]
            val token = value(TOKEN_KEY) ?: fromFile[OLD_TOKEN_KEY]
                ?: throw GithubRefused("No corpus token: set $TOKEN_KEY in the environment or in ~/.config/keylapse/github.env.")
            return GithubConfig(GithubToken(token), value(REPO_KEY) ?: DEFAULT_REPO)
        }

        fun parse(lines: List<String>): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (raw in lines) {
                var line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                if (line.startsWith("export ")) line = line.removePrefix("export ").trim()
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                val key = line.substring(0, eq).trim()
                var v = line.substring(eq + 1).trim()
                if (v.length >= 2 && (v.first() == '"' || v.first() == '\'') && v.last() == v.first()) v = v.substring(1, v.length - 1)
                if (v.isNotEmpty()) out[key] = v
            }
            return out
        }
    }
}
