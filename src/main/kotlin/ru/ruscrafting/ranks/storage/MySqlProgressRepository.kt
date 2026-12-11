package ru.ruscrafting.ranks.storage

import ru.arc.sql.MySqlMigrator
import ru.arc.sql.SqlRuntime
import ru.ruscrafting.ranks.domain.MasteryLevel
import ru.ruscrafting.ranks.domain.PlayerProgressProfile
import ru.ruscrafting.ranks.domain.ProgressMetric
import ru.ruscrafting.ranks.domain.ProgressSnapshot
import ru.ruscrafting.ranks.domain.SpecializationPath
import ru.ruscrafting.ranks.progress.ProgressMutation
import ru.ruscrafting.ranks.quest.MySqlDailyQuestRepository
import ru.ruscrafting.ranks.quest.DailyQuestProgressObservation
import ru.ruscrafting.ranks.analytics.ExternalArcProductTelemetryBridge
import java.sql.Connection
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture

class MySqlProgressRepository(
    private val runtime: SqlRuntime,
    val dailyQuests: MySqlDailyQuestRepository = MySqlDailyQuestRepository(runtime),
) : ProgressRepository {

    override fun initialize(): CompletableFuture<Unit> = runtime.executor
        .submit { MySqlMigrator(runtime.dataSource, MIGRATION_NAMESPACE).migrate(RankMigrations.ALL) }
        .thenCompose { runtime.executor.read { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("""SELECT EXISTS(SELECT 1 FROM arc_ranks_daily_quest legacy
                    LEFT JOIN arc_ranks_daily_board board ON board.player_uuid = legacy.player_uuid
                    WHERE legacy.quest_day >= UTC_DATE() AND legacy.value > 0 AND board.player_uuid IS NULL)""").use { rows ->
                    check(rows.next() && !rows.getBoolean(1)) {
                        "Legacy v11 daily progress exists for today. Keep the previous release until the next UTC daily reset, or explicitly migrate those assignments; no player data was reset."
                    }
                }
            }
        } }

    override fun load(playerId: UUID): CompletableFuture<PlayerProgressProfile> = runtime.executor.read { connection ->
        val values = mutableMapOf<ProgressMetric, Long>()
        connection.prepareStatement(
            "SELECT `metric`, `value` FROM `arc_ranks_progress` WHERE `player_uuid` = ?",
        ).use { statement ->
            statement.setString(1, playerId.toString())
            statement.executeQuery().use { result ->
                while (result.next()) {
                    val metric = runCatching { ProgressMetric.valueOf(result.getString("metric")) }.getOrNull() ?: continue
                    values[metric] = result.getLong("value").coerceAtLeast(0)
                }
            }
        }
        val (focus, legacyPerkLevels) = connection.prepareStatement(
            """SELECT p.selected_focus, l.path, l.mastery
                FROM (SELECT CAST(? AS CHAR(36) CHARACTER SET utf8mb4) COLLATE utf8mb4_unicode_ci AS player_uuid) requested
                LEFT JOIN arc_ranks_profile p ON p.player_uuid = requested.player_uuid
                LEFT JOIN arc_ranks_legacy_perk_level l ON l.player_uuid = requested.player_uuid""",
        ).use { statement ->
            statement.setString(1, playerId.toString())
            statement.executeQuery().use { rows ->
                check(rows.next())
                val selected = runCatching { SpecializationPath.valueOf(rows.getString("selected_focus")) }
                    .getOrDefault(SpecializationPath.FARMING)
                val levels = buildMap {
                    do {
                        val path = rows.getString("path") ?: continue
                        put(SpecializationPath.valueOf(path), MasteryLevel.entries[rows.getInt("mastery")])
                    } while (rows.next())
                }
                selected to levels
            }
        }
        PlayerProgressProfile(ProgressSnapshot(values), focus, legacyPerkLevels = legacyPerkLevels)
    }

    override fun applyMutations(
        playerId: UUID,
        mutations: List<ProgressMutation>,
    ): CompletableFuture<Unit> {
        require(mutations.isNotEmpty()) { "Progress mutation batch must not be empty" }
        require(mutations.map(ProgressMutation::metric).distinct().size == mutations.size) {
            "Progress mutation batch must contain each metric once"
        }
        return dailyQuests.board(playerId).thenCompose { _ -> runtime.executor.transaction { connection ->
            // Acquire the board before any progress row to keep a consistent cross-metric lock order.
            val creditDay = dailyQuests.lockDay(connection, playerId)
            mutations.sortedBy { it.metric.ordinal }.forEach { applyMutation(connection, playerId, it) }
            val additions = mutations.filterIsInstance<ProgressMutation.Add>()
            val ordered = additions.flatMap { it.questActions }.sortedBy { it.sequence }
                .map { it.objective to it.amount }
            val legacy = additions.filter { it.questActions.isEmpty() }.flatMap { it.questDeltas.toList() }
            val actions = ordered + legacy
            val activity = mutableMapOf<ProgressMetric, Long>()
            // Count each raw action before its specific and generic quest goals are evaluated.
            actions.forEach { (objective, amount) ->
                val metric = when {
                    objective.startsWith("harvest:") -> ProgressMetric.HARVEST_COUNT
                    objective in FISH_OBJECTIVES -> ProgressMetric.FISH_COUNT
                    objective == "enchant" -> ProgressMetric.ENCHANT_COUNT
                    else -> null
                }
                if (metric != null) activity.merge(metric, amount, Math::addExact)
            }
            applyObservedActions(connection, playerId, creditDay, actions, activity)
        } }.thenApply { observations ->
            observations.forEach(::recordQuestProgress)
            Unit
        }
    }

    override fun selectFocus(playerId: UUID, path: SpecializationPath): CompletableFuture<Unit> =
        runtime.executor.write { connection ->
            connection.prepareStatement(
                """
                INSERT INTO `arc_ranks_profile` (`player_uuid`, `selected_focus`)
                VALUES (?, ?)
                ON DUPLICATE KEY UPDATE `selected_focus` = VALUES(`selected_focus`)
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, playerId.toString())
                statement.setString(2, path.name)
                statement.executeUpdate()
            }
            Unit
        }

    override fun recordExternalEvent(event: ExternalProgressEvent): CompletableFuture<ExternalProgressResult> {
        require(event.metric !in ProgressMetric.EARLY_PROMOTION_ACTIVITY_METRICS) {
            "Lifetime promotion counters require their gameplay event"
        }
        return runtime.executor.transaction { connection ->
            val inserted = connection.prepareStatement(
                """
                INSERT IGNORE INTO `arc_ranks_progress_events`
                    (`source`, `event_id`, `player_uuid`, `metric`, `delta`)
                VALUES (?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, event.source)
                statement.setString(2, event.eventId)
                statement.setString(3, event.playerId.toString())
                statement.setString(4, event.metric.name)
                statement.setLong(5, event.delta)
                statement.executeUpdate() == 1
            }
            if (!inserted) ExternalProgressResult.DUPLICATE
            else {
                applyMutation(connection, event.playerId, ProgressMutation.Add(event.metric, event.delta))
                if (event.source == DUNGEON_SOURCE && event.metric == ProgressMetric.TRAVEL_BLOCKS) {
                    applyMutation(connection, event.playerId, ProgressMutation.Add(ProgressMetric.DUNGEON_COUNT, 1))
                }
                ExternalProgressResult.APPLIED
            }
        }
    }

    fun recordQuestEvent(source: String, eventId: String, playerId: UUID, objective: String, amount: Long): CompletableFuture<ExternalProgressResult> {
        require(source.matches(Regex("[a-z0-9_.-]{1,40}")))
        require(eventId.matches(Regex("[A-Za-z0-9:_.-]{1,120}")))
        require(objective.matches(Regex("[a-z0-9_.:-]{1,96}")) && amount in 1..1_000_000_000)
        return dailyQuests.board(playerId).thenCompose { _ -> runtime.executor.transaction { connection ->
            val creditDay = dailyQuests.lockDay(connection, playerId)
            val inserted = connection.prepareStatement(
                "INSERT IGNORE INTO arc_ranks_quest_event (source, event_id, player_uuid, objective, amount) VALUES (?, ?, ?, ?, ?)",
            ).use {
                it.setString(1, source); it.setString(2, eventId); it.setString(3, playerId.toString())
                it.setString(4, objective); it.setLong(5, amount); it.executeUpdate() == 1
            }
            if (!inserted) ExternalProgressResult.DUPLICATE to emptyList<DailyQuestProgressObservation>() else {
                val activity = mutableMapOf<ProgressMetric, Long>()
                if (source == CONTRACT_DELIVERY_SOURCE && objective.startsWith("contract.delivery:")) {
                    activity[ProgressMetric.DELIVERY_COUNT] = 1
                }
                val observations = applyObservedActions(connection, playerId, creditDay, listOf(objective to amount), activity)
                ExternalProgressResult.APPLIED to observations
            }
        } }.thenApply { (result, observations) ->
            observations.forEach(::recordQuestProgress)
            result
        }
    }

    private fun applyObservedActions(
        connection: Connection,
        playerId: UUID,
        day: LocalDate,
        actions: List<Pair<String, Long>>,
        activity: MutableMap<ProgressMetric, Long>,
    ): List<DailyQuestProgressObservation> {
        val observations = mutableListOf<DailyQuestProgressObservation>()
        actions.forEach { (objective, amount) ->
            val advance = dailyQuests.advanceWithObservations(connection, playerId, day, objective, amount)
            observations += advance.observations
            advance.bonuses.forEach { (metric, bonus) ->
                applyMutation(connection, playerId, ProgressMutation.Add(metric, bonus))
            }
            if (advance.completedCount > 0) activity.merge(ProgressMetric.QUEST_COUNT, advance.completedCount, Math::addExact)
            if (advance.weeklyCompletedCount > 0) {
                activity.merge(ProgressMetric.WEEKLY_QUEST_COUNT, advance.weeklyCompletedCount, Math::addExact)
            }
        }
        activity.forEach { (metric, amount) -> applyMutation(connection, playerId, ProgressMutation.Add(metric, amount)) }
        return observations
    }

    private fun recordQuestProgress(observation: DailyQuestProgressObservation) {
        ExternalArcProductTelemetryBridge.dailyQuestProgress(
            playerId = observation.playerId,
            event = if (observation.percent >= 100) "daily_quest_completed" else "daily_quest_progress_checkpoint",
            questId = observation.questId,
            rewardId = observation.rewardId,
            day = observation.day.toString(),
            metric = observation.metric.name.lowercase(),
            progress = observation.progress,
            target = observation.target,
            percent = observation.percent,
        )
    }

    private fun applyMutation(connection: Connection, playerId: UUID, mutation: ProgressMutation) {
        val update = when (mutation) {
            is ProgressMutation.Add -> "LEAST(9223372036854775807, `value` + VALUES(`value`))"
            is ProgressMutation.Maximum -> "GREATEST(`value`, VALUES(`value`))"
        }
        val amount = when (mutation) {
            is ProgressMutation.Add -> mutation.delta
            is ProgressMutation.Maximum -> mutation.value
        }
        connection.prepareStatement(
            """
            INSERT INTO `arc_ranks_progress` (`player_uuid`, `metric`, `value`)
            VALUES (?, ?, ?)
            ON DUPLICATE KEY UPDATE `value` = $update
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, playerId.toString())
            statement.setString(2, mutation.metric.name)
            statement.setLong(3, amount)
            statement.executeUpdate()
        }
    }

    private companion object {
        const val MIGRATION_NAMESPACE = "arc_ranks"
        const val DUNGEON_SOURCE = "elitemobs_dungeon"
        const val CONTRACT_DELIVERY_SOURCE = "arc_contract_delivery"
        val FISH_OBJECTIVES = setOf("fish:cod", "fish:salmon", "fish:pufferfish", "fish:tropical_fish")
    }
}
