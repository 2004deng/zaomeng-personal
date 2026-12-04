package top.wkbin.zaomeng.ktor.utils

import kotlinx.serialization.Serializable

/** Incrementally projects dialogue strings while retaining the raw response for final validation. */
class DialogueStreamParser(private val chunkSize: Int = 24) {
    init { require(chunkSize > 0) { "chunkSize must be positive" } }

    private val buffer = StringBuilder()
    private val projection = JsonProjection(chunkSize)
    private val pendingTag = StringBuilder()
    private var thoughtDepth = 0
    private var jsonDepth = 0
    private var inString = false
    private var escaped = false
    private var emitted = false
    private var invalidated = false
    private var prefixPhase = 0 // 0: start, 1: fence ticks, 2: fence language, 3: JSON, 4: prose
    private var fenceTicks = 0
    private val fenceLanguage = StringBuilder()

    fun reset() {
        buffer.clear()
        pendingTag.clear()
        thoughtDepth = 0
        jsonDepth = 0
        inString = false
        escaped = false
        emitted = false
        invalidated = false
        resetProjection()
    }

    fun fullContent(): String = buffer.toString()

    fun feed(delta: String): List<StreamEvent> {
        require(!invalidated) { "模型输出的思考边界有歧义，请重新生成回复。" }
        buffer.append(delta)
        val events = mutableListOf<StreamEvent>()
        val emittedBeforeFeed = emitted
        for (char in delta) consumeRaw(char, events, emittedBeforeFeed)
        if (events.isNotEmpty()) emitted = true
        return events
    }

    private fun consumeRaw(char: Char, events: MutableList<StreamEvent>, emittedBeforeFeed: Boolean) {
        if (inString) {
            if (thoughtDepth == 0) appendVisible(char, events)
            if (escaped) escaped = false
            else if (char == '\\') escaped = true
            else if (char == '"') inString = false
            return
        }
        if (pendingTag.isNotEmpty()) {
            pendingTag.append(char)
            val candidate = pendingTag.toString()
            if (candidate.equals("<think>", true) || candidate.equals("</think>", true)) {
                pendingTag.clear()
                if (candidate.equals("<think>", true)) {
                    if (thoughtDepth == 0 && prefixPhase != 3) resetProjection()
                    thoughtDepth++
                } else if (thoughtDepth > 0) {
                    thoughtDepth--
                } else {
                    if (emittedBeforeFeed) {
                        invalidated = true
                        throw IllegalArgumentException("模型在已显示的回复后返回了思考结束标记，无法安全继续，请重新生成回复。")
                    }
                    events.clear()
                    resetProjection()
                }
                jsonDepth = 0
                inString = false
                escaped = false
                return
            }
            if ("<think>".startsWith(candidate, true) || "</think>".startsWith(candidate, true)) return
            // Flush one literal character, then reconsider the bounded suffix for overlapping tags.
            pendingTag.clear()
            consumeOutside(candidate.first(), events)
            candidate.drop(1).forEach { consumeRaw(it, events, emittedBeforeFeed) }
            return
        }
        if (char == '<') pendingTag.append(char) else consumeOutside(char, events)
    }

    private fun consumeOutside(char: Char, events: MutableList<StreamEvent>) {
        if (thoughtDepth == 0) appendVisible(char, events)
        when (char) {
            '{', '[' -> jsonDepth++
            '}', ']' -> jsonDepth = (jsonDepth - 1).coerceAtLeast(0)
            '"' -> if (jsonDepth > 0) inString = true
        }
    }

    private fun resetProjection() {
        projection.reset()
        prefixPhase = 0
        fenceTicks = 0
        fenceLanguage.clear()
    }

    /** Classify only the bounded initial fence/language; prose stays hidden until a thought boundary. */
    private fun appendVisible(char: Char, events: MutableList<StreamEvent>) {
        when (prefixPhase) {
            3 -> projection.feed(char, events)
            4 -> Unit
            0 -> when {
                char.isWhitespace() || char == '﻿' -> Unit
                char == '{' || char == '[' -> {
                    prefixPhase = 3
                    projection.feed(char, events)
                }
                char == '`' -> { prefixPhase = 1; fenceTicks = 1 }
                else -> prefixPhase = 4
            }
            1 -> {
                if (char != '`') prefixPhase = 4
                else if (++fenceTicks == 3) { prefixPhase = 2; fenceLanguage.clear() }
            }
            2 -> {
                val language = fenceLanguage.toString()
                val complete = language.isEmpty() || language == "json" || language == "ndjson"
                if (complete && (char.isWhitespace() || char == '{' || char == '[' || char == '`')) {
                    prefixPhase = 0
                    appendVisible(char, events)
                } else {
                    fenceLanguage.append(char.lowercaseChar())
                    val word = fenceLanguage.toString()
                    if (!"json".startsWith(word) && !"ndjson".startsWith(word)) prefixPhase = 4
                }
            }
        }
    }

    private class JsonProjection(private val chunkSize: Int) {
        private class Frame {
            var expectingKey = true
            var awaitingValue = false
            var key: String? = null
            var index = -1
            var speaker: String? = null
            var message: JsonString? = null
            var thought: JsonString? = null
            var admitted: Boolean? = null
            var emittedMessage = 0
            var emittedThought = 0
        }

        private class JsonString {
            private val decoded = StringBuilder()
            private var escape = false
            private var unicode: StringBuilder? = null
            private var first = -1
            private var last = 0

