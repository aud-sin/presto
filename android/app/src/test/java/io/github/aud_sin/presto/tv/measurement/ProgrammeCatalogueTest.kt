package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.ui.BenchmarkConfiguration
import io.github.aud_sin.presto.tv.ui.BenchmarkPageId
import io.github.aud_sin.presto.tv.ui.BenchmarkSession
import io.github.aud_sin.presto.tv.ui.MediaFamilies
import io.github.aud_sin.presto.tv.ui.materialProgrammeOptions
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgrammeCatalogueTest {
    private val catalogues = bundledCatalogues()
    private val catalogue = catalogues.programmeCatalogue

    // Approved IDs, names, canonical slugs and positions, transcribed independently of the asset.
    private val approved = """
        25tn3v8ku4b39tr6ccgb8nl6m|The Morning Show|早间新闻|the-morning-show|8|12
        3yksgc857px0k0rqe5zd4jice|Silo|末日地堡|silo|12|6
        1srk2goyh2q2zdxcx605w8vtx|Severance|人生切割术|severance|1|2
        2szz3fdt71tl1ulnbp8utgq5o|Slow Horses|流人|slow-horses|3|3
        4luj45vtqpmjsvb6sc2675oeg|Dark Matter|人生复本|dark-matter|7|15
        6wsi780sz5tdbqcf11k76mkp7|For All Mankind|为全人类|for-all-mankind|10|7
        vtoh0mn0xn7t3c643xqonfzy|Ted Lasso|足球教练|ted-lasso|4|1
        2l8p785osmtmiyk64bh6tfde1|Star City|星城|star-city|15|16
        7518algxc4lsoobtsx30dqb52|The Studio|片厂风云|the-studio|5|10
        5983fipzqbicvrve6jdfep4x3|Foundation|基地|foundation|16|14
        37axgovs2yozlyh3c2cmwzlza|Pluribus|同乐者|pluribus|6|8
        14kr4vv65unannh7doqgvlh20|Bad Sisters|坏姐妹|bad-sisters|9|9
        7bxcni0vwgll9kmicq738k5q2|Masters of the Air|空战群英|masters-of-the-air|11|13
        30gx1y8nwthydkrvhqu156p3|Black Bird|黑鸟|black-bird|13|4
        1zzly0vah46bnvnwf0qkrjhh2|Widow’s Bay|寡妇湾|widows-bay|14|5
        3t6dvnnr87zwd4wmvpdx5came|F1 The Movie|F1：狂飙飞车|f1-the-movie|2|11
    """.trimIndent().lines().map { it.split('|') }

    @Test fun readsTheApprovedEntitiesAndBothFrozenOrders() {
        val raw = JSONObject(bundledCatalogueAsset(ProgrammeCatalogue.ASSET_PATH))
        assertEquals(1, raw.getInt("schema_version"))
        assertEquals(1, catalogue.revision)
        val metadata = raw.getJSONArray("programmes").objects().associateBy { it.getString("id") }
        val ids = approved.map { "umc.cmc.${it[0]}" }.toSet()
        assertEquals(ids, catalogue.programmes.map(Programme::id).toSet())
        assertEquals(16, catalogue.programmes.size)
        for (row in approved) {
            val (suffix, title, chinese, slug) = row
            val id = "umc.cmc.$suffix"
            val type = if (id == f1ProgrammeId) ProgrammeType.MOVIE else ProgrammeType.SHOW
            val entry = checkNotNull(catalogue.find(id))
            assertEquals(ProgrammeStatus.ACTIVE, entry.status)
            assertEquals(type, entry.type)
            assertEquals(title, entry.displayTitle(false))
            assertEquals(chinese, entry.displayTitle(true))
            assertEquals("https://tv.apple.com/us/${type.path}/$slug/$id", entry.canonicalUrl)
            val record = metadata.getValue(id)
            assertEquals("douban_user_provided", record.getString("display_title_zh_cn_source"))
            assertEquals(JSONObject.NULL, record.get("official_title_zh_cn"))
            assertTrue(entry.poster is ArtworkMetadata.Usable)
        }
        for ((chinese, rankColumn) in listOf(true to 4, false to 5)) {
            val order = catalogue.displayed(chinese).map(Programme::id)
            assertEquals(approved.sortedBy { it[rankColumn].toInt() }.map { "umc.cmc.${it[0]}" }, order)
            assertEquals(ids, order.toSet())
        }
        val priorities = listOf(
            "umc.cmc.1srk2goyh2q2zdxcx605w8vtx",
            "umc.cmc.5983fipzqbicvrve6jdfep4x3",
            "umc.cmc.25tn3v8ku4b39tr6ccgb8nl6m",
        )
        assertEquals(priorities, catalogue.automaticCandidates().map(Programme::id))
        assertEquals(priorities, catalogue.copy(
            programmes = catalogue.programmes.reversed(),
            displayOrder = catalogue.displayOrder.mapValues { it.value.reversed() },
        ).automaticCandidates().map(Programme::id))
    }

    @Test fun restoresTheSameSelectionInBothLanguagesAndOnReturningToTestMaterial() {
        val initial = BenchmarkConfiguration(rounds = 3, segments = 2, media = MediaFamilies.BOTH,
            resolution = 3840 to 2160, paceMs = 250).selectProgramme(f1ProgrammeId)
            .copy(preview = "preview.movie.fixture")
        val session = BenchmarkSession(BenchmarkConfiguration.restore(initial.encode()))
        session.open(BenchmarkPageId.ADVANCED)
        for ((chinese, rank) in listOf(true to 2, false to 11)) {
            session.open(BenchmarkPageId.PROGRAMME)
            val options = materialProgrammeOptions(catalogue, chinese)
            assertEquals(17, options.size)
            assertNull(options.first())
            assertEquals(if (chinese) "Foundation" else "Star City", options.last()?.title)
            val selected = options.withIndex().single { it.value?.id == session.configuration.programme }
            assertEquals(rank, selected.index)
            assertEquals(initial, session.configuration.selectProgramme(selected.value?.id))
            assertEquals(initial.settings(), session.configuration.settings())
            assertEquals(initial.selection(), session.configuration.selection())
            assertTrue(session.previews.isEmpty())
            session.parent()
            assertEquals(BenchmarkPageId.ADVANCED, session.page)
        }
        assertEquals(initial, session.configuration)
    }

    @Test fun preservesUnavailableOrdinarySelectionsAndExcludesThemFromNewChoices() {
        val withLegacy = catalogues.withLegacyFixtureProgramme()
        for (id in listOf(fixtureProgramme.id, "unknown.programme")) {
            val config = BenchmarkConfiguration(programme = id, preview = "preview.original", rounds = 4, segments = 3)
            val restored = BenchmarkConfiguration.restore(config.encode())
            assertEquals(config, restored)
            assertEquals(id, restored.unavailableProgramme(withLegacy))
            assertFalse(restored.canStart(withLegacy))
            assertFalse(restored.canStart(withLegacy, history = true))
            assertTrue(materialProgrammeOptions(withLegacy.programmeCatalogue, true).none { it?.id == id })
            for (replacement in listOf(null, f1ProgrammeId)) {
                val updated = restored.selectProgramme(replacement)
                assertEquals(restored.settings(), updated.settings())
                assertNull(updated.preview)
                assertTrue(updated.canStart(withLegacy))
            }
        }
    }

    @Test fun rejectsARepeatedDisplayIdOrANonActivePriority() {
        val order = catalogue.displayOrder.getValue("zh-CN")
        assertThrows(IllegalArgumentException::class.java) {
            catalogue.copy(displayOrder = catalogue.displayOrder + ("zh-CN" to (listOf(order[1]) + order.drop(1))))
        }
        val legacy = catalogue.programmes.first().copy(id = "legacy.fixture", status = ProgrammeStatus.LEGACY)
        assertThrows(IllegalArgumentException::class.java) {
            catalogue.copy(programmes = catalogue.programmes + legacy, automaticPriority = listOf(legacy.id))
        }
    }

    @Test fun canonicalDetailUrlUsesTheCatalogueContractForEveryDispatch() {
        val programme = requireNotNull(catalogue.find(f1ProgrammeId))
        val link = requireNotNull(programme.canonicalUrl)
        assertEquals(link, programme.canonicalDetailUrl().toString())
        for (invalid in listOf(null, "invalid", link.replace("https", "http"),
            link.replace("tv.apple.com", "example.invalid"), link.replace("tv.apple.com", "tv.apple.com:8443"),
            link.replace("tv.apple.com", "user:password@tv.apple.com"), link.replace("/movie/", "/show/"),
            "$link?tracking=1", "$link#detail", link.replace(programme.id, "wrong.id"))) {
            assertNull(programme.copy(canonicalUrl = invalid).canonicalDetailUrl())
        }
    }
}

internal const val f1ProgrammeId = "umc.cmc.3t6dvnnr87zwd4wmvpdx5came"
