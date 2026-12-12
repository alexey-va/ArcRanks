package ru.ruscrafting.ranks.gui

import net.kyori.adventure.text.Component
import org.bukkit.entity.Player
import ru.ruscrafting.ranks.config.PromotionMode
import ru.ruscrafting.ranks.domain.RankEligibility
import ru.ruscrafting.ranks.domain.RankEvaluation
import ru.ruscrafting.ranks.text.RankLocale
import ru.ruscrafting.ranks.promotion.PromotionPaymentStatus
import ru.ruscrafting.ranks.promotion.PromotionService
import ru.ruscrafting.ranks.service.RankPlayerService
import ru.ruscrafting.ranks.service.RankPlayerSnapshot
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture

internal data class RankPurchaseData(val snapshot: RankPlayerSnapshot, val balance: Double?, val status: PromotionPaymentStatus?)

internal fun PromotionService.loadPurchase(players: RankPlayerService, id: UUID): CompletableFuture<RankPurchaseData> {
    val wallet = balance(id).exceptionally { null }
    return players.load(id).thenCompose { snapshot ->
        val target = snapshot.evaluation?.nextRank
            ?: return@thenCompose CompletableFuture.completedFuture(RankPurchaseData(snapshot, null, null))
        paymentStatus(id, target.id).handle { status, failure -> status.takeIf { failure == null } }
            .thenCombine(wallet) { status, coins -> RankPurchaseData(snapshot, coins, status) }
    }
}

/** Shared quote and progress rows for the native dialog and inventory passport. */
internal class RankPurchaseView(
    private val locale: RankLocale,
    private val player: Player,
    private val evaluation: RankEvaluation,
    balanceCoins: Double?,
    status: PromotionPaymentStatus?,
    mode: PromotionMode,
) {
    val target = evaluation.nextRank
    private val balance = balanceCoins?.takeIf(Double::isFinite)?.let(BigDecimal::valueOf)
    private val shortfall = target?.let { rank -> balance?.let { rank.priceCoins.toBigDecimal() - it } }
    val authorized = status == PromotionPaymentStatus.AUTHORIZED
    private val checking = status == PromotionPaymentStatus.CHECKING
    val blocked = when {
        target == null -> "top"
        !player.hasPermission("arcranks.rankup") -> "denied"
        mode != PromotionMode.ACTIVE -> "shadow"
        checking -> "uncertain"
        status == null -> "unavailable"
        authorized -> null
        evaluation.eligibility != RankEligibility.READY -> "incomplete"
        balance == null -> "unavailable"
        shortfall != null && shortfall.signum() > 0 -> "insufficient"
        else -> null
    }

    val rankName: Component get() = target?.let { locale.render(it.displayNameKey, player) } ?: Component.empty()
    val price: Component get() = target?.let { money(it.priceCoins.toBigDecimal()) } ?: Component.empty()

    fun funds(): List<Pair<Component, Component>> = buildList {
        if (target == null) return@buildList
        if (authorized || checking) {
            add(label("payment") to label(if (authorized) "recorded" else "checking"))
            return@buildList
        }
        add(label("price") to price)
        add(label("balance") to (balance?.let(::displayBalance) ?: label("unknown")))
        if (shortfall != null && shortfall.signum() > 0) add(label("shortfall") to money(shortfall))
    }

    fun fullTime(): Pair<Component, Component> =
        label("full") to progress(
            locale.renderPlaytime(evaluation.activeMinutesCurrent, null, player),
            locale.renderPlaytime(evaluation.activeMinutesRequired, null, player),
            evaluation.activeMinutesCurrent >= evaluation.activeMinutesRequired,
        )

    fun earlyHeading(): Component? {
        if (target == null || evaluation.activeMinutesCurrent >= evaluation.activeMinutesRequired || evaluation.earlyGoals.isEmpty()) return null
        return label("early", mapOf("time" to locale.renderPlaytime(target.earlyMinutes, null, player)))
    }

    fun earlyGoals(): List<Pair<Component, Component>> = evaluation.earlyGoals.map {
        locale.render("rank-trials.${it.metric.name.lowercase()}", player) to
            progress(locale.text(it.current.coerceAtMost(it.required)), locale.text(it.required), it.completed)
    }

    fun label(key: String, values: Map<String, Component> = emptyMap()): Component =
        locale.render("dialogs.purchase.$key", player, values)

    private fun progress(current: Component, required: Component, complete: Boolean): Component =
        label(if (complete) "complete" else "progress", mapOf("current" to current, "required" to required))

    private fun displayBalance(amount: BigDecimal): Component = when {
        amount >= 1_000_000.toBigDecimal() -> money("${amount.movePointLeft(6).toBigInteger()}M")
        amount.signum() > 0 && amount < BigDecimal("0.01") -> money("<0.01")
        else -> money(amount.setScale(2, RoundingMode.DOWN))
    }

    private fun money(amount: BigDecimal): Component {
        val format = DecimalFormat("#,##0", DecimalFormatSymbols(Locale.ROOT).apply { groupingSeparator = ' ' })
        format.maximumFractionDigits = amount.scale().coerceAtLeast(0)
        return money(format.format(amount))
    }

    private fun money(amount: String): Component = label("money", mapOf("amount" to locale.text(amount)))
}
