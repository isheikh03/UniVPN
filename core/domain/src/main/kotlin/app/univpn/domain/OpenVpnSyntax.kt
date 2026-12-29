package app.univpn.domain

/** The word rules of OpenVPN configuration files, shared by the importer and the engine. */
object OpenVpnSyntax {
    private val BLOCK_START = Regex("<([A-Za-z0-9-]+)>")

    fun blockTag(line: String): String? = BLOCK_START.matchEntire(line.trim())?.groupValues?.get(1)?.lowercase()

    /** Splits like OpenVPN does: quotes group words, backslash escapes, # and ; start comments. Null if a quote is not closed. */
    fun split(text: String): List<String>? {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var started = false
        var quote: Char? = null
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                quote == '\'' -> if (c == '\'') quote = null else current.append(c)
                c == '\\' && i + 1 < text.length -> { current.append(text[++i]); started = true }
                quote == '"' -> if (c == '"') quote = null else current.append(c)
                c == '"' || c == '\'' -> { quote = c; started = true }
                c.isWhitespace() -> if (started) { result += current.toString(); current.clear(); started = false }
                !started && (c == '#' || c == ';') -> return result
                else -> { current.append(c); started = true }
            }
            i++
        }
        if (quote != null) return null
        if (started) result += current.toString()
        return result
    }

    fun join(words: List<String>): String = words.joinToString(" ") { t ->
        if (t.isNotEmpty() && t.none { it.isWhitespace() || it in "\"'\\#;" }) t
        else "\"" + t.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    /** Directives outside blocks in order, and each block's text by tag. `<connection>` blocks are separate, as there can be many. */
    class Document(val directives: List<List<String>>, val blocks: Map<String, String>, val connections: List<List<List<String>>>)

    fun parse(text: String): Document {
        val directives = mutableListOf<List<String>>()
        val blocks = linkedMapOf<String, String>()
        val connections = mutableListOf<List<List<String>>>()
        val lines = text.lines().iterator()
        while (lines.hasNext()) {
            val line = lines.next()
            val tag = blockTag(line)
            if (tag == null) {
                split(line.trim())?.takeIf { it.isNotEmpty() }?.let { directives += it }
                continue
            }
            val body = mutableListOf<String>()
            while (lines.hasNext()) {
                val inner = lines.next()
                if (inner.trim().equals("</$tag>", ignoreCase = true)) break
                body += inner
            }
            if (tag == "connection") connections += body.mapNotNull { split(it.trim()) }.filter { it.isNotEmpty() }
            else blocks[tag] = body.joinToString("\n")
        }
        return Document(directives, blocks, connections)
    }
}
