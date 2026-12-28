package io.github.brianm998.keylapse.app.state

import io.github.brianm998.keylapse.metadata.ImportIssue
import io.github.brianm998.keylapse.metadata.IssueKind

/** One kind of problem in plain words: a sentence, then the files it is about with what is wrong with each. */
data class IssueGroup(val kind: IssueKind, val title: String, val lines: List<String>)

object IssueText {
    /** Groups [issues] by kind, in a fixed order, each with a sentence that says what happens to those files. */
    fun explain(issues: List<ImportIssue>): List<IssueGroup> =
        IssueKind.entries.mapNotNull { kind ->
            val of = issues.filter { it.kind == kind }
            if (of.isEmpty()) null else IssueGroup(kind, title(kind, of.size), of.map { "${it.fileName}: ${it.detail}" })
        }

    private fun title(kind: IssueKind, n: Int): String {
        val files = if (n == 1) "1 file" else "$n files"
        return when (kind) {
            IssueKind.UNREADABLE -> "$files could not be read and ${if (n == 1) "is" else "are"} left out. The rest were opened."
            IssueKind.MIXED_CAMERA -> "$files ${if (n == 1) "comes" else "come"} from a different camera than most frames. They are kept."
            IssueKind.MIXED_SIZE -> "$files ${if (n == 1) "has" else "have"} a different picture size than most frames. They are kept."
            IssueKind.NO_CAPTURE_TIME -> "$files ${if (n == 1) "has" else "have"} no usable capture time and ${if (n == 1) "is" else "are"} placed last, by name."
        }
    }
}
