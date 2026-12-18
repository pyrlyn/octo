package octo.core.git

/** A task's changes against the merge base of its base ref, including untracked files. */
data class TaskDiff(
    val baseRef: String,
    val mergeBase: String,
    val files: List<FileDiff>,
)

/** How a file changed in a diff. */
enum class FileChange { Added, Deleted, Modified, Renamed }

/** One file's changes; [oldPath] is set for renames. */
data class FileDiff(
    val path: String,
    val oldPath: String?,
    val change: FileChange,
    val binary: Boolean,
    val hunks: List<Hunk>,
) {
    val additions: Int get() = hunks.sumOf { hunk -> hunk.lines.count { it.kind == LineKind.Added } }
    val deletions: Int get() = hunks.sumOf { hunk -> hunk.lines.count { it.kind == LineKind.Removed } }
}

/** A run of changed lines with its line ranges in the old and new file. */
data class Hunk(
    val oldStart: Int,
    val oldCount: Int,
    val newStart: Int,
    val newCount: Int,
    /** Text after the closing `@@`, usually the enclosing function. */
    val section: String,
    val lines: List<DiffLine>,
)

/** Whether a diff line is unchanged context, added or removed. */
enum class LineKind { Context, Added, Removed }

/** One line of a hunk. */
data class DiffLine(
    val kind: LineKind,
    val text: String,
)

/** Parses `git diff` output. Repository content is untrusted, so malformed input is skipped, never thrown on. */
object DiffParser {
    fun parse(text: String): List<FileDiff> {
        val files = mutableListOf<FileBuilder>()
        for (line in text.lineSequence()) {
            if (line.startsWith(DIFF_HEADER)) {
                files += FileBuilder(headerPath(line.removePrefix(DIFF_HEADER)))
            } else {
                files.lastOrNull()?.accept(line)
            }
        }
        return files.mapNotNull { it.build() }
    }

    // `a/<p> b/<p>` is ambiguous when <p> has spaces; both halves are equal unless the file moved.
    private fun headerPath(rest: String): String? {
        val (old, new) = halves(rest) ?: return null
        return if (old.startsWith("a/") && new.startsWith("b/") && old.drop(2) == new.drop(2)) new.drop(2) else null
    }

    // git quotes each half on its own, and a half it left unquoted never holds a `"`.
    private fun halves(rest: String): Pair<String, String>? {
        val quote = rest.indexOf('"')
        return when {
            quote < 0 -> {
                val half = (rest.length - 1) / 2
                rest.take(half) to rest.drop(half + 1)
            }

            quote == 0 -> {
                val (old, end) = QuotedPath.token(rest, 0) ?: ("" to rest.length)
                if (rest.getOrNull(end) == ' ') old to QuotedPath.unquote(rest.substring(end + 1)) else null
            }

            else -> {
                rest.take(quote - 1) to QuotedPath.unquote(rest.substring(quote))
            }
        }
    }

    private const val DIFF_HEADER = "diff --git "
}

/**
 * git's C-style quoting, which it still uses with `core.quotepath=off` for a path holding `"`,
 * `\`, a tab or a control character. Escaped octal bytes make up UTF-8 together.
 */
private object QuotedPath {
    private const val OCTAL = 8
    private const val OCTAL_DIGITS = 3
    private val ESCAPES =
        mapOf(
            'a' to '\u0007',
            'b' to '\b',
            't' to '\t',
            'n' to '\n',
            'v' to '\u000B',
            'f' to '\u000C',
            'r' to '\r',
            '"' to '"',
            '\\' to '\\',
        )

    /** [text] unquoted when it is one quoted token, else as it is. */
    fun unquote(text: String): String = token(text, 0)?.takeIf { it.second == text.length }?.first ?: text

    /** The path in the quoted token at [from] and the index just past it; null when there is none. */
    fun token(
        text: String,
        from: Int,
    ): Pair<String, Int>? {
        if (text.getOrNull(from) != '"') return null
        val bytes = mutableListOf<Byte>()
        var i = from + 1
        var end: Int? = null
        while (end == null && i < text.length) {
            when (text[i]) {
                '"' -> {
                    end = i + 1
                }

                '\\' -> {
                    i = escape(text, i, bytes) ?: break
                }

                else -> {
                    // Taken as a run, so a character outside the BMP keeps both halves of its pair.
                    val stop = text.indexOfAny(charArrayOf('"', '\\'), i).takeIf { it >= 0 } ?: text.length
                    bytes += text.substring(i, stop).encodeToByteArray().asList()
                    i = stop
                }
            }
        }
        return end?.let { bytes.toByteArray().decodeToString() to it }
    }

