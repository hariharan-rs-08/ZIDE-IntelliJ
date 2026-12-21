package com.zoho.dzide.deploysync

/**
 * Merges a project `.properties` file into its deployment copy instead of overwriting it.
 *
 * Output = the project file text as-is (your layout, comments and values win), followed by every
 * entry whose key exists only in the deployment file (e.g. keys added by Update Deployment's build),
 * kept verbatim under [MARKER]. The marker block is rebuilt on each merge, never duplicated.
 *
 * Limitation: a key deleted from the project file but still present in the deployment file is kept,
 * because it cannot be told apart from a key the build added.
 */
object PropertiesMerger {

    const val MARKER = "# --- deployment-only entries (kept by ZIDE deploy sync) ---"

    private data class Entry(val key: String, val lines: List<String>)

    fun merge(projectText: String, deploymentText: String): String {
        val projectBody = stripMarkerBlock(projectText)
        val projectKeys = parseEntries(projectBody).mapTo(HashSet()) { it.key }

        val deploymentOnly = LinkedHashMap<String, Entry>()
        for (entry in parseEntries(deploymentText)) {
            if (entry.key !in projectKeys) deploymentOnly[entry.key] = entry
        }
        if (deploymentOnly.isEmpty()) return projectBody

        val newline = if (projectText.contains("\r\n")) "\r\n" else "\n"
        val sb = StringBuilder(projectBody.trimEnd('\n', '\r'))
        if (sb.isNotEmpty()) sb.append(newline).append(newline)
        sb.append(MARKER).append(newline)
        for (entry in deploymentOnly.values) {
            for (line in entry.lines) sb.append(line).append(newline)
        }
        return sb.toString()
    }

    /** Keys that exist only in the deployment text. */
    fun deploymentOnlyKeys(projectText: String, deploymentText: String): List<String> {
        val projectKeys = parseEntries(stripMarkerBlock(projectText)).mapTo(HashSet()) { it.key }
        return parseEntries(deploymentText).map { it.key }.filter { it !in projectKeys }.distinct()
    }

    /** Drops a previous marker block (if the project file ever received one) so it is not nested. */
    private fun stripMarkerBlock(text: String): String {
        val idx = text.indexOf(MARKER)
        if (idx < 0) return text
        return text.substring(0, idx).trimEnd('\n', '\r') + "\n"
    }

    private fun parseEntries(text: String): List<Entry> {
        val lines = text.lines()
        val entries = mutableListOf<Entry>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
                i++
                continue
            }
            val group = mutableListOf(line)
            var current = line
            while (endsWithContinuation(current) && i + 1 < lines.size) {
                i++
                current = lines[i]
                group.add(current)
            }
            parseKey(trimmed)?.let { entries.add(Entry(it, group)) }
            i++
        }
        return entries
    }

    /** Odd number of trailing backslashes → the logical line continues. */
    private fun endsWithContinuation(line: String): Boolean {
        var count = 0
        var j = line.length - 1
        while (j >= 0 && line[j] == '\\') {
            count++
            j--
        }
        return count % 2 == 1
    }

    /** java.util.Properties key rules: ends at the first unescaped '=', ':' or whitespace. */
    internal fun parseKey(trimmedLine: String): String? {
        val key = StringBuilder()
        var i = 0
        while (i < trimmedLine.length) {
            val c = trimmedLine[i]
            if (c == '\\' && i + 1 < trimmedLine.length) {
                key.append(unescape(trimmedLine[i + 1]))
                i += 2
                continue
            }
            if (c == '=' || c == ':' || c == ' ' || c == '\t' || c == '\u000c') break
            key.append(c)
            i++
        }
        return key.toString().ifEmpty { null }
    }

    private fun unescape(c: Char): Char = when (c) {
        't' -> '\t'
        'n' -> '\n'
        'r' -> '\r'
        'f' -> '\u000c'
        else -> c
    }
}
