package ru.ruscrafting.ranks.perk

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import ru.arc.config.Config
import ru.arc.config.ConfigManager
import ru.ruscrafting.ranks.domain.MasteryLevel
import ru.ruscrafting.ranks.domain.SpecializationPath
import java.nio.file.Files

class PerkCatalogTest : StringSpec({
    afterTest { ConfigManager.clear() }

    "bundled catalog has six safe enhancements for every path" {
        val catalog = PerkCatalogLoader(Config(Files.createTempDirectory("arcranks-perks"), "perks.yml")).load()

        catalog.perks.size shouldBe 36
        SpecializationPath.entries.forEach { path ->
            catalog.forPath(path).map { it.requiredMastery } shouldBe MasteryLevel.entries.drop(1)
        }
        catalog.perks.none { it.requiredMastery == MasteryLevel.NONE } shouldBe true
        catalog.perks.filter { it.effect == PerkEffectKind.PROGRESS_BONUS }
            .none { it.path == SpecializationPath.TRADE } shouldBe true
    }

    "bundled catalog keeps the native effects without extra progress" {
        val catalog = PerkCatalogLoader(Config(Files.createTempDirectory("arcranks-perks-gameplay"), "perks.yml")).load()
        val expected = mapOf(
            "farming_momentum" to (PerkEffectKind.HARVEST_BONUS to 500),
            "farming_contract" to (PerkEffectKind.HOE_PRESERVATION to 2000),
            "farming_mastery" to (PerkEffectKind.HARVEST_BONUS to 1000),
            "industry_momentum" to (PerkEffectKind.PICKAXE_PRESERVATION to 1000),
            "industry_contract" to (PerkEffectKind.SMELTING_XP to 1500),
            "industry_mastery" to (PerkEffectKind.PICKAXE_PRESERVATION to 2000),
            "trade_terms" to (PerkEffectKind.TRADE_XP to 1500),
            "trade_reward" to (PerkEffectKind.MOVEMENT_EXHAUSTION_REDUCTION to 1500),
            "trade_mastery" to (PerkEffectKind.TRADE_XP to 3000),
            "exploration_momentum" to (PerkEffectKind.MOVEMENT_EXHAUSTION_REDUCTION to 1000),
            "exploration_contract" to (PerkEffectKind.FALL_REDUCTION to 2000),
            "exploration_mastery" to (PerkEffectKind.MOVEMENT_EXHAUSTION_REDUCTION to 2000),
            "building_momentum" to (PerkEffectKind.BUILDING_TOOL_PRESERVATION to 1000),
            "building_contract" to (PerkEffectKind.FALL_REDUCTION to 3000),
            "building_mastery" to (PerkEffectKind.BUILDING_TOOL_PRESERVATION to 2000),
            "community_momentum" to (PerkEffectKind.NEARBY_XP to 500),
            "community_contract" to (PerkEffectKind.NEARBY_DEFENCE to 1000),
            "community_mastery" to (PerkEffectKind.NEARBY_XP to 1000),
        )
        expected.forEach { (id, effect) ->
            catalog.require(PerkId(id)).effect shouldBe effect.first
            catalog.require(PerkId(id)).basisPoints shouldBe effect.second
        }
        catalog.effect(listOf(PerkId("farming_momentum")), SpecializationPath.FARMING, PerkEffectKind.PROGRESS_BONUS) shouldBe 0
        catalog.effect(listOf(PerkId("farming_mastery")), SpecializationPath.FARMING, PerkEffectKind.PROGRESS_BONUS) shouldBe 0
    }

    "gameplay checks the equipped ids against current catalog and the same available tiers as selection" {
        val catalog = PerkCatalogLoader(Config(Files.createTempDirectory("arcranks-perks-unlocks"), "perks.yml")).load()
        val perk = catalog.require(PerkId("building_momentum"))
        val selected = listOf(perk.id, PerkId("missing"))
        val earned = mapOf(SpecializationPath.BUILDING to MasteryLevel.I)
        catalog.eligibleForGameplay(selected, earned) shouldBe setOf(perk.id)
        catalog.eligibleForGameplay(selected, emptyMap()) shouldBe emptySet()

        val reloaded = PerkCatalog(catalog.perks.map { if (it.id == perk.id) it.copy(requiredMastery = MasteryLevel.II) else it })
        reloaded.eligibleForGameplay(selected, earned) shouldBe emptySet()
    }

    "gameplay effects use strongest value, ignore unknown ids and enforce caps" {
        val catalog = PerkCatalogLoader(Config(Files.createTempDirectory("arcranks-perks-caps"), "perks.yml")).load()
        catalog.gameplayEffect(listOf(PerkId("missing"), PerkId("farming_momentum"), PerkId("farming_mastery")), PerkEffectKind.HARVEST_BONUS) shouldBe 1000
        catalog.gameplayEffect(listOf(PerkId("missing")), PerkEffectKind.HARVEST_BONUS) shouldBe 0

        shouldThrow<IllegalArgumentException> {
            PerkDefinition(PerkId("too_much"), SpecializationPath.FARMING, MasteryLevel.I,
                PerkEffectKind.HARVEST_BONUS, 1001, "perks.too_much.name", "perks.too_much.description")
        }
    }

    "legacy catalogs keep accepting custom mastery assignments" {
        PerkCatalog(validDefinitions()).perks.size shouldBe 18
        val invalid = validDefinitions().toMutableList()
        invalid[2] = invalid[2].copy(requiredMastery = MasteryLevel.I)
        PerkCatalog(invalid).perks.size shouldBe 18
    }

    "utility mechanics are unlocked flags rather than percentage rolls" {
        val root = Files.createTempDirectory("arcranks-mechanic-perks")
        val catalog = PerkCatalogLoader(Config(root, "perks.yml")).load()
        catalog.perks.filter { it.effect.mechanic }.map { it.effect }.toSet() shouldBe setOf(
            PerkEffectKind.CROP_REPLANT, PerkEffectKind.BLOCK_STACK_REFILL, PerkEffectKind.BLOCK_DROP_PICKUP,
            PerkEffectKind.FARMLAND_CARE, PerkEffectKind.TAME_PET_CARE,
        )
        catalog.gameplayEffect(listOf(PerkId("farming_angler_master")), PerkEffectKind.CROP_REPLANT) shouldBe 1
        val file = root.resolve("perks.yml")
        Files.writeString(file, Files.readString(file).replace("effect: crop_replant", "effect: crop_replant\n    basis-points: 500"))
        shouldThrow<IllegalArgumentException> { PerkCatalogLoader(Config(root, "perks.yml")).load() }
    }

    "catalog rejects duplicate ids and incompatible progress effects" {
        val base = validDefinitions().toMutableList()
        base[1] = base[1].copy(id = base[0].id)
        shouldThrow<IllegalArgumentException> { PerkCatalog(base) }

        shouldThrow<IllegalArgumentException> {
            val invalid = validDefinitions().toMutableList()
            val tradeIndex = invalid.indexOfFirst { it.path == SpecializationPath.TRADE }
            invalid[tradeIndex] = invalid[tradeIndex].copy(effect = PerkEffectKind.PROGRESS_BONUS)
            PerkCatalog(invalid)
        }
    }
})