    /** Adds the byte of the escape at [at]; the index after it, or null when it is not one git writes. */
    private fun escape(
        text: String,
        at: Int,
        bytes: MutableList<Byte>,
    ): Int? {
        val digits = text.substring(at + 1, minOf(at + 1 + OCTAL_DIGITS, text.length))
        val octal = digits.length == OCTAL_DIGITS && digits.all { it in '0'..'7' }
        val value = if (octal) digits.toInt(OCTAL) else text.getOrNull(at + 1)?.let { ESCAPES[it] }?.code
        value?.let { bytes += it.toByte() }
        val width = if (octal) OCTAL_DIGITS else 1
        return value?.let { at + 1 + width }
    }
}

private class FileBuilder(
    private var path: String?,
) {
    private var oldPath: String? = null
    private var change = FileChange.Modified
    private var binary = false
    private val hunks = mutableListOf<HunkBuilder>()

    fun accept(line: String) {
        when {
            hunks.lastOrNull()?.accept(line) == true -> Unit
            line.startsWith("@@") -> HunkBuilder.parse(line)?.let { hunks += it }
            line.startsWith("--- ") -> side(line.removePrefix("--- "), "a/")?.let { if (path == null) path = it }
            line.startsWith("+++ ") -> side(line.removePrefix("+++ "), "b/")?.let { path = it }
            else -> header(line)
        }
    }

    private fun header(line: String) {
        when {
            line.startsWith("new file mode") -> change = FileChange.Added
            line.startsWith("deleted file mode") -> change = FileChange.Deleted
            line.startsWith("rename from ") -> renamedFrom(QuotedPath.unquote(line.removePrefix("rename from ")))
            line.startsWith("rename to ") -> path = QuotedPath.unquote(line.removePrefix("rename to "))
            line.startsWith("Binary files ") || line == "GIT binary patch" -> binary = true
        }
    }

    private fun renamedFrom(from: String) {
        oldPath = from
        change = FileChange.Renamed
    }

    // `/dev/null` stands for the missing side of an added or deleted file.
    private fun side(
        value: String,
        prefix: String,
    ): String? {
        val name = QuotedPath.token(value, 0)?.first ?: value.substringBefore('\t')
        return name.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
    }

    fun build(): FileDiff? = path?.let { FileDiff(it, oldPath, change, binary, hunks.map(HunkBuilder::build)) }
}

private class HunkBuilder(
    private val oldStart: Int,
    private val oldCount: Int,
    private val newStart: Int,
    private val newCount: Int,
    private val section: String,
) {
    private var oldLeft = oldCount
    private var newLeft = newCount
    private val lines = mutableListOf<DiffLine>()

    /** Takes a body line while the header's counts say the hunk is not finished. */
    fun accept(line: String): Boolean {
        val open = oldLeft > 0 || newLeft > 0
        val first = line.firstOrNull()
        val kind =
            when (first) {
                '+' -> LineKind.Added
                '-' -> LineKind.Removed
                ' ', null -> LineKind.Context
                else -> null
            }
        val body = open && kind != null
        if (body) add(kind, line.drop(1))
        // "\ No newline at end of file" belongs to the hunk but carries no content.
        return body || first == '\\'
    }

    private fun add(
        kind: LineKind,
        text: String,
    ) {
        if (kind != LineKind.Added) oldLeft--
        if (kind != LineKind.Removed) newLeft--
        lines += DiffLine(kind, text)
    }

    fun build() = Hunk(oldStart, oldCount, newStart, newCount, section, lines.toList())

    companion object {
        private const val OLD_START = 1
        private const val OLD_COUNT = 2
        private const val NEW_START = 3
        private const val NEW_COUNT = 4
        private const val SECTION = 5
        private val HEADER = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@ ?(.*)$""")

        fun parse(line: String): HunkBuilder? =
            HEADER.find(line)?.groupValues?.let { g ->
                // Numbers too large for an Int are skipped, never thrown on.
                val one = "1"
                val counts =
                    listOf(
                        g[OLD_START],
                        g[OLD_COUNT].ifEmpty { one },
                        g[NEW_START],
                        g[NEW_COUNT].ifEmpty { one },
                    )
                val numbers = counts.mapNotNull { it.toIntOrNull() }
                numbers.takeIf { it.size == counts.size }?.let {
                    HunkBuilder(
                        oldStart = it[OLD_START - 1],
                        oldCount = it[OLD_COUNT - 1],
                        newStart = it[NEW_START - 1],
                        newCount = it[NEW_COUNT - 1],
                        section = g[SECTION],
                    )
                }
            }
    }
}
