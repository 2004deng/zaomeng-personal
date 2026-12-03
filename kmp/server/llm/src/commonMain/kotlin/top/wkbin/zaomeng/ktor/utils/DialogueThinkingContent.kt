package top.wkbin.zaomeng.ktor.utils

/** A closing tag without an opener makes the entire preceding prefix reasoning. */
internal data class DialogueAnswerContent(val text: String, val implicitThoughtEnd: Int)

/**
 * Remove provider reasoning outside JSON strings, including an omitted opening tag.
 * Re-scan accumulated text so tags split across arbitrary network chunks behave identically.
 * An unfinished explicit thought stays hidden. Tags in message strings remain literal text.
 */
internal fun dialogueAnswerContent(raw: String): DialogueAnswerContent {
    val visible = StringBuilder()
    var index = 0
    var jsonDepth = 0
    var inString = false
    var escaped = false
    var thoughtDepth = 0
    var implicitThoughtEnd = 0
    while (index < raw.length) {
        val char = raw[index]
        if (inString) {
            if (thoughtDepth == 0) visible.append(char)
            if (escaped) escaped = false
            else if (char == '\\') escaped = true
            else if (char == '"') inString = false
            index++
            continue
        }
        if (raw.regionMatches(index, "<think>", 0, 7, ignoreCase = true)) {
            // A prose introduction before an explicit thought is not a reply either.
            if (thoughtDepth == 0 && !hasStructuredDialogueStart(visible.toString())) visible.clear()
            thoughtDepth++
            jsonDepth = 0
            index += 7
            continue
        }
        if (raw.regionMatches(index, "</think>", 0, 8, ignoreCase = true)) {
            if (thoughtDepth > 0) {
                thoughtDepth--
            } else {
                visible.clear()
                implicitThoughtEnd = index + 8
            }
            jsonDepth = 0
            index += 8
            continue
        }
        if (thoughtDepth == 0) visible.append(char)
        when (char) {
            '{', '[' -> jsonDepth++
            '}', ']' -> jsonDepth = (jsonDepth - 1).coerceAtLeast(0)
            '"' -> if (jsonDepth > 0) inString = true
        }
        index++
    }
    return DialogueAnswerContent(visible.toString(), implicitThoughtEnd)
}

/**
 * Never salvage a dialogue-shaped example from an unclassified prose prefix.
 * Clean JSON and fenced JSON still become eligible before the first message is complete.
 */
internal fun hasStructuredDialogueStart(content: String): Boolean {
    var start = content.trimStart { it.isWhitespace() || it == '\uFEFF' }
    while (start.startsWith("```")) {
        start = start.drop(3)
        start = when {
            start.startsWith("ndjson", ignoreCase = true) -> start.drop(6)
            start.startsWith("json", ignoreCase = true) -> start.drop(4)
            else -> start
        }.trimStart()
    }
    return start.startsWith('{') || start.startsWith('[')
}
