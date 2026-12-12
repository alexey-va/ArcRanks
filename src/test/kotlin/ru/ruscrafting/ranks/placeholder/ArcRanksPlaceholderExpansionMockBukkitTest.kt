package ru.ruscrafting.ranks.placeholder

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import ru.arc.config.Config
import ru.arc.config.ConfigManager
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.ranks.config.ArcRanksSettings
import ru.ruscrafting.ranks.config.RankCatalogLoader
import ru.ruscrafting.ranks.domain.MasteryLevel
import ru.ruscrafting.ranks.domain.PlayerProgressProfile
import ru.ruscrafting.ranks.domain.ProgressMetric
import ru.ruscrafting.ranks.domain.ProgressSnapshot
import ru.ruscrafting.ranks.domain.RankEligibility
import ru.ruscrafting.ranks.domain.RankEvaluator
import ru.ruscrafting.ranks.domain.RankId
import ru.ruscrafting.ranks.domain.SpecializationPath
import ru.ruscrafting.ranks.rankstate.RankState
import ru.ruscrafting.ranks.service.RankPlayerSnapshot
import ru.ruscrafting.ranks.service.RankSnapshotCache
import ru.ruscrafting.ranks.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.ranks.text.RankLocale
import java.nio.file.Files
import java.util.Locale

