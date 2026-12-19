package io.github.aud_sin.presto.tv.ui

import io.github.aud_sin.presto.tv.R
import java.io.File
import java.util.Locale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyPolicyTest {
    @Test fun readsEveryChapterAndParagraphFromEachBundledPolicy() {
        val sources = File(System.getProperty("presto.policy.sources"))
        val assets = File(System.getProperty("presto.policy.generated"))
        val metadata = assets.resolve("metadata.json")
        assertArrayEquals(sources.resolve(metadata.name).readBytes(), metadata.readBytes())
        for (locale in listOf(Locale.UK, Locale.SIMPLIFIED_CHINESE)) {
            val name = policyAsset(locale).substringAfter('/')
            val source = sources.resolve(name).readBytes()
            val asset = assets.resolve(name).readBytes()
            assertArrayEquals(source, asset)
            val policy = readPrivacyPolicy(asset.decodeToString(), metadata.readText())
            assertEquals((1..9).toList(), policy.chapters.map { it.title.substringBefore('.').toInt() })
            assertTrue(policy.chapters.all { it.paragraphs.isNotEmpty() })
            val rendered = listOf("# ${policy.title}") + policy.details + policy.chapters.flatMap {
                listOf("## ${it.title}") + it.paragraphs
            }
            assertEquals(asset.decodeToString().lineSequence().map(String::trimEnd).filter(String::isNotBlank).toList(),
                rendered)
        }
    }

    @Test fun followsTheAppLocaleAndSharedDraftStatus() {
        assertEquals("privacy/PRIVACY.md", policyAsset(Locale.UK))
        assertEquals("privacy/PRIVACY.zh-CN.md", policyAsset(Locale.SIMPLIFIED_CHINESE))
        val policy = readPrivacyPolicy("# Fixture\n## 1. A chapter\nFull text.",
            """{"status":"draft"}""")
        assertTrue(policy.draft)
    }

    @Test fun opensAtFirstChapterAndReturnsToThePolicyEntry() {
        val page = SettingsPage.PRIVACY_POLICY
        val privacy = page.backDestination()
        assertEquals(0, page.initialFocus(UiPreferences()))
        assertEquals(SettingsPage.PRIVACY, privacy)
        assertEquals(SettingsPage.HOME, privacy?.backDestination())
        val focus = TvPageFocus()
        val restored = mutableListOf<Int>()
        focus.record(page.label)
        focus.register(R.string.bench_back) { restored.add(R.string.bench_back) }
        focus.register(page.label) { restored.add(page.label) }
        assertTrue(focus.restore(privacy?.initialFocus(UiPreferences())))
        assertEquals(listOf(R.string.settings_privacy_policy), restored)
    }
}
