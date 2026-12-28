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
    internal val load: (UUID) -> CompletableFuture<DailyQuestBoard>,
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
    private val clanId: (UUID) -> String? = { null },
) : Listener {
    private val serial = AtomicLong()
    private val navigation = ConcurrentHashMap<UUID, Navigation>()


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

    }

    private fun loadBoard(
        player: Player, period: QuestPeriod, targetId: String, detailId: String? = null,
    ) {
        val expectedGeneration = generation()
        val token = showLoading(player, targetId, expectedGeneration)
        val memberOf = clanId(player.uniqueId)
        val clan = if (memberOf == null || detailId != null) CompletableFuture.completedFuture<ClanQuestBoard?>(null)
        else runCatching { loadClanQuests(player.uniqueId) }.getOrElse { CompletableFuture.failedFuture(it) }
            .exceptionally { null }
        load(player.uniqueId).thenCombine(clan) { board, summary -> board to summary }.whenCompleteSync(tasks) { result, failure ->
            if (!current(player, token, expectedGeneration)) return@whenCompleteSync
            if (failure != null || result == null) {
                showError(player, period, targetId)
                return@whenCompleteSync
            }
            val (board, summary) = result
            val state = detailId?.let { id -> board.quests.firstOrNull { it.quest.id == id } }
            if (state != null) showDetail(player, board, state)
            else showCatalog(player, board, period, clan = summary?.takeIf {
                it.clanId == memberOf && it.clanId == clanId(player.uniqueId)
            })
        }
    }

    /** One native scrolling list per period. Keep board order and restore the period even if assignments change. */
    private fun showCatalog(
        player: Player, board: DailyQuestBoard, requested: QuestPeriod, notice: Component? = null,
        clan: ClanQuestBoard? = null,
    ) {
        val shownAt = now()
        val byPeriod = board.quests.groupBy { it.quest.period }
        val visible = byPeriod[requested] ?: byPeriod.values.firstOrNull().orEmpty()
        val period = visible.firstOrNull()?.quest?.period ?: requested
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
            addAll(rows(player, board, visible, shownAt) { showDetail(player, board, it) })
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
            if (clan != null) {
                val summary = tr("clan-personal.chest-summary", player, mapOf(
                    "clan" to locale().text(clan.clanName), "completed" to locale().text(clan.completedCount),
                    "total" to locale().text(clan.quests.size),
                ))
                val tip = TooltipLayout.dialog(listOf(
                    tr("daily-dialog.clan-label", player), summary, Component.empty(), tr("clan-personal.tooltip", player),
                ))
                add(RankAtlas.control(
                    button("clan", tr("dialogs.atlas.clan", player), tip) {
                        if (clanId(player.uniqueId) == clan.clanId) openClanQuests(player)
                        else loadBoard(player, period, CATALOG_ID)
                    },
                    RankAtlas.Control.GREEN, RankAtlas.Icon.DUEL,
                ))
            }
        }
        present(player, PaperDialogScreen(
            id = CATALOG_ID, title = title, body = sections, buttons = buttons, exitButton = footer(player), columns = 1,
        ), reopen = { loadBoard(player, period, CATALOG_ID) })
    }

    internal enum class Rows { CATALOG, GRID, BEFORE_SECTION }

    /** Both the compact journal and the full-width period lists read the same issued assignment. */
    internal fun rows(
        player: Player, board: DailyQuestBoard, quests: List<DailyQuestProgress>, shownAt: Instant,
        layout: Rows = Rows.CATALOG, onOpen: (DailyQuestProgress) -> Unit,
    ): List<PaperDialogButton> {
        val trackedId = selected(player.uniqueId, board)
        val compact = layout != Rows.CATALOG
        return quests.flatMapIndexed { index, state ->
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
            val name = shortQuestName(player, state, step, compact)
            val caption = tr("dialogs.atlas.goal-${style.name.lowercase()}", player, mapOf("goal" to name))
            val progress = tr("dialogs.atlas.progress", player, mapOf(
                "value" to locale().text(if (step == null) state.value else view.value),
                "target" to locale().text(if (step == null) quest.target else view.target),
            ))
            val values = questValues(player, state, board)
            val tip = questTooltip(player, state, board, shownAt, values, compact)
            val action = button("goal_${quest.id}", caption, tip) { onOpen(state) }
            val icon = questIcon(view.objective)
            if (layout == Rows.BEFORE_SECTION && index == quests.lastIndex && index % 2 == 0) {
                return@flatMapIndexed QuestJournalLayout.single(action, icon, "single_${quest.period.name.lowercase()}", progress)
            }
            if (compact) return@flatMapIndexed listOf(QuestCompactCard.render(action, icon, progress, style))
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
            listOf(RankAtlas.questRow(action, icon, progress, payout, fallback, quest.itemAmount, quest.crateKeyAmount))
        }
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

    internal fun showDetail(player: Player, board: DailyQuestBoard, state: DailyQuestProgress, notice: Component? = null) {
        val shownAt = now()
        val quest = state.quest
        val view = QuestTrackingView.of(state)
        val questName = displayQuestName(player, state)
        val values = questValues(player, state, board)
        val canTrack = !state.completed && trackingEnabled()
        val outOfReplacements = !state.completed && quest.period == QuestPeriod.DAILY && board.replacementsLeft == 0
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
            if (canTrack) {
                val tracked = selected(player.uniqueId, board) == quest.id
                add(button(
                    "track",
                    tr(if (tracked) "dialogs.atlas.tracked" else "dialogs.atlas.track", player),
                    TooltipLayout.dialog(buildList {
                        add(tr("daily-dialog.track-tooltip", player))
                        if (outOfReplacements) add(tr("daily-dialog.replace-disabled-tooltip", player))
                    }),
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
        val header = RankAtlas.header(
            if (quest.plan != null) completedGoals(player, values)
            else tr("dialog-table.progress", player) to values.getValue("bar"),
            tr(if (state.completed) "dialogs.atlas.next-set" else "dialogs.atlas.time-left", player) to
                locale().renderQuestTimeRemaining(board.expiresAt(quest), player, shownAt),
        )
        val hasReward = quest.money > 0 || quest.tokens > 0 || quest.itemPreset != null || quest.crateKey != null
        // Four destinations plus tracking occupy three native rows. Share the frame in that case.
        val separateReward = buttons.size <= 4 && (hasReward || state.completed)
        val detail = buildList {
            add(header)
            add(RankAtlas.panel(wide = true) {
                notice?.let { line(it, TextAlignment.LEFT) }
                objectiveRows(player, state, view, values)
                val reason = diagnose(player.uniqueId, state)
                if (reason != null) {
                    line(tr("daily-dialog.diagnostic", player, mapOf("reason" to tr("daily.reason.$reason", player))), TextAlignment.LEFT)
                } else if (!state.completed && quest.id in board.unavailableQuestIds) {
                    line(tr("dialogs.atlas.objective-unavailable", player), TextAlignment.LEFT)
                }
                if (!canTrack && outOfReplacements) line(tr("daily-dialog.replace-disabled-tooltip", player), TextAlignment.LEFT)
                if (!separateReward) rewards(player, state, values)
            })
            if (separateReward) add(RankAtlas.panel(wide = true) { rewards(player, state, values) })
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

    private fun RankAtlas.Panel.objectiveRows(
        player: Player, state: DailyQuestProgress, view: QuestTrackingView, values: Map<String, Component>,
    ) {
        val quest = state.quest
        val plan = quest.plan
        if (plan == null) {
            val instructions = instructions(player, quest.textId, values)
            objective(instructions.first(), state.completed, tr("dialogs.atlas.progress", player, values))
            instructions.drop(1).forEach { line(it, TextAlignment.LEFT) }
            return
        }
        val chain = plan.mode == QuestMode.CHAIN
        val choice = plan.mode == QuestMode.ANY || plan.mode == QuestMode.DISTINCT
        val group = when (quest.textId) {
            "weekly_harvest", "harvest_basket" -> "crops"
            "weekly_angler", "angler_collection" -> "catch"
            "artisan_collection" -> "crafts"
            else -> null
        }
        plan.steps.forEachIndexed { index, step ->
            val value = state.stepValues[index]
            val done = value >= step.target
            val optional = choice && state.completed && !done
            val label = if (group != null && step.textId in GROUP_LABELS) "dialogs.atlas.material.${step.textId}"
                else stepLabel(step.textId)
            val count = if (optional) tr("dialogs.atlas.optional", player)
                else tr("dialogs.atlas.progress", player, mapOf("value" to locale().text(value), "target" to locale().text(step.target)))
            val current = chain && index == view.stepIndex
            objective(tr(label, player), done, count, current, optional || (chain && !done && !current))
        }
        if (choice) line(choiceHint(player, state), TextAlignment.LEFT)
        val hints = when {
            chain && view.stepTextId != null -> instructions(player, view.stepTextId, values + mapOf(
                "target" to locale().text(view.target), "value" to locale().text(view.value),
            )).drop(1)
            chain || quest.textId == "weekly_town" -> emptyList()
            group != null -> listOf(tr("dialogs.atlas.guide.$group", player))
            quest.textId in PLAN_GUIDES -> listOf(tr("dialogs.atlas.guide.${quest.textId}", player))
            else -> locale().renderLines("daily.${quest.textId}.description", player, values)
        }
        hints.forEach { line(it, TextAlignment.LEFT) }
    }

    private fun RankAtlas.Panel.objective(
        label: Component, done: Boolean, count: Component, current: Boolean = false, muted: Boolean = false,
    ) {
        val mark = when {
            done -> Component.text("✔ ", TextColor.color(0x9bd48d))
            current -> Component.text("→ ", TextColor.color(0xffdd8a))
            muted -> Component.text("· ", TextColor.color(0x92bed8))
            else -> Component.text("○ ", TextColor.color(0x86dcf1))
        }
        val color = when {
            done || current || muted -> mark.color()
            else -> TextColor.color(0xf4eee0)
        }
        val goal = mark.append(Component.text(PlainTextComponentSerializer.plainText().serialize(label), color))
        fact(goal to if (muted) Component.text(PlainTextComponentSerializer.plainText().serialize(count), color) else count)
    }

    private fun stepLabel(id: String) = if (id in STEP_LABELS) "dialogs.atlas.action.$id" else "daily.$id.name"

    /** The first line names the unit being counted. Preserve operator descriptions for unknown and old snapshots. */
    private fun instructions(player: Player, textId: String, values: Map<String, Component>): List<Component> {
        val topic = when (textId) {
            "harvest_wheat", "harvest_carrots", "harvest_potatoes", "harvest_beetroots" -> "crop"
            "fish_cod", "fish_salmon", "fish_pufferfish", "fish_tropical_fish" -> "species"
            "breed_cow", "breed_sheep", "breed_pig", "breed_chicken", "breed_rabbit", "breed_horse",
            "breed_wolf", "breed_cat" -> "breed"
            "smelt_iron_ingot", "smelt_gold_ingot", "smelt_copper_ingot", "smelt_glass", "smelt_stone",
            "smelt_charcoal", "smelt_baked_potato", "smelt_cooked_beef" -> "smelt"
            "craft_bread", "craft_torch", "craft_chest", "craft_barrel", "craft_ladder", "craft_oak_fence",
            "craft_stone_bricks", "craft_paper" -> "craft"
            "build_glass", "build_stone_bricks", "build_bricks", "build_oak_planks" -> "build"
            "long_walk" -> "travel"
            "farm_job", "lumber_job", "mine_job" -> "job"
            "town_coal", "town_iron" -> "forge"
            in SIMPLE_GUIDES -> textId
            else -> return listOf(tr("daily.$textId.name", player)) +
                locale().renderLines("daily.$textId.description", player, values)
        }
        return locale().renderLines("dialogs.atlas.instructions.$topic", player, values)
            .ifEmpty { listOf(tr("daily.$textId.name", player)) }
    }

    private fun RankAtlas.Panel.rewards(player: Player, state: DailyQuestProgress, values: Map<String, Component>) {
        val quest = state.quest
        if (quest.money > 0) fact(tr("dialogs.atlas.reward", player) to tr("dialog-table.coin-value", player, values))
        if (quest.tokens > 0) fact(tr("dialog-table.tokens", player) to tr("dialog-table.token-value", player, values))
        if (quest.itemPreset != null) fact(tr("dialog-table.item", player) to tr("dialog-table.item-value", player, values))
        if (quest.crateKey != null) {
            fact(tr("dialog-table.crate-key", player) to tr("dialog-table.crate-key-value", player, values))
            line(tr("dialogs.atlas.key-spawn", player), TextAlignment.LEFT)
        }
        if (quest.challengePercent > 0) {
            val bonus = when {
                quest.payoutMoneyIncludingEarnedChallenge(state.challengeValue) > quest.money -> "bonus-included"
                state.completed -> "bonus-missed"
                else -> "bonus"
            }
            fact(tr("dialogs.atlas.flawless", player, values) to tr("dialogs.atlas.$bonus", player, values))
        }
        if (state.completed) {
            val result = when (state.rewardState) {
                DailyRewardState.GRANTED -> "daily.completed"
                DailyRewardState.RECOVERY -> "daily.recovery"
                else -> "daily.pending"
            }
            locale().renderLines(result, player, values)
                .filter { PlainTextComponentSerializer.plainText().serialize(it).isNotBlank() }
                .forEach { line(TooltipLayout.adaptNativeColors(it), TextAlignment.LEFT) }
        }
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
        compact: Boolean,
    ): Component {
        val text = locale()
        val quest = state.quest
        val plan = quest.plan
        val unavailable = quest.id in board.unavailableQuestIds
        // At the minimum GUI size a native tooltip wraps at 160px. Keep the full plan and delivery rules in detail.
        val rows = buildList {
            val name = displayQuestName(player, state)
            // A new period can start in the second column, beside the previous period's last goal.
            add(if (compact) tr("daily.period.${quest.period.name.lowercase()}.name", player, mapOf("quest-name" to name)) else name)
            if (compact) {
                when {
                    quest.money > 0 && quest.tokens > 0 -> add(tr("daily.notification.reward-rare", player, values))
                    quest.money > 0 -> add(tr("daily.notification.reward", player, values))
                    quest.tokens > 0 -> add(tr("daily.notification.reward-tokens", player, values))
                }
                if (quest.itemPreset != null) add(tr("daily.notification.item", player, values))
                if (quest.crateKey != null) add(tr("daily.notification.key", player, values))
            }
            add(text.render("daily.period.remaining", player, mapOf(
                "remaining" to text.renderQuestTimeRemaining(board.expiresAt(quest), player, shownAt),
            )))
            if (compact) add(Component.empty())
            if (quest.period == QuestPeriod.WEEKLY || state.completed) add(text.renderQuestPeriodHint(board, state, player))
            when {
                unavailable -> addAll(text.renderLines("daily.hints.unavailable", player, values))
                plan?.mode == QuestMode.ANY || plan?.mode == QuestMode.DISTINCT -> {
                    add(choiceHint(player, state))
                    if (state.completed) add(tr("daily-dialog.choice-completed", player))
                }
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
            if (!compact) {
                val rewards = quest.rewardLore(text, player, values)
                if (quest.crateKey == null) addAll(rewards)
                else addAll(rewards - tr("daily.key-delivery", player))
            }
        }
        val simple = plan == null && !state.completed && !unavailable && quest.challengePercent == 0 &&
            quest.period == QuestPeriod.DAILY && quest.tokens == 0L && quest.itemPreset == null && quest.crateKey == null
        val tooltip = when {
            compact -> TooltipLayout.dialog(rows)
            simple -> TooltipLayout.dialog(rows.take(2) + Component.empty() + rows.drop(2))
            else -> TooltipLayout.adaptNativeColors(Component.join(JoinConfiguration.newlines(), rows))
        }
        if (quest.money > 0 || quest.tokens == 0L) return tooltip
        // Token-only reward lore uses a pack glyph. Old packs need an explicit unit as well.
        val fallback = tooltip.replaceText {
            it.matchLiteral("\uE516").replacement(tr("dialogs.atlas.token-unit", player))
        }
        return RankAtlas.picture(fallback, tooltip)
    }

    private fun choiceHint(player: Player, state: DailyQuestProgress): Component {
        val plan = requireNotNull(state.quest.plan)
        return if (plan.mode == QuestMode.DISTINCT) tr("daily-dialog.distinct", player, mapOf(
            "required" to locale().text(plan.requiredDistinct), "total" to locale().text(plan.steps.size),
        )) else tr("dialogs.atlas.choose-one", player)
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

    private fun shortQuestName(
        player: Player, state: DailyQuestProgress, step: String? = null, compact: Boolean = false,
    ): Component {
        val key = if (compact) "grid-name" else "short-name"
        val short = tr("daily.${step ?: state.quest.textId}.$key", player)
        return if (state.quest.tokens > 0) tr("daily.rare-name", player, mapOf("quest-name" to short)) else short
    }

    private fun displayQuestName(player: Player, state: DailyQuestProgress): Component {
        val name = questName(player, state)
        return if (state.quest.tokens > 0) tr("daily.rare-name", player, mapOf("quest-name" to name)) else name
    }

    private fun tr(key: String, player: Player, values: Map<String, Component> = emptyMap()): Component =
        locale().render(key, player, values)

    private fun markNavigation(player: Player, expectedGeneration: Long): Long = serial.incrementAndGet().also {
        navigation[player.uniqueId] = Navigation(it, expectedGeneration)
    }

    private fun current(player: Player, token: Long, expectedGeneration: Long): Boolean =
        player.isOnline && generation() == expectedGeneration && navigation[player.uniqueId] == Navigation(token, expectedGeneration)

    private data class Navigation(val token: Long, val generation: Long)


    private companion object {
        val SIMPLE_GUIDES = setOf(
            "harvest", "fish", "breed", "craft", "smelt", "enchant", "smith", "travel", "advancement",
            "dungeon", "dungeon_mines", "dungeon_challenge", "build", "decorate", "builder_use", "builder_blocks",
            "trade", "contract_items", "contract_deliveries", "community", "play_active", "sidejob_order",
            "furniture_craft", "casino_play", "mount_ride", "vote", "discord_link", "telegram_link",
        )
        val GROUP_LABELS = setOf(
            "harvest_wheat", "harvest_carrots", "harvest_potatoes", "harvest_beetroots",
            "fish_cod", "fish_salmon", "fish_pufferfish", "fish_tropical_fish",
            "craft_bread", "craft_torch", "craft_chest", "craft_paper",
        )
        val STEP_LABELS = setOf(
            "travel", "play_active", "dungeon", "sidejob_order", "farm_job", "smelt_iron_ingot", "smelt_baked_potato",
            "enchant", "breed", "build", "decorate", "craft_stone_bricks", "build_stone_bricks", "fish",
            "craft_bread", "craft_torch", "harvest_wheat",
        )
        val PLAN_GUIDES = setOf(
            "work_choice", "team_shift", "builder_choice", "homestead", "weekly_workshop", "weekly_builder",
            "weekly_expedition", "weekly_ranch", "weekly_trail",
        )

        const val BUTTON_WIDTH = RankAtlas.WIDE
        const val CATALOG_ID = "ranks.daily"
        const val DETAIL_ID = "ranks.daily.detail"
    }
}
