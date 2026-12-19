package io.github.aud_sin.presto.tv.ui

import java.util.Locale
import org.json.JSONObject

internal data class PolicyChapter(val title: String, val paragraphs: List<String>)
internal data class PrivacyPolicy(val title: String, val details: List<String>, val chapters: List<PolicyChapter>, val draft: Boolean)

internal fun policyAsset(locale: Locale): String =
    if (locale.language == "zh") "privacy/PRIVACY.zh-CN.md" else "privacy/PRIVACY.md"

internal fun readPrivacyPolicy(markdown: String, metadata: String): PrivacyPolicy {
    val lines = markdown.lineSequence().map(String::trimEnd).toList()
    val chapterStarts = lines.indices.filter { lines[it].startsWith("## ") }
    val chapters = chapterStarts.mapIndexed { index, start ->
        val end = chapterStarts.getOrNull(index + 1) ?: lines.size
        val paragraphs = lines.subList(start + 1, end).filter(String::isNotBlank)
        PolicyChapter(lines[start].removePrefix("## "), paragraphs)
    }
    val header = lines.subList(1, chapterStarts.first()).filter(String::isNotBlank)
    return PrivacyPolicy(lines.first().removePrefix("# "), header, chapters,
        JSONObject(metadata).getString("status") == "draft")
}
