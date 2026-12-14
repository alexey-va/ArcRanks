package ru.ruscrafting.ranks.quest

import ru.arc.sql.SqlRuntime
import ru.ruscrafting.ranks.contract.ContractRewardComponent
import ru.ruscrafting.ranks.domain.ProgressMetric
import ru.ruscrafting.ranks.domain.SpecializationPath
import ru.ruscrafting.ranks.reward.RankReward
import ru.ruscrafting.ranks.reward.RankRewardRepository
import ru.ruscrafting.ranks.analytics.ExternalArcProductTelemetryBridge
import java.sql.Connection
import java.sql.Date
import java.sql.PreparedStatement
import java.security.MessageDigest
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

internal data class DailyQuestProgressObservation(
    val playerId: UUID,
    val questId: String,
    val rewardId: String,
    val day: LocalDate,
    val metric: ProgressMetric,
    val progress: Long,
    val target: Long,
    val percent: Int,
)

internal data class DailyQuestAdvance(
    val bonuses: Map<ProgressMetric, Long> = emptyMap(),
    val observations: List<DailyQuestProgressObservation> = emptyList(),
    val completedCount: Long = 0,
    val weeklyCompletedCount: Long = 0,
)

private data class QuestReplaceOutcome(
    val result: QuestReplaceResult,
    val oldQuestId: String? = null,
    val newQuestId: String? = null,
)

/** Personal assignments are immutable SQL snapshots. The board owner lock serializes backends;
 * path bonuses and reward obligations commit with gameplay. Reward effects use the shared ledger.
 */
