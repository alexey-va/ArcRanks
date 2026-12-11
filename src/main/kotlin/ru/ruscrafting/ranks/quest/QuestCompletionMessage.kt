package ru.ruscrafting.ranks.quest

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import ru.ruscrafting.ranks.contract.ContractRewardComponent
import ru.ruscrafting.ranks.reward.RankReward
import ru.ruscrafting.ranks.text.RankLocale

/** Reward lines shared by inventory cards and native quest tooltips. */
internal fun DailyQuest.rewardLore(locale: RankLocale, player: Player, values: Map<String, Component>): List<Component> = buildList {
    when {
        money > 0 && tokens > 0 -> addAll(locale.renderLines("daily.rare-reward", player, values))
        money > 0 -> addAll(locale.renderLines("daily.money-reward", player, values))
        tokens > 0 -> add(locale.render("daily.notification.reward-tokens", player, values))
    }
    if (itemPreset != null) addAll(locale.renderLines("daily.item-reward", player, values))
    if (crateKey != null) {
        add(locale.render("daily.key-reward", player, values))
        add(locale.render("daily.key-delivery", player))
    }
}

/** One chat packet; the rank chevron accompanies the completed quest and its actual reward. */
object QuestCompletionMessage {
    fun render(locale: RankLocale, audience: CommandSender?, reward: RankReward): Component {
        val summary = reward.questSummary
        val money = reward.components.filterIsInstance<ContractRewardComponent.Money>().sumOf { it.amount }
        val tokens = reward.components.filterIsInstance<ContractRewardComponent.Tokens>().sumOf { it.amount }
        val values = mutableMapOf("money" to locale.text(money), "tokens" to locale.text(tokens))
        summary?.let { values["quest-name"] = locale.render("daily.${it.textId}.name", audience) }
        if (reward.components.isEmpty()) {
            val heading = locale.render("chat.quest-completed", audience)
            if (audience is Player) return locale.notice(audience, values["quest-name"] ?: Component.empty(), heading)
            val title = if (summary == null) heading else locale.render("daily.notification.title", audience, values)
            return Component.text("\n  ").append(title).append(Component.newline())
        }
        var hasReward = money > 0 || tokens > 0
        var payout = locale.render("daily.notification.${when {
            tokens > 0 && money == 0L -> "reward-tokens"
            tokens > 0 -> "reward-rare"
            money > 0 -> "reward"
            else -> "reward-label"
        }}", audience, values)
        fun appendReward(component: Component) {
            if (hasReward) payout = payout.append(Component.text(" · ", TextColor.color(0x92bed8)))
            payout = payout.append(component)
            hasReward = true
        }
        reward.components.filterIsInstance<ContractRewardComponent.Item>().forEach { item ->
            appendReward(locale.render("daily.notification.item", audience, mapOf(
                "item-amount" to locale.text(item.amount),
                "item" to locale.render("gui.contracts.rewards.items.${item.preset}", audience),
            )))
        }
        reward.components.filterIsInstance<ContractRewardComponent.CrateKey>().forEach { key ->
            appendReward(locale.render("daily.notification.key", audience, mapOf(
                "key-amount" to locale.text(key.amount),
                "key-name" to locale.render("daily.crate-keys.${key.keyId}", audience),
            )))
        }
        if (audience is Player) {
            val body = if (summary == null) payout else
                locale.render("daily.${summary.textId}.name", audience).append(Component.newline()).append(payout)
            return locale.notice(audience, body, locale.render("chat.quest-completed", audience))
        }
        return Component.newline()
            .append(Component.text("  "))
            .append(locale.render("daily.notification.${if (summary == null) "legacy-title" else "title"}", audience, values))
            .append(Component.newline()).append(Component.text("  ")).append(payout)
            .append(Component.newline())
    }
}
