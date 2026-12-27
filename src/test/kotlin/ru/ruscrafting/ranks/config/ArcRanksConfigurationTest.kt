package ru.ruscrafting.ranks.config

import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import ru.arc.config.Config
import ru.arc.config.ConfigManager
import ru.ruscrafting.ranks.domain.RankId
import java.nio.file.Files

class ArcRanksConfigurationTest : StringSpec({
    afterTest { ConfigManager.clear() }

    "fresh byte-identical generations are a real no-op" {
        val root = Files.createTempDirectory("arcranks-config-noop")
        val loader = ArcRanksConfigLoader(root) { "test-secret" }

        val first = loader.load(1)
        val second = loader.load(2)

        (first !== second) shouldBe true
        (first.ranks.catalog !== second.ranks.catalog) shouldBe true
        (first.perks !== second.perks) shouldBe true
        ArcRanksConfigDiffer.diff(first, second).noChanges shouldBe true
        first.fingerprints.files.values.joinToString() shouldNotContain "test-secret"
        first.fingerprints.files.keys.contains("clan-quests.yml") shouldBe true
    }

    "changes to promotion prices and personal rewards reload together without a restart" {
        val root = Files.createTempDirectory("arcranks-price-reload")
        val loader = ArcRanksConfigLoader(root) { "test-secret" }
        val current = loader.load(1)
        Config(root, "ranks.yml").apply {
            setLong("ranks.peasant.price-coins", 250L)
            saveStrict()
        }
        Config(root, "daily-quests.yml").apply {
            setLong("rewards.money", 50L)
            setLong("quests.weekly_harvest.money", 0L)
            saveStrict()
        }
        val old = loader.load(2)
        val changes = ArcRanksConfigDiffer.diff(old, current)
        changes.restartRequired shouldBe emptySet()
        changes.liveAreas shouldBe setOf(ArcRanksLiveArea.RANK_RULES, ArcRanksLiveArea.PROGRESS)
    }

    "clan catalog reload is isolated frozen progress configuration and cannot add currency rewards" {
        val root = Files.createTempDirectory("arcranks-config-clan")
        val loader = ArcRanksConfigLoader(root) { "test-secret" }
        val active = loader.load(1)
        val store = ArcRanksConfigStore(active)
        val project = active.clanQuests.pool.first()
        Config(root, "clan-quests.yml").apply {
            setLong("projects.${project.id}.steps.1.target", project.plan.steps.first().target + 1)
            saveStrict()
        }
        val changed = loader.load(2)
        ArcRanksConfigDiffer.diff(active, changed).liveAreas shouldBe setOf(ArcRanksLiveArea.PROGRESS)
        (store.current() === active) shouldBe true
        active.clanQuests.pool.first().plan.steps.first().target shouldBe project.plan.steps.first().target

        Config(root, "clan-quests.yml").apply {
            setLong("rewards.money", 100)
            saveStrict()
        }
        shouldThrowAny { loader.load(3) }
        (store.current() === active) shouldBe true
    }

    "invalid isolated locale candidate leaves active generation and ConfigManager untouched" {
        val root = Files.createTempDirectory("arcranks-config-isolation")
        val loader = ArcRanksConfigLoader(root) { "test-secret" }
        val active = loader.load(1)
        val store = ArcRanksConfigStore(active)
        val plain = PlainTextComponentSerializer.plainText()
        val oldTitle = plain.serialize(active.locale.render("gui.title"))
        val version = ConfigManager.getVersion()
        Config(root, "lang/ru.yml").apply {
            setString("gui.title", "<italic:false>Кандидат")
            removeKey("commands.help")
            saveStrict()
        }

        shouldThrowAny { loader.load(2) }

        (store.current() === active) shouldBe true
        plain.serialize(active.locale.render("gui.title")) shouldBe oldTitle
        ConfigManager.getVersion() shouldBe version
    }

    "live gameplay, presentation, schedule, and catalog rules are classified together" {
        val root = Files.createTempDirectory("arcranks-config-live-diff")
        val loader = ArcRanksConfigLoader(root) { "test-secret" }
        val current = loader.load(1)
        Config(root, "config.yml").apply {
            setString("promotion-mode", "ACTIVE")
            setBoolean("features.perks", false)
            setLong("reminders.cooldown-seconds", 3_600)
            setLong("progress.sample-ticks", 2_400)
            setInt("analytics.maximum-metric-keys", 640)
            setInt("gui.back.custom-model-data", 42)
            setLong("celebration.scenes.quest_burst.duration-ticks", 32)
            saveStrict()
        }
        Config(root, "ranks.yml").apply {
            setLong("ranks.peasant.price-coins", current.ranks.catalog.require(RankId("peasant")).priceCoins + 1)
            saveStrict()
        }
        Config(root, "perks.yml").apply {
            setInt("perks.farming_momentum.basis-points", 600)
            saveStrict()
        }
        Config(root, "contracts.yml").apply {
            setLong("targets.farming", 125)
            saveStrict()
        }
        Config(root, "weekly-kits.yml").apply {
            setInt("kits.settler.minimum-free-slots", 2)
            saveStrict()
        }

        val diff = ArcRanksConfigDiffer.diff(current, loader.load(2))

        diff.restartRequired shouldBe emptySet()
        diff.liveAreas.shouldContainAll(
            ArcRanksLiveArea.PROMOTION,
            ArcRanksLiveArea.FEATURES,
            ArcRanksLiveArea.REMINDERS,
            ArcRanksLiveArea.PROGRESS,
            ArcRanksLiveArea.ANALYTICS,
            ArcRanksLiveArea.GUI,
            ArcRanksLiveArea.CELEBRATION,
            ArcRanksLiveArea.RANK_RULES,
            ArcRanksLiveArea.PERK_RULES,
            ArcRanksLiveArea.CONTRACTS,
            ArcRanksLiveArea.WEEKLY_KITS,
        )
    }

    "restart-only changes are aggregated and never expose the database secret" {
        val root = Files.createTempDirectory("arcranks-config-restart")
        var secret = "old-secret"
        val loader = ArcRanksConfigLoader(root) { secret }
        val current = loader.load(1)
        Config(root, "config.yml").apply {
            setString("server-id", "survival-two")
            setInt("mysql.port", 3_307)
            setLong("runtime.startup-timeout-seconds", 45)
            saveStrict()
        }
        Config(root, "ranks.yml").apply {
            setString("ranks.peasant.group", "rank_peasant_two")
            saveStrict()
        }
        secret = "rotated-secret"

        val diff = ArcRanksConfigDiffer.diff(current, loader.load(2))

        diff.restartRequired.shouldContainAll(
            "server-id",
            "mysql.port",
            "mysql.password",
            "runtime.startup-timeout-seconds",
            "ranks.peasant.group",
        )
        diff.toString() shouldNotContain "rotated-secret"
    }

    "dungeon entrance changes reload as live progress configuration and reject invalid candidates" {
        val root = Files.createTempDirectory("arcranks-config-dungeon-travel")
        val loader = ArcRanksConfigLoader(root) { "test-secret" }
        val current = loader.load(1)
        val store = ArcRanksConfigStore(current)
        Config(root, "config.yml").apply {
            setStructured("quest-travel.dungeons", mapOf("em_id_the_mines" to mapOf(
                "server" to "spawn", "world" to "em_adventurers_guild", "x" to 100.5, "y" to 78.0, "z" to 200.5,
            )))
            saveStrict()
        }

        val diff = ArcRanksConfigDiffer.diff(current, loader.load(2))
        diff.restartRequired shouldBe emptySet()
        diff.liveAreas shouldBe setOf(ArcRanksLiveArea.PROGRESS)

        Config(root, "config.yml").apply {
            setString("quest-travel.dungeons.em_id_the_mines.x", "NaN")
            saveStrict()
        }
        shouldThrowAny { loader.load(3) }
        (store.current() === current) shouldBe true
    }

    "misspelled or missing gui item keys reject the isolated candidate" {
        val root = Files.createTempDirectory("arcranks-config-gui-keys")
        val loader = ArcRanksConfigLoader(root) { "test-secret" }
        loader.load(1)
        Config(root, "config.yml").apply {
            removeKey("gui.items.perk-available")
            setString("gui.items.perk-availabe.material", "BOOK")
            setInt("gui.items.perk-availabe.custom-model-data", 0)
            saveStrict()
        }

        val failure = shouldThrowAny { loader.load(2) }

        failure.message.orEmpty() shouldNotContain "test-secret"
        failure.message.orEmpty().contains("perk-available") shouldBe true
        failure.message.orEmpty().contains("perk-availabe") shouldBe true
    }

    "invalid live weekly kit icon rejects the isolated candidate" {
        val root = Files.createTempDirectory("arcranks-config-kit-icon")
        val loader = ArcRanksConfigLoader(root) { "test-secret" }
        loader.load(1)
        Config(root, "weekly-kits.yml").apply {
            setString("kits.settler.icon.material", "NOT_A_REAL_MATERIAL")
            saveStrict()
        }

        val failure = shouldThrowAny { loader.load(2) }

        failure.message.orEmpty() shouldNotContain "test-secret"
        failure.message.orEmpty().contains("weekly-kits.settler.icon") shouldBe true
    }
})