private fun validDefinitions(): List<PerkDefinition> = SpecializationPath.entries.flatMap { path ->
    listOf(
        PerkDefinition(
            PerkId("${path.name.lowercase()}_one"),
            path,
            MasteryLevel.I,
            if (path == SpecializationPath.TRADE) PerkEffectKind.CONTRACT_TARGET_REDUCTION else PerkEffectKind.PROGRESS_BONUS,
            500,
            "perks.${path.name.lowercase()}_one.name",
            "perks.${path.name.lowercase()}_one.description",
        ),
        PerkDefinition(
            PerkId("${path.name.lowercase()}_two"),
            path,
            MasteryLevel.II,
            if (path == SpecializationPath.TRADE) PerkEffectKind.CONTRACT_REWARD_BONUS else PerkEffectKind.CONTRACT_TARGET_REDUCTION,
            1_000,
            "perks.${path.name.lowercase()}_two.name",
            "perks.${path.name.lowercase()}_two.description",
        ),
        PerkDefinition(
            PerkId("${path.name.lowercase()}_three"),
            path,
            MasteryLevel.III,
            if (path == SpecializationPath.TRADE) PerkEffectKind.CONTRACT_REWARD_BONUS else PerkEffectKind.PROGRESS_BONUS,
            1_500,
            "perks.${path.name.lowercase()}_three.name",
            "perks.${path.name.lowercase()}_three.description",
        ),
    )
}
