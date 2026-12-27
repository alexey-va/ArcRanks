package ru.ruscrafting.ranks.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import ru.arc.config.Config
import ru.arc.config.ConfigManager
import ru.ruscrafting.ranks.domain.MAX_RANK_PRICE_COINS
import ru.ruscrafting.ranks.domain.RankId
import ru.ruscrafting.ranks.domain.SpecializationPath
import java.nio.file.Files

class RankCatalogLoaderTest : StringSpec({
    afterTest { ConfigManager.clear() }

    "bundled catalog exposes nine ordered permanent ranks" {
        val root = Files.createTempDirectory("arcranks-catalog")
        val catalog = RankCatalogLoader(Config(root, "ranks.yml")).load()

        catalog.ranks.map { it.id.value }.shouldContainExactly(
            "settler", "peasant", "citizen", "artisan", "knight", "baron", "count", "prince", "caesar",
        )
        catalog.ranks.map { it.priceCoins }.shouldContainExactly(
            0L, 3_000L, 12_000L, 30_000L, 65_000L, 125_000L, 225_000L, 350_000L, 600_000L,
        )
        catalog.ranks.sumOf { it.priceCoins } shouldBe 1_410_000L
        catalog.ranks.map { it.luckPermsGroup }.shouldContainExactly(
            "default", "rank_peasant", "rank_citizen", "rank_artisan", "rank_knight",
            "rank_baron", "rank_count", "rank_prince", "rank_caesar",
        )
        catalog.ranks.all { it.benefitKeys.size >= 5 } shouldBe true
        val retiredKitBenefits = setOf(
            "ranks.settler.benefits.8",
            "ranks.peasant.benefits.8",
            "ranks.citizen.benefits.8",
            "ranks.artisan.benefits.9",
            "ranks.knight.benefits.10",
            "ranks.baron.benefits.12",
            "ranks.count.benefits.14",
            "ranks.prince.benefits.15",
            "ranks.caesar.benefits.15",
        )
        catalog.ranks.flatMap { it.benefitKeys }.none { it in retiredKitBenefits } shouldBe true
        catalog.require(RankId("artisan")).benefitSections.map { it.startIndex to it.titleKey }.shouldContainExactly(
            0 to "gui.rank.sections.limits",
            6 to "gui.rank.sections.features",
            8 to "gui.rank.sections.commands-and-rewards",
        )
        catalog.require(RankId("citizen")).benefitSections shouldBe emptyList()
    }

    "duplicate LuckPerms progression group is rejected" {
        val root = Files.createTempDirectory("arcranks-duplicate")
        copyBundledRanks(root)
        val config = Config(root, "ranks.yml")
        config.setString("ranks.peasant.group", "default")
        config.saveStrict()

        shouldThrow<IllegalArgumentException> { RankCatalogLoader(config).load() }
    }

    "a legacy rank without an explicit configured price fails closed" {
        val root = Files.createTempDirectory("arcranks-missing-price")
        copyBundledRanks(root)
        Config(root, "ranks.yml").apply {
            removeKey("ranks.peasant.price-coins")
            removeKey("ranks.peasant.early-minutes")
            removeKey("ranks.peasant.early-goals")
            setInt("ranks.peasant.required-paths", 1)
            setLong("ranks.peasant.goals.farming", 1)
            saveStrict()
        }

        val failure = shouldThrow<IllegalArgumentException> { RankCatalogLoader(Config(root, "ranks.yml")).load() }
        failure.message.orEmpty() shouldContain "ranks.peasant.price-coins"
    }

    "the first rank accepts omitted goals and retired path settings are ignored" {
        val root = Files.createTempDirectory("arcranks-base-rank")
        copyBundledRanks(root)
        Config(root, "ranks.yml").apply {
            removeKey("ranks.settler.early-goals")
            setInt("ranks.peasant.required-paths", -1)
            setLong("ranks.peasant.goals.farming", -1)
            saveStrict()
        }

        val catalog = RankCatalogLoader(Config(root, "ranks.yml")).load()
        catalog.ranks.first().earlyGoals shouldBe emptyMap()
        catalog.ranks.first().priceCoins shouldBe 0L
    }

    "unsafe promotion prices, thresholds and goal definitions are rejected" {
        val bundledRoot = Files.createTempDirectory("arcranks-promotion-rules")
        val bundled = RankCatalogLoader(Config(bundledRoot, "ranks.yml")).load()
        val fullPeasantMinutes = bundled.require(RankId("peasant")).activeMinutesRequired
        val invalidSettings: List<Pair<String, Any>> = listOf(
            "ranks.settler.price-coins" to 1L,
            "ranks.peasant.price-coins" to 0L,
            "ranks.peasant.price-coins" to MAX_RANK_PRICE_COINS + 1,
            "ranks.peasant.price-coins" to 12.5,
            "ranks.peasant.early-minutes" to fullPeasantMinutes,
            "ranks.citizen.early-minutes" to fullPeasantMinutes,
            "ranks.peasant.early-goals" to emptyMap<String, Long>(),
            "ranks.peasant.early-goals" to mapOf("fish_count" to 0L),
            "ranks.peasant.early-goals" to mapOf("FISH_COUNT" to 1L),
            "ranks.peasant.early-goals" to mapOf("crops_harvested" to 1L),
            "ranks.peasant.early-goals" to mapOf("fish_count" to 1.5),
            "ranks.peasant.early-goals" to mapOf(
                "fish_count" to 1L, "harvest_count" to 1L, "quest_count" to 1L, "dungeon_count" to 1L,
            ),
            "ranks.settler.early-goals" to listOf("fish_count"),
        )
        for ((path, value) in invalidSettings) {
            val root = Files.createTempDirectory("arcranks-invalid-promotion")
            copyBundledRanks(root)
            Config(root, "ranks.yml").apply {
                setStructured(path, value)
                saveStrict()
            }

            val failure = shouldThrow<IllegalArgumentException> { RankCatalogLoader(Config(root, "ranks.yml")).load() }
            failure.message.orEmpty() shouldContain path.substringAfterLast('.')
        }
    }

    "legacy three-level mastery configuration remains valid" {
        val root = Files.createTempDirectory("arcranks-legacy-mastery")
        copyBundledRanks(root)
        val file = root.resolve("ranks.yml")
        val rankSection = Files.readString(file).substringAfter("\nranks:")
        Files.writeString(file, "mastery:\n" + SpecializationPath.entries.joinToString("\n") {
            "  ${it.name.lowercase()}: [100, 500, 1000]"
        } + "\nranks:" + rankSection)
        val config = Config(root, "ranks.yml")

        val loaded = RankCatalogLoader(config).loadWithMastery()
        loaded.mastery.values.all { it.values == listOf(100L, 500L, 1000L) &&
            it.activeMinutes == listOf(0L, 0L, 0L) } shouldBe true
    }

    "six-level mastery rejects missing active-time requirements" {
        val root = Files.createTempDirectory("arcranks-mastery-time-missing")
        copyBundledRanks(root)
        val file = root.resolve("ranks.yml")
        Files.writeString(file, Files.readString(file).replace(
            "mastery-active-minutes: [0, 0, 0, 7200, 14400, 21600]", "mastery-active-minutes: []"))
        val config = Config(root, "ranks.yml")
        shouldThrow<IllegalArgumentException> { RankCatalogLoader(config).loadWithMastery() }
    }

    "mastery thresholds are parsed for every specialization" {
        val root = Files.createTempDirectory("arcranks-mastery")
        val loaded = RankCatalogLoader(Config(root, "ranks.yml")).loadWithMastery()

        loaded.mastery.size shouldBe 6
        loaded.mastery.values.all { it.levelOne < it.levelTwo && it.levelTwo < it.levelThree } shouldBe true
        loaded.mastery.values.all { it.values.size == 6 && it.activeMinutes == listOf(0L, 0L, 0L, 7200L, 14400L, 21600L) } shouldBe true
    }
})

private fun copyBundledRanks(root: java.nio.file.Path) {
    val bytes = checkNotNull(RankCatalogLoaderTest::class.java.classLoader.getResourceAsStream("ranks.yml")).use { it.readAllBytes() }
    Files.write(root.resolve("ranks.yml"), bytes)
}
