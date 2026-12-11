package ru.ruscrafting.ranks.storage

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import ru.arc.sql.SqlConnectionConfig
import ru.arc.sql.SqlRuntime
import ru.arc.sql.SqlSslMode
import ru.arc.testing.containers.MySqlTestService
import ru.arc.testing.containers.MySqlTestSettings
import ru.ruscrafting.ranks.domain.ProgressMetric
import ru.ruscrafting.ranks.progress.ProgressBuffer
import ru.ruscrafting.ranks.quest.DailyQuest
import ru.ruscrafting.ranks.quest.DailyQuestCatalog
import ru.ruscrafting.ranks.quest.MySqlDailyQuestRepository
import ru.ruscrafting.ranks.quest.QuestPeriod
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class MySqlLifetimeProgressIntegrationTest : StringSpec({
    "lifetime activity counts raw actions and deduplicated completions and restores confirmed history" {
        MySqlTestService.start(MySqlTestSettings(database = "arc_ranks_lifetime_test")).use { mysql ->
            val endpoint = mysql.endpoint
            SqlRuntime.create(
                SqlConnectionConfig(
                    host = endpoint.host, port = endpoint.port, database = endpoint.database,
                    username = endpoint.username, password = endpoint.password,
                    sslMode = SqlSslMode.DISABLED, minimumIdle = 0, maximumPoolSize = 2,
                ),
                "arc-ranks-lifetime-test",
            ).use { runtime ->
                val catalog = DailyQuestCatalog(
                    countByRank = mapOf("settler" to 2),
                    pool = listOf(
                        DailyQuest("harvest", ProgressMetric.CROPS_HARVESTED, 2, 2, "WHEAT", objective = "harvest"),
                        DailyQuest("wheat", ProgressMetric.CROPS_HARVESTED, 2, 2, "WHEAT", objective = "harvest:wheat"),
                        DailyQuest("custom_weekly", ProgressMetric.PRODUCTION_ACTIONS, 2, 3, "BOOK",
                            objective = "enchant", period = QuestPeriod.WEEKLY, money = 0,
                            crateKey = "another_weekly_key", crateKeyAmount = 1),
                    ),
                    rareChancePercent = 0,
                    weeklyCount = 1,
                )
                val quests = MySqlDailyQuestRepository(
                    runtime, catalog = { catalog }, clock = Clock.fixed(Instant.parse("2026-12-10T12:00:00Z"), ZoneOffset.UTC),
                )
                val repository = MySqlProgressRepository(runtime, quests)
                val peer = MySqlProgressRepository(runtime, quests)
                repository.initialize().join()
                val player = UUID.randomUUID()
                val buffer = ProgressBuffer(32, repository::applyMutations)
                fun observe(metric: ProgressMetric, objective: String) {
                    buffer.recordCounter(player, metric, 10, mapOf(objective to 1L)) shouldBe true
                }

                repeat(2) { observe(ProgressMetric.CROPS_HARVESTED, "harvest:wheat") }
                observe(ProgressMetric.CROPS_HARVESTED, "harvest:potatoes")
                observe(ProgressMetric.CROPS_HARVESTED, "breed:cow")
                listOf("fish:cod", "fish:salmon", "fish:tropical_fish", "fish:pufferfish", "fish:leather", "fish").forEach {
                    observe(ProgressMetric.CROPS_HARVESTED, it)
                }
                repeat(2) { observe(ProgressMetric.PRODUCTION_ACTIONS, "enchant") }
                observe(ProgressMetric.PRODUCTION_ACTIONS, "smith")
                buffer.flush(player).join()
                quests.board(player).join().quests.count { it.completed } shouldBe 3

                val submissionId = "submission-1"
                repository.recordQuestEvent("arc_contract_items", submissionId, player, "contract.items:forge_iron_ingot", 64)
                    .join() shouldBe ExternalProgressResult.APPLIED
                repository.recordQuestEvent("arc_contract_delivery", submissionId, player, "contract.delivery:forge_iron_ingot", 1)
                    .join() shouldBe ExternalProgressResult.APPLIED
                peer.recordQuestEvent("arc_contract_delivery", submissionId, player, "contract.delivery:forge_iron_ingot", 1)
                    .join() shouldBe ExternalProgressResult.DUPLICATE

                val dungeon = ExternalProgressEvent(player, "elitemobs_dungeon", "run-1", ProgressMetric.TRAVEL_BLOCKS, 500)
                repository.recordExternalEvent(dungeon).join() shouldBe ExternalProgressResult.APPLIED
                peer.recordExternalEvent(dungeon).join() shouldBe ExternalProgressResult.DUPLICATE
                repository.recordQuestEvent(dungeon.source, dungeon.eventId, player, "dungeon.complete:mine:flawless", 1)
                    .join() shouldBe ExternalProgressResult.APPLIED
                shouldThrow<IllegalArgumentException> {
                    repository.recordExternalEvent(ExternalProgressEvent(player, "admin", "fake", ProgressMetric.HARVEST_COUNT, 99))
                }

                val progress = repository.load(player).join().progress
                progress.value(ProgressMetric.CROPS_HARVESTED) shouldBe 104L
                progress.value(ProgressMetric.PRODUCTION_ACTIONS) shouldBe 33L
                progress.value(ProgressMetric.TRAVEL_BLOCKS) shouldBe 500L
                val lifetime = mapOf(
                    ProgressMetric.HARVEST_COUNT to 3L, ProgressMetric.DELIVERY_COUNT to 1L,
                    ProgressMetric.ENCHANT_COUNT to 2L, ProgressMetric.DUNGEON_COUNT to 1L,
                    ProgressMetric.FISH_COUNT to 4L, ProgressMetric.QUEST_COUNT to 3L, ProgressMetric.WEEKLY_QUEST_COUNT to 1L,
                )
                progress.asMap().filterKeys { it in ProgressMetric.EARLY_PROMOTION_ACTIVITY_METRICS } shouldBe lifetime

                runtime.executor.write { connection ->
                    // Simulate old event/reward rows without the new projection, plus rolled-over rewards.
                    connection.prepareStatement(
                        """DELETE FROM arc_ranks_progress WHERE player_uuid = ?
                            AND metric IN ('DELIVERY_COUNT', 'DUNGEON_COUNT', 'QUEST_COUNT', 'WEEKLY_QUEST_COUNT')""",
                    ).use { statement ->
                        statement.setString(1, player.toString()); statement.executeUpdate()
                    }
                    connection.prepareStatement(
                        """INSERT INTO arc_ranks_daily_reward
                            (reward_id, player_uuid, money, tokens, token_currency, state, quest_id, crate_key, crate_key_amount)
                            VALUES ('legacy_weekly_reward_001', ?, 0, 0, 'tokens', 'GRANTED', 'weekly_harvest', 'case_weekly', 1),
                                   ('legacy_unknown_reward_01', ?, 0, 0, 'tokens', 'RECOVERY', 'unknown_period', 'case_weekly', 1)""",
                    ).use { statement ->
                        statement.setString(1, player.toString()); statement.setString(2, player.toString()); statement.executeUpdate()
                    }
                    repeat(2) {
                        RankMigrations.ALL.single { it.version == 24 }.statements.forEach { sql ->
                            connection.createStatement().use { it.execute(sql) }
                        }
                    }
                }.join()
                val restored = peer.load(player).join().progress.asMap()
                restored.filterKeys { it in ProgressMetric.EARLY_PROMOTION_ACTIVITY_METRICS } shouldBe
                    lifetime + mapOf(ProgressMetric.QUEST_COUNT to 5L, ProgressMetric.WEEKLY_QUEST_COUNT to 2L)
            }
        }
    }
})
