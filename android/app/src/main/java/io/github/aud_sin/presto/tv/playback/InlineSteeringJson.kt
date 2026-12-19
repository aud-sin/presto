package io.github.aud_sin.presto.tv.playback

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** Returns a parser-only view with a unique, empty top-level clone member omitted. */
internal fun inlineSteeringParserBytes(original: ByteArray): ByteArray {
    if (original.size > 64 * 1024) throw invalidInlineJson()
    val text = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(original)).toString()
    } catch (_: CharacterCodingException) {
        throw invalidInlineJson()
    }
    val removal = InlineSteeringJson(text).emptyClonesMember() ?: return original
    return text.removeRange(removal).toByteArray(Charsets.UTF_8)
}

private fun invalidInlineJson() = IOException("Malformed inline steering manifest.")

/** Checks JSON structure and records the original member span without serialising other values. */
private class InlineSteeringJson(private val text: String) {
    private var position = 0
    private var removal: IntRange? = null

    fun emptyClonesMember(): IntRange? {
        skipWhitespace()
        objectValue(0)
        skipWhitespace()
        requireJson(position == text.length)
        return removal
    }

    private fun objectValue(depth: Int) {
        take('{')
        skipWhitespace()
        if (consume('}')) return
        val names = HashSet<String>()
        var previousComma: Int? = null
        do {
            skipWhitespace()
            val start = position
            val name = stringValue()
            requireJson(names.add(name))
            skipWhitespace()
            take(':')
            skipWhitespace()
            val emptyClones = if (depth == 0) topLevelValue(name) else {
                value(depth + 1)
                false
            }
            val end = position
            skipWhitespace()
            val comma = position
            val hasMore = consume(',')
            if (emptyClones) {
                removal = (previousComma ?: start) until (if (previousComma == null && hasMore) comma + 1 else end)
            }
            previousComma = comma
        } while (hasMore)
        take('}')
    }

    private fun topLevelValue(name: String): Boolean {
        when (name) {
            "PATHWAY-CLONES" -> return arrayValue(1) { depth ->
                requireJson(peek() == '{')
                value(depth)
            }
            "PATHWAY-PRIORITY" -> arrayValue(1) { stringValue() }
            "RELOAD-URI" -> stringValue()
            "VERSION", "TTL" -> {
                val number = primitive()
                requireJson(numberPattern.matches(number) && number.toDoubleOrNull()?.let {
                    it > 0 && it <= Int.MAX_VALUE && it == it.toInt().toDouble()
                } == true)
            }
            else -> value(1)
        }
        return false
    }

    private fun value(depth: Int) {
        requireJson(depth <= 32)
        when (peek()) {
            '{' -> objectValue(depth)
            '[' -> arrayValue(depth, ::value)
            '"' -> stringValue()
            else -> requireJson(primitivePattern.matches(primitive()))
        }
    }

    private fun arrayValue(depth: Int, item: (Int) -> Unit): Boolean {
        take('[')
        skipWhitespace()
        if (consume(']')) return true
        do {
            skipWhitespace()
            item(depth + 1)
            skipWhitespace()
        } while (consume(','))
        take(']')
        return false
    }

    private fun stringValue(): String {
        take('"')
        val decoded = StringBuilder()
        while (position < text.length) {
            val char = text[position++]
            if (char == '"') return decoded.toString()
            requireJson(char >= ' ')
            decoded.append(if (char == '\\') escaped() else char)
        }
        throw invalidInlineJson()
    }

    private fun escaped(): Char {
        requireJson(position < text.length)
        return when (val escape = text[position++]) {
            '"', '\\', '/' -> escape
            'b' -> '\b'
            'f' -> '\u000c'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> {
                requireJson(position + 4 <= text.length)
                val hex = text.substring(position, position + 4)
                position += 4
                requireJson(hexadecimal.matches(hex))
                hex.toInt(16).toChar()
            }
            else -> throw invalidInlineJson()
        }
    }

    private fun primitive(): String {
        val start = position
        while (position < text.length && text[position] !in " \t\r\n,]}") position++
        return text.substring(start, position)
    }

    private fun skipWhitespace() {
        while (position < text.length && text[position] in " \t\r\n") position++
    }

    private fun peek() = text.getOrNull(position)
    private fun consume(expected: Char): Boolean {
        if (peek() != expected) return false
        position++
        return true
    }

    private fun take(expected: Char) = requireJson(consume(expected))

    private fun requireJson(condition: Boolean) {
        if (!condition) throw invalidInlineJson()
    }

    private companion object {
        val hexadecimal = Regex("[0-9A-Fa-f]{4}")
        val numberPattern = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
        val primitivePattern = Regex("(?:${numberPattern.pattern}|true|false|null)")
    }
}