class ArcRanksPlaceholderExpansionMockBukkitTest : StringSpec({
    afterTest { ConfigManager.clear() }

    "online rank placeholders honor each player's client locale" {
        failOnUnsupportedMockBukkitOperation {
            MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.createSimplePlugin("ArcRanksPlaceholderTest")
                val root = Files.createTempDirectory("arcranks-placeholder-platform")
                Config(root, "config.yml").apply {
                    setBoolean("locale.use-client-locale", true)
                    saveStrict()
                }
                val settings = ArcRanksSettings.loadFresh(root) { "secret" }
                val loaded = RankCatalogLoader(Config(root, "ranks.yml")).loadWithMastery()
                val locale = RankLocale.fresh(root, { settings.defaultLocale }, { settings.useClientLocale })
                val cache = RankSnapshotCache()
                val russian = paper.addPlayer("RussianPlaceholder")
                val english = paper.addPlayer("EnglishPlaceholder")
                russian.setLocale(Locale.forLanguageTag("ru-RU"))
                english.setLocale(Locale.forLanguageTag("en-US"))
                val incomplete = placeholderSnapshot(loaded, SpecializationPath.FARMING)
                cache.put(russian.uniqueId, incomplete)
                cache.put(english.uniqueId, incomplete)
                val expansion = ArcRanksPlaceholderExpansion(
                    plugin,
                    { loaded.catalog },
                    { locale },
                    cache,
                )

                expansion.onRequest(russian, "rank_name") shouldBe "Поселенец"
                expansion.onRequest(english, "rank_name") shouldBe "Settler"
                expansion.onRequest(russian, "next_rank") shouldBe "Крестьянин"
                expansion.onRequest(english, "next_rank") shouldBe "Peasant"
                val incompleteEvaluation = checkNotNull(incomplete.evaluation)
                expansion.onRequest(russian, "next_rank_progress_compact") shouldBe
                    "0/${incompleteEvaluation.activeMinutesRequired / 60} ч"
                expansion.onRequest(english, "next_rank_progress_compact") shouldBe
                    "0/${incompleteEvaluation.activeMinutesRequired / 60}h"
                expansion.onRequest(null, "next_rank_progress_compact") shouldBe ""
                cache.clear()
                expansion.onRequest(russian, "rank_name") shouldBe "…"
                expansion.onRequest(russian, "next_rank_progress_compact") shouldBe ""
                val fastRankExpansion = ArcRanksPlaceholderExpansion(
                    plugin,
                    { loaded.catalog },
                    { locale },
                    cache,
                    currentRank = { RankState.Exact(loaded.catalog.ranks.first().id) },
                )
                fastRankExpansion.onRequest(russian, "rank_name") shouldBe "Поселенец"
                fastRankExpansion.onRequest(russian, "rank_id") shouldBe "settler"
                fastRankExpansion.onRequest(russian, "next_rank_progress_compact") shouldBe ""
                cache.put(russian.uniqueId, incomplete.copy(evaluation = null))
                expansion.onRequest(russian, "next_rank_progress_compact") shouldBe ""
                val topRank = placeholderSnapshot(
                    loaded,
                    SpecializationPath.FARMING,
                    rankId = loaded.catalog.ranks.last().id,
                )
                cache.put(russian.uniqueId, topRank)
                expansion.onRequest(russian, "next_rank_progress_compact") shouldBe ""

                val firstRank = loaded.catalog.ranks.first()
                val nextRank = checkNotNull(loaded.catalog.next(firstRank.id))
                val readyProgress = ProgressSnapshot(buildMap {
                    put(ProgressMetric.ACTIVE_MINUTES, nextRank.activeMinutesRequired + 1)
                })
                val ready = placeholderSnapshot(
                    loaded,
                    SpecializationPath.FARMING,
                    rankId = firstRank.id,
                    progress = readyProgress,
                )
                checkNotNull(ready.evaluation).eligibility shouldBe RankEligibility.READY
                cache.put(russian.uniqueId, ready)
                cache.put(english.uniqueId, ready)
                expansion.onRequest(russian, "next_rank_progress_compact") shouldBe
                    "2/2 ч"
                expansion.onRequest(english, "next_rank_progress_compact") shouldBe
                    "2/2h"
                expansion.onRequest(russian, "next_rank_progress_sidebar") shouldBe "§a✔ 2/2 ч"
                val artisan = loaded.catalog.ranks.single { it.id.value == "artisan" }
                val knight = checkNotNull(loaded.catalog.next(artisan.id))
                for ((minutes, hours) in listOf(59L to 0, 60L to 1, 2159L to 35, 2160L to 36, 2161L to 36)) {
                    val snapshot = placeholderSnapshot(loaded, SpecializationPath.FARMING, rankId = artisan.id,
                        progress = ProgressSnapshot(knight.earlyGoals + (ProgressMetric.ACTIVE_MINUTES to minutes)))
                    cache.put(russian.uniqueId, snapshot)
                    cache.put(english.uniqueId, snapshot)
                    val status = if (minutes >= 2160L) "§a✔ " else "§6"
                    expansion.onRequest(russian, "next_rank_progress_sidebar") shouldBe "$status$hours/36 ч"
                    expansion.onRequest(english, "next_rank_progress_sidebar") shouldBe "$status$hours/36h"
                    expansion.onRequest(russian, "next_rank_progress_compact") shouldBe "$hours/36 ч"
                }
                locale.compactPlaytime(89, 90, russian) shouldBe locale.text("89/90 мин.")
                val early = placeholderSnapshot(loaded, SpecializationPath.FARMING,
                    progress = ProgressSnapshot(nextRank.earlyGoals + (ProgressMetric.ACTIVE_MINUTES to nextRank.earlyMinutes)))
                cache.put(russian.uniqueId, early)
                expansion.onRequest(russian, "next_rank_progress_compact") shouldBe
                    "1/1 ч"
                cache.clear()
                expansion.onRequest(russian, "quest_active") shouldBe "false"
                expansion.onRequest(russian, "quest_line_1") shouldBe ""
                expansion.onRequest(null, "quest_line_3") shouldBe ""
                expansion.onRequest(russian, "quest_line_4") shouldBe ""
                val questExpansion = ArcRanksPlaceholderExpansion(plugin, { loaded.catalog }, { locale }, cache,
                    questPlaceholder = { _, key -> if (key == "quest_active") "true" else "12/100" })
                questExpansion.onRequest(russian, "quest_active") shouldBe "true"
                questExpansion.onRequest(russian, "quest_line_2") shouldBe "12/100"
            }
        }
    }
})

private fun placeholderSnapshot(
    loaded: ru.ruscrafting.ranks.config.LoadedRankCatalog,
    focus: SpecializationPath,
    rankId: RankId = loaded.catalog.ranks.first().id,
    progress: ProgressSnapshot = ProgressSnapshot.EMPTY,
): RankPlayerSnapshot {
    val profile = PlayerProgressProfile(progress, focus)
    return RankPlayerSnapshot(
        rankState = RankState.Exact(rankId),
        profile = profile,
        evaluation = RankEvaluator(loaded.catalog).evaluate(rankId, profile.progress),
        mastery = SpecializationPath.entries.associateWith { MasteryLevel.NONE },
        activePerks = emptySet(),
    )
}
