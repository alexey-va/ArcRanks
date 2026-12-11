package ru.ruscrafting.ranks.quest

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import ru.arc.paper.menu.DialogTextLayout
import ru.ruscrafting.ranks.text.RankLocale

enum class QuestDisplayMode { SCOREBOARD, ACTIONBAR, OFF;
    fun next(): QuestDisplayMode = entries[(ordinal + 1) % entries.size]
    companion object {
        fun fromStored(value: String?): QuestDisplayMode = entries.firstOrNull { it.name == value } ?: SCOREBOARD
    }
}

/** Immutable strings only: PlaceholderAPI/TAB may read these from another thread. */
data class QuestHudSnapshot(
    val lines: List<String>,
    val context: String,
    val compact: String,
    val day: java.time.LocalDate,
    val active: Boolean = true,
    val boardHeader: String = "",
    val boardLines: List<String> = emptyList(),
    val boardRewards: List<String> = emptyList(),
    val reward: String = "",
    val rewardSummary: String = "",
) {
    fun placeholder(key: String): String? = when (key) {
        "quest_active" -> active.toString()
        "quest_context" -> context
        "quest_compact" -> compact
        "quest_reward" -> reward
        "quest_reward_summary" -> rewardSummary
        "quest_board_reward_1", "quest_board_reward_2", "quest_board_reward_3" -> boardRewards.getOrElse(key.last().digitToInt() - 1) { "" }
        "quest_line_1", "quest_line_2", "quest_line_3", "quest_line_4" -> lines.getOrElse(key.last().digitToInt() - 1) { "" }
        "quest_board_header" -> boardHeader
        "quest_board_1", "quest_board_2", "quest_board_3" -> boardLines.getOrElse(key.last().digitToInt() - 1) { "" }
        else -> null
    }

    companion object {
        fun emptyPlaceholder(key: String): String? = when (key) {
            "quest_active" -> "false"
            "quest_context" -> "none"
            "quest_compact", "quest_line_1", "quest_line_2", "quest_line_3", "quest_line_4", "quest_board_header",
            "quest_board_1", "quest_board_2", "quest_board_3", "quest_reward",
            "quest_reward_summary",
            "quest_board_reward_1", "quest_board_reward_2", "quest_board_reward_3" -> ""
            else -> null
        }

        fun render(state: DailyQuestProgress, player: Player, text: RankLocale, day: java.time.LocalDate): QuestHudSnapshot =
            render(DailyQuestBoard(day, listOf(state)), state.quest.id, player, text)

        fun render(board: DailyQuestBoard, pinnedQuestId: String?, player: Player, text: RankLocale): QuestHudSnapshot {
            val current = board.quests.distinctBy { it.quest.id }
            val ordered = current.asSequence()
                .filterNot { it.completed }
                .toList()
                .sortedWith(compareByDescending<DailyQuestProgress> { it.quest.id == pinnedQuestId }
                    .thenByDescending { it.quest.tokens > 0 })
            val pinned = pinnedQuestId?.let { id -> ordered.firstOrNull { it.quest.id == id } }
            val featured = pinned ?: ordered.firstOrNull { it.quest.tokens > 0 }
            val legacy = featured?.let { renderLegacy(it, player, text, board.day) }
                ?: QuestHudSnapshot(emptyList(), "none", "", board.day, active = false)
            val serializer = LegacyComponentSerializer.legacySection()
            val header = current.firstOrNull()?.let { serializer.serialize(text.render("daily.hud.board-section", player)) } ?: ""
            val rows = java.util.Collections.unmodifiableList(ordered.take(3).map { renderBoardRow(it, player, text) })
            val granted = current.filter { it.rewardState == DailyRewardState.GRANTED }
            val earnedMoney = granted.sumOf { it.quest.payoutMoneyIncludingEarnedChallenge(it.challengeValue) }
            val totalMoney = current.sumOf { it.quest.payoutMoneyIncludingEarnedChallenge(it.challengeValue) }
            val earnedTokens = granted.sumOf { it.quest.tokens }
            val totalTokens = current.sumOf { it.quest.tokens }
            val showMoney = earnedMoney != 0L || totalMoney != 0L
            val showTokens = earnedTokens != 0L || totalTokens != 0L
            val summaryKey = when {
                showMoney && showTokens -> "daily.hud.reward-summary"
                showMoney -> "daily.hud.reward-summary-money"
                showTokens -> "daily.hud.reward-summary-tokens"
                else -> null
            }
            val rewardSummary = if (summaryKey == null) "" else serializer.serialize(text.render(
                summaryKey,
                player,
                mapOf(
                    "earned-money" to text.text(earnedMoney),
                    "total-money" to text.text(totalMoney),
                    "earned-tokens" to text.text(earnedTokens),
                    "total-tokens" to text.text(totalTokens),
                ),
            ))
            return legacy.copy(
                active = featured != null,
                boardHeader = header,
                boardLines = rows,
                boardRewards = java.util.Collections.unmodifiableList(ordered.take(3).map { renderReward(it, player, text) }),
                reward = featured?.let { renderReward(it, player, text) } ?: "",
                rewardSummary = rewardSummary,
            )
        }

        private fun renderLegacy(state: DailyQuestProgress, player: Player, text: RankLocale, day: java.time.LocalDate): QuestHudSnapshot {
            val view = QuestTrackingView.of(state)
            val serializer = LegacyComponentSerializer.legacySection()
            val values = values(state, view, player, text)
            val category = DailyQuestHints.category(view.objective) ?: "active"
            fun render(key: String) = serializer.serialize(text.render(key, player, values))
            val context = when (category) { "farm-job", "lumber-job", "mine-job" -> "farm"; "dungeon" -> "dungeon"; else -> "normal" }
            val goal = PlainTextComponentSerializer.plainText().serialize(values.getValue("step-name"))
            val parts = questGoalParts(goal, "${view.value}/${view.target}")
            fun goalLine(key: String, part: String) = serializer.serialize(text.render(
                key,
                player,
                values + ("goal" to text.text(part)),
            ))
            val lines = if (parts.size == 1) listOf(
                render("daily.hud.section"),
                goalLine("daily.hud.goal", parts.single()),
                render("daily.hud.info"),
                "",
            ) else listOf(
                render("daily.hud.section"),
                goalLine("daily.hud.goal-part", parts.first()),
                goalLine("daily.hud.goal", parts.last()),
                render("daily.hud.info"),
            )
            return QuestHudSnapshot(lines, context, render(if (state.quest.tokens > 0) "daily.hud.compact-rare" else "daily.hud.compact"), day)
        }

        private fun renderBoardRow(state: DailyQuestProgress, player: Player, text: RankLocale): String {
            val view = QuestTrackingView.of(state)
            val serializer = LegacyComponentSerializer.legacySection()
            val values = values(state, view, player, text)
            val key = (if (view.stepTextId == null) "daily.hud.board-goal" else "daily.hud.board-step") +
                (if (state.quest.tokens > 0) "-rare" else "")
            return serializer.serialize(text.render(key, player, values))
        }

        private fun renderReward(state: DailyQuestProgress, player: Player, text: RankLocale): String {
            val serializer = LegacyComponentSerializer.legacySection()
            val money = state.quest.payoutMoneyIncludingEarnedChallenge(state.challengeValue)
            val tokens = state.quest.tokens
            var reward = when {
                money > 0 && tokens > 0 -> text.render("daily.hud.reward-rare", player, mapOf(
                    "money" to text.text(money), "tokens" to text.text(tokens),
                ))
                money > 0 -> text.render("daily.hud.reward", player, mapOf("money" to text.text(money)))
                tokens > 0 -> text.render("daily.hud.reward-tokens", player, mapOf("tokens" to text.text(tokens)))
                else -> Component.empty()
            }
            val item = state.quest.itemPreset?.let { preset -> text.render("daily.hud.reward-item", player, mapOf(
                "item-amount" to text.text(state.quest.itemAmount),
                "item" to text.render("gui.contracts.rewards.items.$preset", player),
            )) }
            if (item != null) reward = reward.append(item)
            state.quest.crateKey?.let { key ->
                if (state.quest.money > 0 || state.quest.tokens > 0 || item != null) {
                    reward = reward.append(Component.text(" · ", TextColor.color(0xc4abff)))
                }
                reward = reward.append(text.render("daily.hud.reward-key", player, mapOf(
                    "key-amount" to text.text(state.quest.crateKeyAmount),
                    "key-name" to text.render("daily.crate-keys.$key", player),
                )))
            }
            return serializer.serialize(reward)
        }

        private fun values(state: DailyQuestProgress, view: QuestTrackingView, player: Player, text: RankLocale): Map<String, net.kyori.adventure.text.Component> = mapOf(
            "quest-name" to hudName(view.textId, view, player, text),
            "step-name" to hudName(view.stepTextId ?: view.textId, view, player, text),
            "value" to text.text(view.value), "target" to text.text(view.target),
            "stage" to text.text(view.stepIndex?.plus(1) ?: 1),
            "stages" to text.text(state.quest.plan?.steps?.size ?: 1),
        )

        private fun hudName(id: String, view: QuestTrackingView, player: Player, text: RankLocale): net.kyori.adventure.text.Component {
            val name = PlainTextComponentSerializer.plainText().serialize(text.render("daily.$id.short-name", player))
            return text.text(questHudLabel(name, "${view.value}/${view.target}"))
        }
    }
}