            fun canClose(): Boolean = !escape && unicode == null
            fun append(char: Char) {
                val digits = unicode
                if (digits != null) {
                    digits.append(char)
                    if (digits.length == 4) {
                        appendDecoded(digits.toString().toIntOrNull(16)?.toChar() ?: '�')
                        unicode = null
                    }
                } else if (escape) {
                    escape = false
                    if (char == 'u') unicode = StringBuilder()
                    else appendDecoded(when (char) {
                        'b' -> '\b'; 'f' -> '\u000C'; 'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'
                        else -> char
                    })
                } else if (char == '\\') escape = true
                else appendDecoded(char)
            }
            private fun appendDecoded(char: Char) {
                decoded.append(char)
                if (!char.isWhitespace()) {
                    if (first < 0) first = decoded.lastIndex
                    last = decoded.length
                }
            }
            fun text(): String = decoded.toString()
            fun length(): Int = if (first < 0) 0 else last - first
            fun slice(start: Int, end: Int = length()): String =
                if (first < 0 || start >= end) "" else decoded.substring(first + start, first + end)
        }

        private val containers = mutableListOf<Frame?>()
        private var nextIndex = 0
        private var previousSpeaker: String? = null
        private var string: JsonString? = null
        private var stringFrame: Frame? = null
        private var stringKey: String? = null
        private var readingKey = false

        fun reset() {
            containers.clear()
            nextIndex = 0
            previousSpeaker = null
            string = null
            stringFrame = null
            stringKey = null
            readingKey = false
        }

        fun feed(char: Char, events: MutableList<StreamEvent>) {
            val active = string
            if (active != null) {
                if (char == '"' && active.canClose()) finishString(events)
                else {
                    active.append(char)
                    if (!readingKey && stringKey in FIELDS) project(stringFrame, events)
                }
                return
            }
            val frame = containers.lastOrNull()
            when (char) {
                '"' -> {
                    string = JsonString()
                    stringFrame = frame
                    readingKey = frame?.expectingKey == true
                    stringKey = if (readingKey) null else frame?.key
                    if (!readingKey && frame?.awaitingValue == true) {
                        when (stringKey) {
                            "speaker" -> if (frame.index < 0) frame.index = nextIndex++
                            "message" -> if (frame.message == null) frame.message = string
                            "inner_thought" -> if (frame.thought == null) frame.thought = string
                        }
                    }
                }
                '{', '[' -> {
                    if (frame?.awaitingValue == true) {
                        frame.awaitingValue = false
                        frame.expectingKey = true
                        frame.key = null
                    }
                    containers += if (char == '{') Frame() else null
                }
                '}', ']' -> if (containers.isNotEmpty()) containers.removeAt(containers.lastIndex)
                ',' -> if (frame != null) {
                    frame.expectingKey = true
                    frame.awaitingValue = false
                    frame.key = null
                }
                else -> if (frame?.awaitingValue == true && !char.isWhitespace() && char != ':') {
                    frame.awaitingValue = false
                    frame.expectingKey = true
                    frame.key = null
                }
            }
        }

        private fun finishString(events: MutableList<StreamEvent>) {
            val value = string ?: return
            val frame = stringFrame
            if (frame != null) {
                if (readingKey) {
                    frame.key = value.text()
                    frame.expectingKey = false
                    frame.awaitingValue = true
                } else {
                    if (stringKey == "speaker" && frame.speaker == null) frame.speaker = value.text().trim()
                    frame.expectingKey = true
                    frame.awaitingValue = false
                    frame.key = null
                    project(frame, events)
                }
            }
            string = null
            stringFrame = null
            stringKey = null
            readingKey = false
        }

        private fun project(frame: Frame?, events: MutableList<StreamEvent>) {
            if (frame == null || frame.index < 0) return
            val speaker = frame.speaker?.takeIf(String::isNotBlank) ?: return
            val message = frame.message?.takeIf { it.length() > 0 } ?: return
            if (frame.admitted == null) {
                frame.admitted = previousSpeaker != speaker
                previousSpeaker = speaker
            }
            if (frame.admitted != true) return
            val role = if (speaker == "旁白" || speaker == "场景提示") "scene" else "assistant"
            if (message.length() > frame.emittedMessage) {
                emit(frame.index, speaker, role, "message", message.slice(frame.emittedMessage), events)
                frame.emittedMessage = message.length()
            }
            val thought = frame.thought ?: return
            // Only inspect the bounded thought prefix, even if a model ignores its length limit.
            val limited = InnerThoughtLimit.truncate(thought.slice(0, minOf(thought.length(), 50)))
            if (limited.length > frame.emittedThought) {
                emit(frame.index, speaker, role, "inner_thought", limited.substring(frame.emittedThought), events)
                frame.emittedThought = limited.length
            }
        }

        private fun emit(index: Int, speaker: String, role: String, field: String, text: String, events: MutableList<StreamEvent>) {
            var offset = 0
            val previous = events.lastOrNull()
            if (previous != null && previous.index == index && previous.field == field && previous.text.length < chunkSize) {
                val take = minOf(chunkSize - previous.text.length, text.length)
                events[events.lastIndex] = previous.copy(text = previous.text + text.substring(0, take))
                offset = take
            }
            while (offset < text.length) {
                val end = minOf(offset + chunkSize, text.length)
                events += StreamEvent(index, speaker, role, field, text.substring(offset, end))
                offset = end
            }
        }

        private companion object {
            val FIELDS = setOf("speaker", "message", "inner_thought")
        }
    }
}

@Serializable
data class StreamEvent(
    val index: Int,
    val speaker: String,
    val role: String,
    val field: String,
    val text: String,
    val kind: String = "delta",
)