class MySqlDailyQuestRepository(
    private val runtime: SqlRuntime,
    private val catalog: () -> DailyQuestCatalog = { DailyQuestCatalog(mapOf("settler" to 3), DailyQuest.ALL, rareChancePercent = 0) },
    private val rank: (UUID) -> CompletableFuture<String> = { CompletableFuture.completedFuture("settler") },
    private val clock: Clock = Clock.systemUTC(),
    private val availability: (UUID) -> CompletableFuture<Set<String>> = { CompletableFuture.completedFuture(emptySet()) },
) : RankRewardRepository {
    private val loading = ConcurrentHashMap<Pair<UUID, LocalDate>, CompletableFuture<DailyQuestBoard>>()

    fun existingBoard(playerId: UUID): CompletableFuture<DailyQuestBoard?> {
        val day = DailyQuest.day(clock.instant())
        return runtime.executor.read { readBoard(it, playerId, day) }
    }

    fun board(playerId: UUID): CompletableFuture<DailyQuestBoard> {
        val day = DailyQuest.day(clock.instant())
        val requireCurrentWeek = catalog().weeklyCount > 0
        return runtime.executor.read { readBoard(it, playerId, day, requireCurrentWeek) }.thenCompose { existing ->
            if (existing != null) CompletableFuture.completedFuture(existing)
            else assignBoard(playerId, day)
        }
    }

    /** The HUD refreshes every five seconds. Only the read is shared, never an assignment or a write. */
    fun boards(playerIds: List<UUID>): Map<UUID, CompletableFuture<DailyQuestBoard>> {
        if (playerIds.size <= 1) return playerIds.associateWith(::board)
        val day = DailyQuest.day(clock.instant())
        val requireCurrentWeek = catalog().weeklyCount > 0
        val read = runtime.executor.read { readBoards(it, playerIds, day, requireCurrentWeek) }
        return playerIds.associateWith { playerId ->
            read.handle { boards, failure ->
                when {
                    // A broken personal snapshot must not block other players in this batch.
                    failure != null -> board(playerId)
                    else -> boards[playerId]?.let { CompletableFuture.completedFuture(it) } ?: assignBoard(playerId, day)
                }
            }.thenCompose { it }
        }
    }

    private fun assignBoard(playerId: UUID, day: LocalDate): CompletableFuture<DailyQuestBoard> {
        val key = playerId to day
        val shared = loading.computeIfAbsent(key) {
            val config = catalog()
            rank(playerId).thenCompose { rankId ->
                availability(playerId).thenCompose { available ->
                    runtime.executor.transaction { connection -> assign(connection, playerId, day, rankId, config, available) }
                }
            }
        }
        shared.whenComplete { _, _ -> loading.remove(key, shared) }
        return shared.thenApply { it }
    }

    private fun assign(connection: Connection, playerId: UUID, day: LocalDate, rankId: String, config: DailyQuestCatalog, available: Set<String>): DailyQuestBoard {
        val inserted = connection.prepareStatement(
            "INSERT IGNORE INTO arc_ranks_daily_board (player_uuid, quest_day) VALUES (?, ?)",
        ).use {
            it.setString(1, playerId.toString()); it.setDate(2, Date.valueOf(day)); it.executeUpdate() == 1
        }
        val (storedDay, storedWeek) = lockPeriod(connection, playerId)
        if (storedDay > day) return checkNotNull(readBoard(connection, playerId, storedDay))
        val week = QuestPeriod.WEEKLY.start(day)
        val newDay = inserted || storedDay < day
        val newWeek = storedWeek == null || storedWeek < week
        if (!newDay && !newWeek) return checkNotNull(readBoard(connection, playerId, storedDay))
        val history = history(connection, playerId)
        val completed = completedOnce(connection, playerId)
        connection.prepareStatement("DELETE FROM arc_ranks_quest_history WHERE player_uuid = ? AND quest_day < ?").use {
            it.setString(1, playerId.toString()); it.setDate(2, Date.valueOf(day.minusDays(30))); it.executeUpdate()
        }
        if (newDay) {
            deleteGoals(connection, playerId, QuestPeriod.DAILY)
            connection.prepareStatement("UPDATE arc_ranks_daily_board SET quest_day = ?, rank_id = ?, scaling = ?, replacement_limit = ?, replacements = 0 WHERE player_uuid = ?").use {
                val scale = config.scalingByRank[rankId] ?: DailyQuestScaling()
                it.setDate(1, Date.valueOf(day)); it.setString(2, rankId)
                it.setString(3, "${scale.targetPercent},${scale.moneyPercent},${scale.bonusPercent},${scale.rareTokens ?: config.rareTokens}")
                it.setInt(4, config.replacementsPerDay); it.setString(5, playerId.toString()); it.executeUpdate()
            }
            insertGoals(connection, playerId, day, config.select(playerId, day, rankId, history, completed, available))
        }
        if (newWeek) {
            deleteGoals(connection, playerId, QuestPeriod.WEEKLY)
            insertGoals(connection, playerId, week, config.selectWeekly(playerId, week, rankId, history, completed, available), positionOffset = 21)
            if (config.weeklyCount > 0) connection.prepareStatement("UPDATE arc_ranks_daily_board SET week_start = ? WHERE player_uuid = ?").use {
                it.setDate(1, Date.valueOf(week)); it.setString(2, playerId.toString()); it.executeUpdate()
            }
        }
        return checkNotNull(readBoard(connection, playerId, day))
    }

    private fun deleteGoals(connection: Connection, playerId: UUID, period: QuestPeriod) {
        connection.prepareStatement("DELETE FROM arc_ranks_daily_goal WHERE player_uuid = ? AND period = ?").use {
            it.setString(1, playerId.toString()); it.setString(2, period.name); it.executeUpdate()
        }
    }

    private fun insertGoal(connection: Connection, playerId: UUID, day: LocalDate, position: Int, quest: DailyQuest) {
        connection.prepareStatement(GOAL_INSERT).use {
            bindGoal(it, playerId, day, position, quest)
            it.executeUpdate()
        }
        connection.prepareStatement(HISTORY_INSERT).use {
            bindHistory(it, playerId, day, quest)
            it.executeUpdate()
        }
    }

    private fun insertGoals(connection: Connection, playerId: UUID, day: LocalDate, quests: List<DailyQuest>, positionOffset: Int = 0) {
        if (quests.isEmpty()) return
        connection.prepareStatement(GOAL_INSERT).use { goals ->
            quests.forEachIndexed { position, quest -> bindGoal(goals, playerId, day, positionOffset + position, quest); goals.addBatch() }
            goals.executeBatch()
        }
        connection.prepareStatement(HISTORY_INSERT).use { history ->
            quests.forEach { quest -> bindHistory(history, playerId, day, quest); history.addBatch() }
            history.executeBatch()
        }
    }

    private fun bindGoal(statement: PreparedStatement, playerId: UUID, day: LocalDate, position: Int, quest: DailyQuest) {
        statement.apply {
            setString(1, playerId.toString()); setInt(2, position); setString(3, quest.id)
            setString(4, rewardId(playerId, day, quest)); setString(5, quest.metric.name)
            setLong(6, quest.target); setLong(7, quest.bonus); setString(8, quest.material)
            setString(9, quest.textId); setLong(10, quest.money); setLong(11, quest.tokens)
            setString(12, quest.tokenCurrency); setString(13, quest.objective)
            setString(14, quest.plan?.let(QuestPlanCodec::encode))
            setString(15, quest.plan?.let { plan -> QuestPlanCodec.encodeValues(plan.initialValues) })
            setString(16, quest.family); setString(17, quest.availability); setBoolean(18, quest.once)
            setBoolean(19, quest.scaleTarget); setBoolean(20, quest.rareEligible)
            setString(21, quest.challengeSuffix); setInt(22, quest.challengePercent)
            if (quest.itemPreset == null) setNull(23, java.sql.Types.VARCHAR) else setString(23, quest.itemPreset)
            if (quest.itemPreset == null) setNull(24, java.sql.Types.SMALLINT) else setInt(24, quest.itemAmount)
            setString(25, quest.period.name); setDate(26, Date.valueOf(quest.period.start(day)))
            if (quest.crateKey == null) setNull(27, java.sql.Types.VARCHAR) else setString(27, quest.crateKey)
            if (quest.crateKey == null) setNull(28, java.sql.Types.SMALLINT) else setInt(28, quest.crateKeyAmount)
        }
    }

    private fun bindHistory(statement: PreparedStatement, playerId: UUID, day: LocalDate, quest: DailyQuest) {
        statement.setString(1, playerId.toString())
        statement.setDate(2, Date.valueOf(day))
        statement.setString(3, quest.id)
    }

    private companion object {
        const val BOARD_SELECT = """SELECT b.player_uuid AS board_owner, g.*, r.state AS reward_state,
            b.replacement_limit, b.replacements, b.week_start, p.selected_focus FROM arc_ranks_daily_board b
            LEFT JOIN arc_ranks_daily_goal g ON g.player_uuid = b.player_uuid
            LEFT JOIN arc_ranks_daily_reward r ON r.reward_id = g.reward_id
            LEFT JOIN arc_ranks_profile p ON p.player_uuid = b.player_uuid"""
        const val GOAL_INSERT = """INSERT INTO arc_ranks_daily_goal
            (player_uuid, position, quest_id, reward_id, metric, target, bonus, material, text_id, money, tokens, token_currency,
             objective, quest_plan, step_values, quest_family, availability_key, once_quest, scale_target, rare_eligible,
             challenge_suffix, challenge_percent, item_preset, item_amount, period, assignment_day, crate_key, crate_key_amount, value)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)"""
        const val HISTORY_INSERT = "INSERT IGNORE INTO arc_ranks_quest_history (player_uuid, quest_day, quest_id) VALUES (?, ?, ?)"
    }

    private fun history(connection: Connection, playerId: UUID): Map<String, LocalDate> = connection.prepareStatement(
        "SELECT quest_id, MAX(quest_day) AS last_day FROM arc_ranks_quest_history WHERE player_uuid = ? GROUP BY quest_id",
    ).use {
        it.setString(1, playerId.toString())
        it.executeQuery().use { rows -> buildMap { while (rows.next()) put(rows.getString("quest_id"), rows.getDate("last_day").toLocalDate()) } }
    }

    private fun completedOnce(connection: Connection, playerId: UUID): Set<String> = connection.prepareStatement(
        "SELECT quest_id FROM arc_ranks_quest_once WHERE player_uuid = ?",
    ).use {
        it.setString(1, playerId.toString())
        it.executeQuery().use { rows -> buildSet { while (rows.next()) add(rows.getString("quest_id")) } }
    }

    fun replace(playerId: UUID, expectedDay: LocalDate, questId: String): CompletableFuture<QuestReplaceResult> {
        val config = catalog()
        return availability(playerId).thenCompose { available -> runtime.executor.transaction { connection ->
            val day = lockDay(connection, playerId)
            if (day != expectedDay || day != DailyQuest.day(clock.instant())) return@transaction QuestReplaceOutcome(QuestReplaceResult.STALE)
            val board = checkNotNull(readBoard(connection, playerId, day))
            val index = board.quests.indexOfFirst { it.quest.id == questId }
            if (index < 0) return@transaction QuestReplaceOutcome(QuestReplaceResult.STALE)
            val old = board.quests[index]
            if (old.completed) return@transaction QuestReplaceOutcome(QuestReplaceResult.COMPLETED)
            if (old.quest.period == QuestPeriod.WEEKLY) return@transaction QuestReplaceOutcome(QuestReplaceResult.UNAVAILABLE)
            val obsolete = old.quest.availability != null && old.quest.availability !in available
            if (config.replacementsPerDay == 0 || (!obsolete && board.replacementsLeft == 0)) return@transaction QuestReplaceOutcome(QuestReplaceResult.LIMIT)
            val (rankId, scaling) = connection.prepareStatement("SELECT rank_id, scaling FROM arc_ranks_daily_board WHERE player_uuid = ?").use {
                it.setString(1, playerId.toString())
                it.executeQuery().use { rows ->
                    check(rows.next()); val fields = rows.getString("scaling").split(','); require(fields.size == 4)
                    rows.getString("rank_id") to DailyQuestScaling(fields[0].toInt(), fields[1].toInt(), fields[2].toInt(), fields[3].toLong())
                }
            }
            val history = history(connection, playerId)
            val excluded = completedOnce(connection, playerId) + history.filterValues { it == day }.keys + board.quests.map { it.quest.id }
            val other = board.quests.filterIndexed { position, state -> position != index && state.quest.period == QuestPeriod.DAILY }
            val families = other.groupingBy { it.quest.family }.eachCount()
            val advanced = other.count { it.quest.plan != null }
            val eligible = config.pool.filter {
                it.period == QuestPeriod.DAILY && !it.objective.startsWith("account.") && it.id !in excluded && (old.quest.tokens == 0L || it.rareEligible) &&
                    (it.plan == null || advanced < config.advancedPerDay) &&
                    (it.availability == null || it.availability in available) &&
                    (it.minRank == null || config.countByRank.keys.indexOf(it.minRank) <= config.countByRank.keys.indexOf(rankId))
            }.let { candidates -> candidates.filter { (families[it.family] ?: 0) < config.maxPerFamily }.ifEmpty { candidates } }
            if (eligible.isEmpty()) return@transaction QuestReplaceOutcome(QuestReplaceResult.UNAVAILABLE)
            val replacementCatalog = config.copy(scalingByRank = config.scalingByRank + (rankId to scaling), pool = eligible)
            val candidate = replacementCatalog.select(playerId, day, rankId, history, excluded, available,
                nonce = history.size, allowRare = false, countOverride = 1).firstOrNull()
                ?: return@transaction QuestReplaceOutcome(QuestReplaceResult.UNAVAILABLE)
            val next = (if (old.quest.tokens > 0) replacementCatalog.rare(candidate, scaling) else candidate)
                .copy(money = old.quest.money, tokens = old.quest.tokens, tokenCurrency = old.quest.tokenCurrency,
                    itemPreset = old.quest.itemPreset, itemAmount = old.quest.itemAmount,
                    crateKey = old.quest.crateKey, crateKeyAmount = old.quest.crateKeyAmount)
            connection.prepareStatement("DELETE FROM arc_ranks_daily_goal WHERE player_uuid = ? AND quest_id = ?").use {
                it.setString(1, playerId.toString()); it.setString(2, questId); check(it.executeUpdate() == 1)
            }
            insertGoal(connection, playerId, day, index, next)
            if (!obsolete) connection.prepareStatement("UPDATE arc_ranks_daily_board SET replacements = replacements + 1 WHERE player_uuid = ?").use {
                it.setString(1, playerId.toString()); it.executeUpdate()
            }
            QuestReplaceOutcome(QuestReplaceResult.REPLACED, questId, next.id)
        } }.thenApply { outcome ->
            if (outcome.result == QuestReplaceResult.REPLACED) {
                ExternalArcProductTelemetryBridge.dailyQuestReplaced(
                    playerId, expectedDay.toString(), checkNotNull(outcome.oldQuestId), checkNotNull(outcome.newQuestId),
                )
            }
            outcome.result
        }
    }

    /** Resets only unfinished counters under the same lock used by completion.
     * Completed goals, event deduplication, once markers and currency obligations survive.
     */
    fun adminResetProgress(playerId: UUID, expectedDay: LocalDate, questId: String?): CompletableFuture<Int> =
        runtime.executor.transaction { connection ->
            if (lockDay(connection, playerId) != expectedDay || expectedDay != DailyQuest.day(clock.instant())) return@transaction 0
            val board = checkNotNull(readBoard(connection, playerId, expectedDay))
            val goals = board.quests.filter { !it.completed && it.rewardState == null && (questId == null || it.quest.id == questId) }
            goals.forEach { state ->
                connection.prepareStatement("UPDATE arc_ranks_daily_goal SET value = 0, step_values = ?, challenge_value = 0 WHERE player_uuid = ? AND quest_id = ?").use {
                    it.setString(1, state.quest.plan?.let { plan -> QuestPlanCodec.encodeValues(plan.initialValues) })
                    it.setString(2, playerId.toString()); it.setString(3, state.quest.id); check(it.executeUpdate() == 1)
                }
            }
            goals.size
        }

    /** Caller has prepared this day before entering its gameplay transaction.
     * External grants never call this; bonuses never feed this method recursively.
     */
    /** Preserve the repository operation used by transaction-level integrations. */
    fun advance(connection: Connection, playerId: UUID, day: LocalDate, objective: String, delta: Long): Map<ProgressMetric, Long> =
        advanceWithObservations(connection, playerId, day, objective, delta).bonuses

    internal fun advanceWithObservations(
        connection: Connection,
        playerId: UUID,
        day: LocalDate,
        objective: String,
        delta: Long,
    ): DailyQuestAdvance {
        if (lockDay(connection, playerId) != day) return DailyQuestAdvance()
        val board = checkNotNull(readBoard(connection, playerId, day))
        val bonuses = mutableMapOf<ProgressMetric, Long>()
        val observations = mutableListOf<DailyQuestProgressObservation>()
        var completedCount = 0L
        var weeklyCompletedCount = 0L
        board.quests.filter { !it.completed }.forEach { state ->
            val quest = state.quest
            val steps = quest.plan?.advance(state.stepValues, objective, delta)
            val next = if (quest.plan != null) quest.plan.progress(checkNotNull(steps))
                else if (quest.matchesObjective(objective)) quest.advance(state.value, delta) else state.value
            val challenge = if (quest.challengeSuffix != null && quest.matchesObjective(objective) && objective.endsWith(":" + quest.challengeSuffix))
                quest.advance(state.challengeValue, delta) else state.challengeValue
            if (next == state.value && steps == state.stepValues && challenge == state.challengeValue) return@forEach
            if (quest.plan == null && next == state.value && challenge == state.challengeValue) return@forEach
            connection.prepareStatement("UPDATE arc_ranks_daily_goal SET value = ?, step_values = ?, challenge_value = ? WHERE player_uuid = ? AND quest_id = ?").use {
                it.setLong(1, next); it.setString(2, steps?.let(QuestPlanCodec::encodeValues)); it.setLong(3, challenge)
                it.setString(4, playerId.toString()); it.setString(5, quest.id); check(it.executeUpdate() == 1)
            }
            val rewardId = checkNotNull(state.rewardId)
            val assignmentDay = state.assignmentDay ?: quest.period.start(day)
            val halfway = (quest.target + 1L) / 2L
            if (state.value < halfway && next >= halfway && next < quest.target) {
                observations += DailyQuestProgressObservation(
                    playerId, quest.id, rewardId, assignmentDay, quest.metric, next, quest.target, 50,
                )
            }
            if (next == quest.target) {
                if (quest.once) {
                    val fresh = connection.prepareStatement("INSERT IGNORE INTO arc_ranks_quest_once (player_uuid, quest_id) VALUES (?, ?)").use {
                        it.setString(1, playerId.toString()); it.setString(2, quest.id); it.executeUpdate() == 1
                    }
                    if (!fresh) return@forEach
                }
                bonuses[quest.metric] = Math.addExact(bonuses[quest.metric] ?: 0, quest.bonus)
                connection.prepareStatement(
                    """INSERT INTO arc_ranks_daily_reward (reward_id, player_uuid, money, tokens, token_currency, state,
                    quest_id, quest_text_id, quest_metric, quest_bonus, quest_rare, quest_advanced, item_preset, item_amount,
                    crate_key, crate_key_amount)
                    VALUES (?, ?, ?, ?, ?, 'PENDING', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                ).use {
                    it.setString(1, rewardId); it.setString(2, playerId.toString())
                    it.setLong(3, quest.payoutMoneyIncludingEarnedChallenge(challenge)); it.setLong(4, quest.tokens); it.setString(5, quest.tokenCurrency)
                    it.setString(6, quest.id); it.setString(7, quest.textId); it.setString(8, quest.metric.name); it.setLong(9, quest.bonus)
                    it.setBoolean(10, quest.tokens > 0); it.setBoolean(11, quest.plan != null || quest.challengeSuffix != null)
                    if (quest.itemPreset == null) it.setNull(12, java.sql.Types.VARCHAR) else it.setString(12, quest.itemPreset)
                    if (quest.itemPreset == null) it.setNull(13, java.sql.Types.SMALLINT) else it.setInt(13, quest.itemAmount)
                    if (quest.crateKey == null) it.setNull(14, java.sql.Types.VARCHAR) else it.setString(14, quest.crateKey)
                    if (quest.crateKey == null) it.setNull(15, java.sql.Types.SMALLINT) else it.setInt(15, quest.crateKeyAmount)
                    it.executeUpdate()
                }
                completedCount++
                if (quest.period == QuestPeriod.WEEKLY) weeklyCompletedCount++
                observations += DailyQuestProgressObservation(
                    playerId, quest.id, rewardId, assignmentDay, quest.metric, next, quest.target, 100,
                )
            }
        }
        return DailyQuestAdvance(bonuses.toMap(), observations.toList(), completedCount, weeklyCompletedCount)
    }

    fun lockDay(connection: Connection, playerId: UUID): LocalDate = lockPeriod(connection, playerId).first

    private fun lockPeriod(connection: Connection, playerId: UUID): Pair<LocalDate, LocalDate?> = connection.prepareStatement(
        "SELECT quest_day, week_start FROM arc_ranks_daily_board WHERE player_uuid = ? FOR UPDATE",
    ).use {
        it.setString(1, playerId.toString())
        it.executeQuery().use { rows ->
            check(rows.next()); rows.getDate("quest_day").toLocalDate() to rows.getDate("week_start")?.toLocalDate()
        }
    }

    private fun readBoard(connection: Connection, playerId: UUID, day: LocalDate, requireCurrentWeek: Boolean = false): DailyQuestBoard? =
        readBoards(connection, listOf(playerId), day, requireCurrentWeek)[playerId]

    private fun readBoards(
        connection: Connection,
        playerIds: List<UUID>,
        day: LocalDate,
        requireCurrentWeek: Boolean,
    ): Map<UUID, DailyQuestBoard> {
        // Keep the day marker, week, goals and reward statuses in one consistent joined statement.
        val boards = mutableMapOf<UUID, DailyQuestBoard>()
        val week = if (requireCurrentWeek) QuestPeriod.WEEKLY.start(day) else null
        val single = playerIds.singleOrNull()
        val query = if (single != null) {
            "$BOARD_SELECT WHERE b.player_uuid = ? AND b.quest_day = ? ORDER BY g.position"
        } else {
            "$BOARD_SELECT WHERE b.player_uuid IN (${playerIds.joinToString { "?" }}) AND b.quest_day = ? ORDER BY b.player_uuid, g.position"
        }
        connection.prepareStatement(query).use {
            playerIds.forEachIndexed { index, id -> it.setString(index + 1, id.toString()) }
            it.setDate(playerIds.size + 1, Date.valueOf(day))
            it.executeQuery().use { rows ->
                var owner: String? = null
                lateinit var goals: MutableList<DailyQuestProgress>
                while (rows.next()) {
                    val key = rows.getString("board_owner")
                    if (owner != key) {
                        owner = key
                        goals = mutableListOf()
                        val left = (rows.getInt("replacement_limit") - rows.getInt("replacements")).coerceAtLeast(0)
                        val focus = runCatching { SpecializationPath.valueOf(rows.getString("selected_focus")) }
                            .getOrDefault(SpecializationPath.FARMING)
                        if (week == null || rows.getDate("week_start")?.toLocalDate() == week) {
                            boards[single ?: UUID.fromString(key)] = DailyQuestBoard(day, goals, left, selectedFocus = focus)
                        }
                    }
                    val id = rows.getString("quest_id") ?: continue
                    val plan = rows.getString("quest_plan")?.let(QuestPlanCodec::decode)
                    val quest = DailyQuest(id, ProgressMetric.valueOf(rows.getString("metric")),
                        rows.getLong("target"), rows.getLong("bonus"), rows.getString("material"),
                        rows.getString("text_id"), rows.getLong("money"), rows.getLong("tokens"), rows.getString("token_currency"),
                        rows.getString("objective"), plan = plan, family = rows.getString("quest_family"),
                        availability = rows.getString("availability_key"), once = rows.getBoolean("once_quest"),
                        scaleTarget = rows.getBoolean("scale_target"), rareEligible = rows.getBoolean("rare_eligible"),
                        challengeSuffix = rows.getString("challenge_suffix"), challengePercent = rows.getInt("challenge_percent"),
                        itemPreset = rows.getString("item_preset"), itemAmount = rows.getInt("item_amount"),
                        period = QuestPeriod.valueOf(rows.getString("period")),
                        crateKey = rows.getString("crate_key"), crateKeyAmount = rows.getInt("crate_key_amount"))
                    goals += DailyQuestProgress(quest, rows.getLong("value"), rows.getString("reward_state")?.let(DailyRewardState::valueOf),
                        if (plan == null) emptyList() else QuestPlanCodec.decodeValues(checkNotNull(rows.getString("step_values")), plan),
                        rows.getLong("challenge_value"), rows.getString("reward_id"),
                        rows.getDate("assignment_day")?.toLocalDate() ?: quest.period.start(day))
                }
            }
        }
        return boards
    }

    override fun pendingRewards(playerId: UUID): CompletableFuture<List<RankReward>> = runtime.executor.read { connection ->
        val rewards = mutableListOf<RankReward>()
        connection.prepareStatement(
            "SELECT * FROM arc_ranks_daily_reward WHERE player_uuid = ? AND state = 'PENDING' ORDER BY (crate_key IS NOT NULL), created_at, reward_id LIMIT 64",
        ).use {
            it.setString(1, playerId.toString())
            it.executeQuery().use { rows ->
                while (rows.next()) rewards += RankReward(rows.getString("reward_id"), "daily", buildList {
                    val money = rows.getLong("money"); val tokens = rows.getLong("tokens")
                    if (money > 0) add(ContractRewardComponent.Money(money))
                    if (tokens > 0) add(ContractRewardComponent.Tokens(tokens, rows.getString("token_currency")))
                    val preset = rows.getString("item_preset")
                    val amount = rows.getInt("item_amount")
                    val missingAmount = rows.wasNull()
                    require((preset == null && missingAmount) ||
                        (preset != null && !missingAmount && preset.matches(Regex("[a-z0-9_-]{1,64}")) && amount in 1..64)) {
                        "Invalid daily quest item reward snapshot"
                    }
                    if (preset != null) add(ContractRewardComponent.Item(amount.toLong(), preset))
                    val crateKey = rows.getString("crate_key")
                    val crateKeyAmount = rows.getInt("crate_key_amount")
                    val missingKeyAmount = rows.wasNull()
                    require((crateKey == null && missingKeyAmount) ||
                        (crateKey != null && !missingKeyAmount && crateKey.matches(Regex("[a-z0-9_-]{1,64}")) && crateKeyAmount in 1..64)) {
                        "Invalid personal quest crate key reward snapshot"
                    }
                    if (crateKey != null) add(ContractRewardComponent.CrateKey(crateKeyAmount.toLong(), crateKey))
                }, questSummary = rows.getString("quest_text_id")?.let { textId ->
                    ru.ruscrafting.ranks.reward.QuestRewardSummary(
                        questId = rows.getString("quest_id") ?: textId,
                        textId = textId,
                        metric = ProgressMetric.valueOf(rows.getString("quest_metric")),
                        bonus = rows.getLong("quest_bonus"),
                        rare = rows.getBoolean("quest_rare"),
                        advanced = rows.getBoolean("quest_advanced"),
                    )
                })
            }
        }
        rewards
    }

    override fun markRewardGranted(playerId: UUID, rewardId: String) = mark(playerId, rewardId, DailyRewardState.GRANTED, null)
    override fun markRewardRecovery(playerId: UUID, rewardId: String, failureCode: String) = mark(playerId, rewardId, DailyRewardState.RECOVERY, failureCode)

    private fun mark(playerId: UUID, id: String, state: DailyRewardState, code: String?): CompletableFuture<Boolean> = runtime.executor.write { connection ->
        connection.prepareStatement(
            "UPDATE arc_ranks_daily_reward SET state = ?, failure_code = ? WHERE player_uuid = ? AND reward_id = ? AND state = 'PENDING'",
        ).use {
            it.setString(1, state.name); it.setString(2, code?.take(64)); it.setString(3, playerId.toString())
            it.setString(4, id); it.executeUpdate() == 1
        }
    }

    private fun rewardId(playerId: UUID, day: LocalDate, quest: DailyQuest): String {
        val period = if (quest.period == QuestPeriod.WEEKLY) ":weekly" else ""
        return MessageDigest.getInstance("SHA-256")
            .digest("$playerId:${quest.period.start(day)}$period:${quest.id}".toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it) }
    }
}