/** Keep counters and frozen rewards intact; shorten only the objective on a crowded bar. */
internal fun questBossBarTitle(state: DailyQuestProgress, view: QuestTrackingView, player: Player, text: RankLocale): Component {
    fun reward(kind: String, amount: Long) = text.render("daily.tracking.bossbar-$kind", player,
        mapOf("amount" to text.text(amount)))
    val parts = buildList {
        val money = state.quest.payoutMoneyIncludingEarnedChallenge(state.challengeValue)
        if (money > 0) add(reward("money", money))
        if (state.quest.tokens > 0) add(reward("tokens", state.quest.tokens))
        if (state.quest.itemPreset != null) add(reward("item", state.quest.itemAmount.toLong()))
        if (state.quest.crateKey != null) add(reward("key", state.quest.crateKeyAmount.toLong()))
    }
    val rewards = if (parts.isEmpty()) Component.empty() else text.render("daily.tracking.bossbar-rewards", player,
        mapOf("rewards" to parts.reduce { first, next -> first.append(Component.space()).append(next) }))
    val name = PlainTextComponentSerializer.plainText().serialize(
        text.render("daily.${view.stepTextId ?: view.textId}.short-name", player))
    val progress = "${view.value}/${view.target}"
    var budget = 27
    fun title() = text.render("daily.tracking.bossbar-quest", player, mapOf(
        "goal" to text.text(questHudLabel(name, progress, budget)),
        "value" to text.text(view.value), "target" to text.text(view.target), "reward" to rewards,
    ))
    var result = title()
    while (budget > progress.length + 2 && (DialogTextLayout.naturalWidth(result) ?: 0) > 280) {
        budget--
        result = title()
    }
    return result
}

