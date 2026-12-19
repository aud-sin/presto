package io.github.aud_sin.presto.tv.geoip

import org.json.JSONObject
import org.json.JSONTokener

/** Android's JSONObject accepts several non-JSON forms. Validate syntax and depth before decoding. */
internal fun strictGeoIpJson(text: String): JSONObject? =
    runCatching { if (GeoIpJsonSyntax(text).objectDocument()) JSONObject(text) else null }.getOrNull()

private class GeoIpJsonSyntax(private val text: String) {
    private var index = 0

    fun objectDocument() = take('{') && members('}', 1, named = true) && whitespace().let { index == text.length }

    private fun value(depth: Int): Boolean {
        if (depth > 32) return false
        return when (whitespace()) {
            '{' -> {
                index++
                members('}', depth, named = true)
            }
            '[' -> {
                index++
                members(']', depth, named = false)
            }
            '"' -> string()
            't' -> literal("true")
            'f' -> literal("false")
            'n' -> literal("null")
            else -> number()
        }
    }

    private fun members(end: Char, depth: Int, named: Boolean): Boolean {
        if (take(end)) return true
        val names = if (named) mutableSetOf<String>() else null
        do {
            if (names != null) {
                if (!take('"')) return false
                val start = index - 1
                if (!stringBody()) return false
                val name = JSONTokener(text.substring(start, index)).nextValue() as? String ?: return false
                if (!names.add(name) || !take(':')) return false
            }
            if (!value(depth + 1)) return false
        } while (take(','))
        return take(end)
    }

    private fun string() = take('"') && stringBody()

    private fun stringBody(): Boolean {
        while (index < text.length) {
            val char = text[index++]
            when {
                char == '"' -> return true
                char < ' ' -> return false
                char == '\\' -> {
                    val escape = text.getOrNull(index++) ?: return false
                    if (escape == 'u') {
                        repeat(4) {
                            val hex = text.getOrNull(index++) ?: return false
                            if (hex !in "0123456789abcdefABCDEF") return false
                        }
                    } else if (escape !in "\"\\/bfnrt") return false
                }
            }
        }
        return false
    }

    private fun literal(token: String): Boolean {
        if (!text.startsWith(token, index)) return false
        index += token.length
        return true
    }

    private fun number(): Boolean {
        consume('-')
        if (!consume('0') && !digits()) return false
        if (consume('.') && !digits()) return false
        if (consume('e') || consume('E')) {
            if (!consume('+')) consume('-')
            if (!digits()) return false
        }
        return true
    }

    private fun digits(): Boolean {
        val start = index
        while (text.getOrNull(index)?.let { it in '0'..'9' } == true) index++
        return index > start
    }

    private fun take(char: Char): Boolean {
        whitespace()
        return consume(char)
    }

    private fun consume(char: Char): Boolean {
        if (text.getOrNull(index) != char) return false
        index++
        return true
    }

    private fun whitespace(): Char? {
        while (text.getOrNull(index)?.let { it in " \t\r\n" } == true) index++
        return text.getOrNull(index)
    }
}
