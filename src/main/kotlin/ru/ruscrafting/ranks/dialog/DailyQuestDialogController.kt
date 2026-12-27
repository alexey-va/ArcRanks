package ru.ruscrafting.ranks.dialog

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.text.TextAlignment
import ru.ruscrafting.ranks.quest.DailyQuest
import ru.ruscrafting.ranks.quest.DailyQuestBoard
import ru.ruscrafting.ranks.quest.DailyQuestProgress
import ru.ruscrafting.ranks.quest.DailyQuestHints
import ru.ruscrafting.ranks.quest.DailyRewardState
import ru.ruscrafting.ranks.quest.QuestMode
import ru.ruscrafting.ranks.quest.QuestPeriod
import ru.ruscrafting.ranks.quest.QuestReplaceResult
import ru.ruscrafting.ranks.quest.QuestTrackingView
import ru.ruscrafting.ranks.quest.rewardLore
import ru.ruscrafting.ranks.text.RankLocale
import ru.ruscrafting.ranks.text.TooltipLayout
import ru.ruscrafting.ranks.clan.ClanQuestBoard
import java.time.LocalDate
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Native dialogue view of the daily board; all progress mutations remain in the quest owners. */
class DailyQuestDialogController(
    private val runtime: PaperDialogRuntime,
    private val load: (UUID) -> CompletableFuture<DailyQuestBoard>,
    private val selected: (UUID, DailyQuestBoard) -> String? = { _, _ -> null },
    private val track: (Player, DailyQuestBoard, String) -> CompletableFuture<Unit> = { _, _, _ -> CompletableFuture.completedFuture(Unit) },
    private val diagnose: (UUID, DailyQuestProgress) -> String? = { _, _ -> null },
    private val trackingEnabled: () -> Boolean = { true },
    private val replace: (UUID, LocalDate, String) -> CompletableFuture<QuestReplaceResult> =
        { _, _, _ -> CompletableFuture.completedFuture(QuestReplaceResult.UNAVAILABLE) },
    private val generation: () -> Long = { 0L },
    private val tasks: LifecycleTaskScope,
    private val locale: () -> RankLocale,
    private val openRank: (Player) -> Unit,
    private val openDungeon: (Player, String) -> Boolean = { _, _ -> false },
    private val travelLocations: (String) -> List<String> = { emptyList() },
    private val travel: (Player, String, String) -> Boolean = { _, _, _ -> false },
    private val closeOnEscape: (Player) -> Boolean = { false },
    private val openClanQuests: (Player) -> Unit = {},
    private val loadClanQuests: (UUID) -> CompletableFuture<ClanQuestBoard?> = { CompletableFuture.completedFuture(null) },
    private val now: () -> Instant = { Instant.now() },
) : Listener {
    private val serial = AtomicLong()
    private val navigation = ConcurrentHashMap<UUID, Navigation>()
    private val clanSummaries = ConcurrentHashMap<UUID, ClanSummary>()

    /** Entry from another dialog keeps the existing PaperDialogHistory flow. */
    fun open(player: Player) {
        loadBoard(player, QuestPeriod.DAILY, CATALOG_ID)
    }

    /** Command/hotkey entry starts a new native-dialog flow. */
    fun beginFlowAndOpen(player: Player) {
        runtime.beginFlow(player)
        loadBoard(player, QuestPeriod.DAILY, CATALOG_ID)
    }

    fun beginWeeklyFlowAndOpen(player: Player) {
        runtime.beginFlow(player)
        loadBoard(player, QuestPeriod.WEEKLY, CATALOG_ID)
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        navigation.remove(event.player.uniqueId)
        clanSummaries.remove(event.player.uniqueId)
    }

    private fun loadBoard(
        player: Player, period: QuestPeriod, targetId: String, detailId: String? = null,
    ) {
        val expectedGeneration = generation()
        val token = showLoading(player, targetId, expectedGeneration)
        val clan = runCatching { loadClanQuests(player.uniqueId) }
            .getOrElse { CompletableFuture.failedFuture(it) }
            .handle { board, failure -> ClanSummary(board, failure != null) }
        load(player.uniqueId).thenCombine(clan) { board, summary -> board to summary }.whenCompleteSync(tasks) { result, failure ->
            if (!current(player, token, expectedGeneration)) return@whenCompleteSync
            if (failure != null || result == null) {
                showError(player, period, targetId)
                return@whenCompleteSync
            }
            val (board, summary) = result
            clanSummaries[player.uniqueId] = summary
            val state = detailId?.let { id -> board.quests.firstOrNull { it.quest.id == id } }
            if (state != null) showDetail(player, board, state)
            else showCatalog(player, board, period)
        }
    }

    /** One native scrolling list per period. Keep board order and restore the period even if assignments change. */
    private fun showCatalog(player: Player, board: DailyQuestBoard, requested: QuestPeriod, notice: Component? = null) {
        val shownAt = now()
        val byPeriod = board.quests.groupBy { it.quest.period }
        val visible = byPeriod[requested] ?: byPeriod.values.firstOrNull().orEmpty()
        val period = visible.firstOrNull()?.quest?.period ?: requested
        val trackedId = selected(player.uniqueId, board)
        val title = if (visible.isEmpty()) tr("daily-dialog.title", player) else {
            val done = tr("dialogs.atlas.progress", player, mapOf(
                "value" to locale().text(visible.count { it.completed }),
                "target" to locale().text(visible.size),
            ))
            val remaining = locale().renderQuestTimeRemaining(board.expiresAt(visible.first().quest), player, shownAt)
            tr("dialog-table.${period.name.lowercase()}-quests", player)
                .append(Component.text("  ✔ ")).append(done).append(Component.text("  ·  ")).append(remaining)
        }
        val sections = buildList {
            notice?.let { add(RankAtlas.panel { line(it) }) }
            if (visible.isEmpty()) add(RankAtlas.panel { line(tr("daily-dialog.empty", player)) })
            if (!trackingEnabled()) add(body("daily-dialog.tracker-disabled-tooltip", player))
        }
        val buttons = buildList {
            visible.forEach { state ->
                val quest = state.quest
                val view = QuestTrackingView.of(state)
                val style = when {
                    state.completed -> RankAtlas.State.COMPLETED
                    quest.id in board.unavailableQuestIds -> RankAtlas.State.LOCKED
                    trackedId == quest.id -> RankAtlas.State.SELECTED
                    else -> RankAtlas.State.NORMAL
                }
                // A chain shows the current action. Choice and collection counters belong to the whole objective.
                val step = view.stepTextId?.takeIf { quest.plan?.mode == QuestMode.CHAIN }
                val name = shortQuestName(player, state, step)
                val caption = tr("dialogs.atlas.goal-${style.name.lowercase()}", player, mapOf("goal" to name))
                val progress = tr("dialogs.atlas.progress", player, mapOf(
                    "value" to locale().text(if (step == null) state.value else view.value),
                    "target" to locale().text(if (step == null) quest.target else view.target),
                ))
                val values = questValues(player, state, board)
                val tip = questTooltip(player, state, board, shownAt, values)
                val action = button("goal_${quest.id}", caption, tip) { showDetail(player, board, state) }
                val coins = if (quest.money > 0) tr("daily.tracking.bossbar-money", player, mapOf("amount" to values.getValue("money"))) else null
                val tokens = if (quest.tokens > 0) tr("daily.tracking.bossbar-tokens", player, mapOf("amount" to values.getValue("tokens"))) else null
                val payout = Component.join(JoinConfiguration.separator(Component.space()), listOfNotNull(coins, tokens))
                val fallback = Component.join(JoinConfiguration.separator(Component.space()), buildList {
                    add(progress)
                    coins?.let(::add)
                    if (quest.tokens > 0) add(tr("dialogs.atlas.tokens", player, values))
                    if (quest.itemPreset != null) add(tr("dialogs.atlas.item", player, values))
                    if (quest.crateKey != null) add(tr("daily.tracking.bossbar-key", player, mapOf("amount" to values.getValue("key-amount"))))
                })
                add(RankAtlas.questRow(
                    action, questIcon(view.objective), progress, payout, fallback, quest.itemAmount, quest.crateKeyAmount,
                ))
            }
            byPeriod.forEach { (other, quests) ->
                if (other == period) return@forEach
                val id = other.name.lowercase()
                val values = mapOf("done" to locale().text(quests.count { it.completed }), "total" to locale().text(quests.size))
                add(RankAtlas.control(
                    button(id, tr("dialogs.atlas.journal-$id", player, values), tr("dialogs.atlas.journal-$id-tip", player, values)) {
                        loadBoard(player, other, CATALOG_ID)
                    },
                    RankAtlas.Control.WOOD, RankAtlas.Icon.BOOK,
                ))
            }
            add(RankAtlas.control(
                button("rank", "daily-dialog.rank", player, "daily-dialog.rank-tooltip") { openRank(player) },
                RankAtlas.Control.BLUE, RankAtlas.Icon.SHIELD,
            ))
            val clanTip = TooltipLayout.dialog(listOf(
                tr("daily-dialog.clan-label", player), clanSummary(player), Component.empty(), tr("clan-personal.tooltip", player),
            ))
            add(RankAtlas.control(
                button("clan", tr("dialogs.atlas.clan", player), clanTip) { openClanQuests(player) },
                RankAtlas.Control.GREEN, RankAtlas.Icon.DUEL,
            ))
        }
        present(player, PaperDialogScreen(
            id = CATALOG_ID, title = title, body = sections, buttons = buttons, exitButton = footer(player), columns = 1,
        ), reopen = { loadBoard(player, period, CATALOG_ID) })
    }

    private fun questIcon(objective: String) = when (DailyQuestHints.category(objective)) {
        "harvest", "breed", "farm-job" -> RankAtlas.Icon.WHEAT
        "craft", "smith", "sidejob" -> RankAtlas.Icon.GEARS
        "mine-job", "lumber-job" -> RankAtlas.Icon.PICK
        "smelt" -> RankAtlas.Icon.FIRE
        "decorate", "build", "builder", "furniture" -> RankAtlas.Icon.HOUSE
        "dungeon" -> RankAtlas.Icon.SWORD
        "mount" -> RankAtlas.Icon.SADDLE
        "enchant" -> RankAtlas.Icon.BOOK
        "trade", "contract", "casino" -> RankAtlas.Icon.AUCTION
        "active" -> RankAtlas.Icon.HOURGLASS
        "community", "team" -> RankAtlas.Icon.SHIELD
        "travel", "fish" -> RankAtlas.Icon.COMPASS
        else -> RankAtlas.Icon.MAP
    }

    private fun showDetail(player: Player, board: DailyQuestBoard, state: DailyQuestProgress, notice: Component? = null) {
        val shownAt = now()
        val quest = state.quest
        val view = QuestTrackingView.of(state)
        val questName = displayQuestName(player, state)
        val values = questValues(player, state, board)
        val detail = listOf(
            RankAtlas.header(
                if (quest.plan != null) completedGoals(player, values)
                else tr("dialog-table.progress", player) to tr("dialog-table.progress-value", player, values),
                tr("daily-dialog.period-${quest.period.name.lowercase()}", player) to
                    locale().renderQuestTimeRemaining(board.expiresAt(quest), player, shownAt),
            ),
            RankAtlas.panel(wide = true) {
                notice?.let { line(it) }
                // A chain has one actionable step. A choice must still explain all the alternatives.
                val step = view.stepTextId?.takeIf { quest.plan?.mode == QuestMode.CHAIN }
                if (step != null) line(tr("daily-dialog.current-step", player, values))
                val objectiveValues = values + mapOf(
                    "target" to locale().text(if (step != null) view.target else quest.target).color(TextColor.color(0xffcc78)),
                    "value" to locale().text(if (step != null) view.value else state.value),
                )
                val objective = step ?: quest.textId
                // The steps already name every crop and the bonus has its own counter below.
                when (objective) {
                    "harvest_basket", "dungeon_challenge" ->
                        line(tr("dialogs.atlas.$objective", player, objectiveValues), TextAlignment.LEFT)
                    else -> locale().renderLines("daily.$objective.description", player, objectiveValues)
                        .forEach { line(it, TextAlignment.LEFT) }
                }
                val rewards = buildList {
                    if (quest.money > 0) add(tr("dialog-table.coins", player) to tr("dialog-table.coin-value", player, values))
                    if (quest.tokens > 0) add(tr("dialog-table.tokens", player) to tr("dialog-table.token-value", player, values))
                    if (quest.itemPreset != null) add(tr("dialog-table.item", player) to tr("dialog-table.item-value", player, values))
                    if (quest.crateKey != null) add(tr("dialog-table.crate-key", player) to tr("dialog-table.crate-key-value", player, values))
                }
                when {
                    rewards.size == 1 && quest.money > 0 ->
                        fact(tr("daily-dialog.reward-heading", player) to rewards.single().second)
                    rewards.size == 1 && quest.crateKey != null -> line(tr("daily.key-reward", player, values))
                    rewards.isNotEmpty() -> {
                        line(tr("daily-dialog.reward-heading", player))
                        metrics(rewards)
                    }
                }
                if (quest.crateKey != null) line(tr("dialogs.atlas.key-delivery", player))
                if (quest.challengePercent > 0) {
                    fact(tr("dialogs.atlas.flawless", player, values) to tr("dialogs.atlas.bonus", player, values))
                }
                planLines(player, state, values, showHeading = step == null).forEach { line(TooltipLayout.adaptNativeColors(it), TextAlignment.LEFT) }
                diagnose(player.uniqueId, state)?.let { reason ->
                    line(tr("daily-dialog.diagnostic", player, mapOf("reason" to tr("daily.reason.$reason", player))))
                }
                if (state.completed || quest.period != QuestPeriod.DAILY) {
                    line(locale().renderQuestPeriodHint(board, state, player))
                }
                if (!state.completed && quest.period == QuestPeriod.DAILY && board.replacementsLeft == 0) {
                    line(tr("daily-dialog.replace-disabled-tooltip", player))
                }
                if (state.completed) {
                    val result = when (state.rewardState) {
                        DailyRewardState.GRANTED -> "daily.completed"
                        DailyRewardState.RECOVERY -> "daily.recovery"
                        else -> "daily.pending"
                    }
                    locale().renderLines(result, player, values)
                        .filter { PlainTextComponentSerializer.plainText().serialize(it).isNotBlank() }
                        .forEach { line(TooltipLayout.adaptNativeColors(it)) }
                }
            },
        )
        val buttons = buildList {
            if (!state.completed) travelLocations(view.objective).forEach { location ->
                add(button("travel_$location", "daily.travel.$location.name", player, "daily.travel.$location.tooltip") {
                    if (!travel(player, view.objective, location)) player.sendMessage(locale().chat("daily-dialog.travel-failed", player))
                }.copy(closeDialogBeforeAction = true))
            }
            if (!state.completed && DailyQuestHints.category(view.objective) == "dungeon") {
                val direct = view.objective.startsWith("dungeon.complete:")
                add(button(
                    "dungeon_travel",
                    if (direct) "daily-dialog.dungeon-travel-direct" else "daily-dialog.dungeon-travel",
                    player,
                    if (direct) "daily-dialog.dungeon-travel-direct-tooltip" else "daily-dialog.dungeon-travel-tooltip",
                ) {
                    if (!openDungeon(player, view.objective)) player.sendMessage(locale().chat("daily-dialog.dungeon-travel-failed", player))
                }.copy(closeDialogBeforeAction = true))
            }
            if (!state.completed && trackingEnabled()) {
                val tracked = selected(player.uniqueId, board) == quest.id
                add(button(
                    "track",
                    tr(if (tracked) "dialogs.atlas.tracked" else "dialogs.atlas.track", player),
                    tr("daily-dialog.track-tooltip", player),
                ) { toggleTracking(player, board, quest) })
            }
            if (!state.completed && quest.period == QuestPeriod.DAILY) {
                if (board.replacementsLeft > 0) {
                    add(button("replace", tr("dialogs.atlas.replace", player, values), tr("daily-dialog.replace-tooltip", player)) {
                        replaceQuest(player, board, quest.id)
                    })
                }
            }
        }
        present(
            player,
            PaperDialogScreen(
                id = DETAIL_ID,
                title = tr("daily-dialog.detail-title", player, mapOf("quest-name" to questName)),
                body = detail,
                buttons = buttons.map { action ->
                    when (action.id.value) {
                        "track" -> RankAtlas.control(action, RankAtlas.Control.GREEN, RankAtlas.Icon.COMPASS, RankAtlas.HALF)
                        "replace" -> RankAtlas.control(action, RankAtlas.Control.WOOD, RankAtlas.Icon.HOURGLASS, RankAtlas.HALF)
                        else -> RankAtlas.control(action, RankAtlas.Control.BLUE, RankAtlas.Icon.MAP, RankAtlas.HALF)
                    }
                },
                exitButton = footer(player),
                columns = 2,
            ),
            reopen = { loadBoard(player, quest.period, DETAIL_ID, quest.id) },
            shortTitle = shortQuestName(player, state),
        )
    }

    private fun questValues(player: Player, state: DailyQuestProgress, board: DailyQuestBoard): Map<String, Component> {
        val quest = state.quest
        val view = QuestTrackingView.of(state)
        val questName = questName(player, state)
        return mapOf(
            "quest-name" to questName,
            "value" to locale().text(state.value),
            "target" to locale().text(quest.target),
            "bar" to progressBar(state.value, quest.target),
            "step-name" to (view.stepTextId?.let { locale().render("daily.${it}.name", player) } ?: questName),
            "step-value" to locale().text(view.value),
            "step-target" to locale().text(view.target),
            "money" to locale().text(quest.payoutMoneyIncludingEarnedChallenge(state.challengeValue)),
            "tokens" to locale().text(quest.tokens),
            "item-amount" to locale().text(quest.itemAmount),
            "item" to (quest.itemPreset?.let { locale().render("gui.contracts.rewards.items.$it", player) } ?: locale().text("")),
            "key-amount" to locale().text(quest.crateKeyAmount),
            "key-name" to (quest.crateKey?.let { locale().render("daily.crate-keys.$it", player) } ?: locale().text("")),
            "challenge-value" to locale().text(state.challengeValue),
            "extra-money" to locale().text((quest.money * quest.challengePercent + 99) / 100),
            "replacements" to locale().text(board.replacementsLeft),
        )
    }

    private fun completedGoals(player: Player, values: Map<String, Component>) =
        tr("dialogs.atlas.goals-completed", player) to tr("dialogs.atlas.progress", player, values)

    private fun questTooltip(
        player: Player, state: DailyQuestProgress, board: DailyQuestBoard, shownAt: Instant, values: Map<String, Component>,
    ): Component {
        val text = locale()
        val quest = state.quest
        val plan = quest.plan
        val unavailable = quest.id in board.unavailableQuestIds
        // At the minimum GUI size a native tooltip wraps at 160px. Keep the full plan and delivery rules in detail.
        val rows = buildList {
            add(displayQuestName(player, state))
            add(text.render("daily.period.remaining", player, mapOf(
                "remaining" to text.renderQuestTimeRemaining(board.expiresAt(quest), player, shownAt),
            )))
            if (quest.period == QuestPeriod.WEEKLY || state.completed) add(text.renderQuestPeriodHint(board, state, player))
            when {
                unavailable -> addAll(text.renderLines("daily.hints.unavailable", player, values))
                plan?.mode == QuestMode.ANY || plan?.mode == QuestMode.DISTINCT ->
                    addAll(planLines(player, state, values, showHeading = true, showSteps = false))
                state.completed -> Unit
                plan != null -> add(tr("dialogs.atlas.step-tip", player, values))
                quest.challengePercent > 0 -> {
                    add(tr("dialogs.atlas.flawless", player, values))
                    add(tr("dialogs.atlas.bonus", player, values))
                }
                else -> {
                    val lore = text.renderLines("daily.${quest.textId}.lore", player, values)
                        .firstOrNull { PlainTextComponentSerializer.plainText().serialize(it).isNotBlank() }
                    val category = DailyQuestHints.category(quest.objective)
                    val hint = if (lore != null && (DialogTextLayout.naturalWidth(lore) ?: Int.MAX_VALUE) <= 265) lore
                        else category?.let { tr("daily.next.$it", player) }
                    if (hint != null) add(hint)
                }
            }
            if (plan == null) add(tr("daily-dialog.detail", player, values))
            else {
                val (label, count) = completedGoals(player, values)
                add(label.append(Component.space()).append(count))
            }
            val rewards = quest.rewardLore(text, player, values)
            if (rewards.isNotEmpty()) {
                if (quest.crateKey == null) addAll(rewards)
                else addAll(rewards - tr("daily.key-delivery", player))
            }
        }
        val simple = plan == null && !state.completed && !unavailable && quest.challengePercent == 0 &&
            quest.period == QuestPeriod.DAILY && quest.tokens == 0L && quest.itemPreset == null && quest.crateKey == null
        val tooltip = if (simple) TooltipLayout.dialog(rows.take(2) + Component.empty() + rows.drop(2))
            else TooltipLayout.adaptNativeColors(Component.join(JoinConfiguration.newlines(), rows))
        if (quest.money > 0 || quest.tokens == 0L) return tooltip
        // Token-only reward lore uses a pack glyph. Old packs need an explicit unit as well.
        val fallback = tooltip.replaceText {
            it.matchLiteral("\uE516").replacement(tr("dialogs.atlas.token-unit", player))
        }
        return RankAtlas.picture(fallback, tooltip)
    }

    private fun planLines(
        player: Player, state: DailyQuestProgress, values: Map<String, Component>, showHeading: Boolean, showSteps: Boolean = true,
    ): List<Component> {
        val plan = state.quest.plan ?: return emptyList()
        val text = locale()
        val optionalComplete = state.completed && plan.mode in setOf(QuestMode.ANY, QuestMode.DISTINCT)
        return buildList {
            if (showHeading) add(tr(if (plan.mode == QuestMode.DISTINCT) "daily-dialog.distinct" else "daily.mode.${plan.mode.name.lowercase()}", player,
                values + mapOf("required" to text.text(plan.requiredDistinct), "total" to text.text(plan.steps.size))))
            if (optionalComplete) add(tr("daily-dialog.choice-completed", player))
            if (!showSteps) return@buildList
            plan.steps.forEachIndexed { index, step ->
                val key = when {
                    state.stepValues[index] >= step.target -> "daily-dialog.step-done"
                    optionalComplete -> "daily-dialog.step-optional"
                    else -> "daily-dialog.step"
                }
                add(tr(key, player, values + mapOf(
                    "number" to text.text(index + 1),
                    "step-name" to text.render("daily.${step.textId}.name", player),
                    "step-value" to text.text(state.stepValues[index]),
                    "step-target" to text.text(step.target),
                )))
            }
        }
    }

    private fun toggleTracking(player: Player, board: DailyQuestBoard, quest: DailyQuest) {
        val expectedGeneration = generation()
        val token = showLoading(player, DETAIL_ID, expectedGeneration)
        track(player, board, quest.id).thenCompose { load(player.uniqueId) }.whenCompleteSync(tasks) { fresh, failure ->
            if (!current(player, token, expectedGeneration)) return@whenCompleteSync
            val state = fresh?.quests?.firstOrNull { it.quest.id == quest.id }
            if (failure != null || fresh == null || state == null) {
                showCatalog(player, fresh ?: board, quest.period, tr("daily-dialog.action-failed", player))
            } else showDetail(player, fresh, state)
        }
    }

    private fun replaceQuest(player: Player, board: DailyQuestBoard, questId: String) {
        val expectedGeneration = generation()
        val token = showLoading(player, DETAIL_ID, expectedGeneration)
        replace(player.uniqueId, board.day, questId).whenCompleteSync(tasks) { result, replaceFailure ->
            if (!current(player, token, expectedGeneration)) return@whenCompleteSync
            load(player.uniqueId).whenCompleteSync(tasks) { fresh, loadFailure ->
                if (!current(player, token, expectedGeneration)) return@whenCompleteSync
                val resultKey = if (replaceFailure == null && result != null) "daily-dialog.replace-result.${result.name.lowercase()}" else "daily-dialog.replace-result.error"
                val notice = tr(resultKey, player)
                if (loadFailure != null || fresh == null) {
                    showError(player, QuestPeriod.DAILY, CATALOG_ID)
                } else {
                    val state = fresh.quests.firstOrNull { it.quest.id == questId } ?: run {
                        val previousIds = board.quests.mapTo(hashSetOf()) { it.quest.id }
                        fresh.quests.firstOrNull { it.quest.period == QuestPeriod.DAILY && it.quest.id !in previousIds }
                    }
                    if (state != null) showDetail(player, fresh, state, notice)
                    else showCatalog(player, fresh, QuestPeriod.DAILY, notice)
                }
            }
        }
    }

    private fun showLoading(player: Player, targetId: String, expectedGeneration: Long): Long {
        val token = markNavigation(player, expectedGeneration)
        present(
            player,
            PaperDialogScreen(
                id = targetId,
                title = tr("daily-dialog.title", player),
                body = listOf(body("daily-dialog.loading", player)),
                buttons = emptyList(),
                exitButton = footer(player),
            ),
            reopen = null,
        )
        return token
    }

    private fun showError(player: Player, period: QuestPeriod, targetId: String) {
        present(
            player,
            PaperDialogScreen(
                id = targetId,
                title = tr("daily-dialog.error-title", player),
                body = listOf(body("daily-dialog.error", player)),
                buttons = listOf(RankAtlas.control(button("retry", "daily-dialog.retry", player) {
                    loadBoard(player, period, targetId)
                }, RankAtlas.Control.GREEN, RankAtlas.Icon.HOURGLASS)),
                exitButton = footer(player),
            ),
            reopen = { loadBoard(player, period, targetId) },
        )
    }

    private fun present(
        player: Player, screen: PaperDialogScreen, reopen: (() -> Unit)? = null, shortTitle: Component? = null,
    ) {
        val footer = screen.exitButton.takeUnless { screen.id == CATALOG_ID }?.copy(width = 200)
        val close = closeOnEscape(player) && footer?.closeDialogBeforeAction != false
        val prepared = RankAtlas.decorate(player, runtime, locale(), screen.copy(exitButton = footer), close, shortTitle)
        runtime.openInFlow(player, prepared, reopen, { markNavigation(player, generation()) }, close)
    }

    private fun footer(player: Player): PaperDialogButton = button(
        "daily_footer",
        "dialogs.common.back",
        player,
    ) {}.copy(width = 200)

    private fun body(key: String, player: Player, values: Map<String, Component> = emptyMap()): PaperDialogBody =
        RankAtlas.panel { line(tr(key, player, values)) }

    private fun button(id: String, key: String, player: Player, tooltipKey: String? = null, onClick: () -> Unit): PaperDialogButton =
        button(id, tr(key, player), tooltipKey?.let { tr(it, player) } ?: Component.empty(), onClick)

    private fun button(id: String, label: Component, tooltip: Component, onClick: () -> Unit): PaperDialogButton {
        val renderedGeneration = generation()
        return PaperDialogButton(
            id = PaperDialogActionId.of(id), label = label, tooltip = tooltip, width = BUTTON_WIDTH,
            onClick = onClick@{
                if (generation() != renderedGeneration) return@onClick
                markNavigation(it.player, generation())
                onClick()
            },
        )
    }

    private fun questName(player: Player, state: DailyQuestProgress): Component = Component.text(
        PlainTextComponentSerializer.plainText().serialize(tr("daily.${state.quest.textId}.name", player)),
    )

    private fun shortQuestName(player: Player, state: DailyQuestProgress, step: String? = null): Component {
        val short = tr("daily.${step ?: state.quest.textId}.short-name", player)
        return if (state.quest.tokens > 0) tr("daily.rare-name", player, mapOf("quest-name" to short)) else short
    }

    private fun displayQuestName(player: Player, state: DailyQuestProgress): Component {
        val name = questName(player, state)
        return if (state.quest.tokens > 0) tr("daily.rare-name", player, mapOf("quest-name" to name)) else name
    }

    private fun tr(key: String, player: Player, values: Map<String, Component> = emptyMap()): Component =
        locale().render(key, player, values)

    private fun clanSummary(player: Player): Component {
        val summary = clanSummaries[player.uniqueId]
        val board = summary?.board
        return tr(when {
            summary?.unavailable == true -> "clan-personal.chest-unavailable"
            board == null -> "clan-personal.chest-no-clan"
            else -> "clan-personal.chest-summary"
        }, player, if (board == null) emptyMap() else mapOf(
            "clan" to locale().text(board.clanName), "completed" to locale().text(board.completedCount),
            "total" to locale().text(board.quests.size),
        ))
    }

    private fun markNavigation(player: Player, expectedGeneration: Long): Long = serial.incrementAndGet().also {
        navigation[player.uniqueId] = Navigation(it, expectedGeneration)
    }

    private fun current(player: Player, token: Long, expectedGeneration: Long): Boolean =
        player.isOnline && generation() == expectedGeneration && navigation[player.uniqueId] == Navigation(token, expectedGeneration)

    private data class Navigation(val token: Long, val generation: Long)
    private data class ClanSummary(val board: ClanQuestBoard?, val unavailable: Boolean)

    private companion object {
        const val BUTTON_WIDTH = RankAtlas.WIDE
        const val CATALOG_ID = "ranks.daily"
        const val DETAIL_ID = "ranks.daily.detail"
    }
}