/** Reserves space for the complete counter; custom long labels use a word-boundary fallback. */
internal fun questHudLabel(name: String, progress: String, maxCharacters: Int = 27): String {
    val normalized = name.trim().replace(Regex("\\s+"), " ")
    val budget = (maxCharacters - progress.length - 1).coerceAtLeast(1)
    if (normalized.length <= budget) return normalized
    if (budget == 1) return "…"
    val prefix = normalized.take(budget - 1)
    val boundary = prefix.lastIndexOf(' ').takeIf { it >= prefix.length / 2 }
    return (boundary?.let(prefix::take) ?: prefix).trimEnd() + "…"
}

/** Keeps the counter on the final scoreboard line and never truncates the localized goal. */
internal fun questGoalParts(goal: String, progress: String, maxCharacters: Int = 27): List<String> {
    val normalized = goal.trim().replace(Regex("\\s+"), " ")
    if ("$normalized $progress".length <= maxCharacters) return listOf(normalized)
    val words = normalized.split(' ')
    val split = (1 until words.size).minByOrNull { index ->
        val first = words.take(index).joinToString(" ")
        val second = words.drop(index).joinToString(" ")
        if (first.length > maxCharacters || "$second $progress".length > maxCharacters) Int.MAX_VALUE
        else kotlin.math.abs(first.length - "$second $progress".length)
    }
    if (split != null) {
        val first = words.take(split).joinToString(" ")
        val second = words.drop(split).joinToString(" ")
        if (first.length <= maxCharacters && "$second $progress".length <= maxCharacters) return listOf(first, second)
    }
    val boundary = normalized.lastIndexOf(' ', startIndex = maxCharacters.coerceAtMost(normalized.lastIndex))
        .takeIf { it > 0 } ?: maxCharacters.coerceAtMost(normalized.length)
    return listOf(normalized.take(boundary).trim(), normalized.drop(boundary).trim())
}
