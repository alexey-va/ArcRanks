package ru.ruscrafting.ranks.gui

import net.kyori.adventure.text.Component
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.inventory.Inventory
import ru.ruscrafting.ranks.analytics.PlayerSignal
import ru.ruscrafting.ranks.analytics.ProductDimension
import ru.ruscrafting.ranks.analytics.ProductEvent
import ru.ruscrafting.ranks.analytics.ProductTelemetry
import ru.ruscrafting.ranks.admin.AdminProgressAdvanceResult
import ru.ruscrafting.ranks.admin.AdminProgressService
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.ruscrafting.ranks.config.ArcRanksSettings
import ru.ruscrafting.ranks.config.GuiItemSpec
import ru.ruscrafting.ranks.domain.RankCatalog
import ru.ruscrafting.ranks.domain.RankDefinition
import ru.ruscrafting.ranks.promotion.PromotionService
import ru.ruscrafting.ranks.rankstate.RankState
import ru.ruscrafting.ranks.service.RankPlayerService
import ru.ruscrafting.ranks.service.RankPlayerSnapshot
import ru.ruscrafting.ranks.text.RankLocale
import java.util.UUID

class RankPassportMenu(
    private val settings: () -> ArcRanksSettings,
    private val catalog: () -> RankCatalog,
    private val locale: () -> RankLocale,
    private val players: RankPlayerService,
    private val promotions: PromotionService,
    private val adminProgress: AdminProgressService,
    private val tasks: LifecycleTaskScope,
    private val telemetry: ProductTelemetry? = null,
    private val openDailyQuests: (Player) -> Unit = {},
    private val beginPromotion: (Player) -> Unit,
    private val openPerks: (Player) -> Unit = {},
    private val openAnalytics: (Player) -> Unit = {},
    private val layouts: ArcRanksMenuLayouts,
    private val configGeneration: () -> Long = { 0L },
) : Listener {
    private val items = RankMenuItemFactory { settings().gui.background }

    fun open(player: Player) {
        val holder = RankPassportHolder(player.uniqueId, configGeneration())
        holder.menuInventory = layouts.create(holder, ArcRanksMenuLayouts.PASSPORT, locale().render("gui.title", player))
        player.openInventory(holder.menuInventory)
        telemetry?.record(ProductEvent.PASSPORT_OPEN, ProductDimension("entry:menu"))
        telemetry?.recordPlayer(player.uniqueId, PlayerSignal.PASSPORT_OPENED)
        refresh(player, holder)
    }

    @EventHandler
    fun onClick(event: InventoryClickEvent) {
        val holder = event.view.topInventory.holder as? RankPassportHolder ?: return
        event.isCancelled = true
        if (event.clickedInventory !== event.view.topInventory || holder.actionPending) return
        val player = event.whoClicked as? Player ?: return
        if (holder.playerId != player.uniqueId || holder.configGeneration != configGeneration()) return
        if (holder.offer == null) {
            if (event.rawSlot == slot("promotion")) refresh(player, holder)
            return
        }
        when (event.rawSlot) {
            slot("profile") -> refresh(player, holder)
            slot("promotion") -> if (holder.offer?.blocked == null) {
                holder.actionPending = true
                tasks.runLater(1) {
                    if (player.isOnline && player.openInventory.topInventory === holder.menuInventory) {
                        player.closeInventory()
                        beginPromotion(player)
                    }
                }
            }
            slot("contracts") -> openDailyQuests(player)
            slot("perks") -> if (settings().features.perks) openPerks(player)
            slot("admin-advance") -> advanceAdminStep(player, holder)
            slot("admin-analytics") -> if (player.hasPermission(ADMIN_ANALYTICS_PERMISSION)) openAnalytics(player)
        }
    }

    @EventHandler
    fun onDrag(event: InventoryDragEvent) {
        if (event.view.topInventory.holder is RankPassportHolder && event.rawSlots.any { it < event.view.topInventory.size }) {
            event.isCancelled = true
        }
    }

    private fun refresh(player: Player, holder: RankPassportHolder) {
        holder.actionPending = true
        holder.offer = null
        renderState(player, holder.menuInventory, "loading")
        promotions.loadPurchase(players, player.uniqueId).whenCompleteSync(tasks) { data, failure ->
            if (!player.isOnline || player.openInventory.topInventory !== holder.menuInventory) return@whenCompleteSync
            holder.actionPending = false
            if (failure != null || data == null) return@whenCompleteSync renderState(player, holder.menuInventory, "error")
            val evaluation = data.snapshot.evaluation
            if (evaluation == null) {
                val state = when (data.snapshot.rankState) {
                    RankState.Missing -> "rank-missing"
                    is RankState.Conflict -> "rank-conflict"
                    else -> "rank-unknown"
                }
                return@whenCompleteSync renderState(player, holder.menuInventory, state)
            }
            val offer = RankPurchaseView(locale(), player, evaluation, data.balance, data.status, settings().promotionMode)
            holder.snapshot = data.snapshot
            holder.offer = offer
            renderOverview(player, holder.menuInventory, data.snapshot, offer)
        }
    }

    private fun advanceAdminStep(player: Player, holder: RankPassportHolder) {
        if (!player.hasPermission(ADMIN_GRANT_PERMISSION)) return
        val evaluation = holder.snapshot?.evaluation ?: return
        holder.actionPending = true
        val token = tasks.token()
        adminProgress.advance(player.uniqueId, evaluation).whenCompleteSync(tasks, token) { result, failure ->
            if (!player.isOnline) return@whenCompleteSync
            val key = when {
                failure != null || result == null -> "commands.storage-unavailable"
                result is AdminProgressAdvanceResult.Applied -> "commands.admin.advance-applied"
                result == AdminProgressAdvanceResult.Duplicate -> "commands.admin.advance-duplicate"
                result == AdminProgressAdvanceResult.TopRank -> "commands.admin.advance-top"
                else -> "commands.admin.advance-ready"
            }
            val values = buildMap {
                put("player", locale().text(player.name))
                if (result is AdminProgressAdvanceResult.Applied) put("amount", locale().text(result.amount))
            }
            player.sendMessage(locale().chat(key, player, values))
            if (player.openInventory.topInventory === holder.menuInventory) {
                holder.actionPending = false
                refresh(player, holder)
            }
        }
    }

    private fun renderState(player: Player, inventory: Inventory, state: String) {
        items.fill(inventory)
        val spec = if (state == "loading") settings().gui.item("loading", settings().gui.rankCurrent)
            else settings().gui.item("error", GuiItemSpec("RED_STAINED_GLASS_PANE", 0))
        inventory.setItem(slot("promotion"), item(
            spec, locale().render("gui.state.$state.name", player), locale().renderLines("gui.state.$state.lore", player),
        ))
    }

    private fun renderOverview(
        player: Player,
        inventory: Inventory,
        snapshot: RankPlayerSnapshot,
        offer: RankPurchaseView,
    ) {
        val evaluation = checkNotNull(snapshot.evaluation)
        val current = evaluation.currentRank
        val values = mapOf("rank" to locale().render(current.displayNameKey, player))
        items.fill(inventory)
        inventory.setItem(slot("profile"), items.playerHead(
            settings().gui.item("passport-profile", GuiItemSpec("PLAYER_HEAD", 0)), player,
            locale().render("gui.profile.name", player, values),
            listOf(Component.empty(), locale().render("playtime.line", player, mapOf(
                "time" to locale().renderPlaytime(evaluation.activeMinutesCurrent, null, player),
            ))) + locale().renderLines("gui.profile.action", player),
        ))
        catalog().ranks.forEachIndexed { index, rank ->
            val (state, spec) = when {
                rank.order < current.order -> "completed" to settings().gui.rankCompleted
                rank.order == current.order -> "current" to settings().gui.rankCurrent
                rank.order == current.order + 1 -> "next" to settings().gui.rankNext
                else -> "locked" to settings().gui.rankLocked
            }
            val values = mapOf("rank" to locale().render(rank.displayNameKey, player))
            val lore = locale().renderLines("gui.rank.$state.lore", player, values) +
                renderBenefits(player, rank)
            inventory.setItem(layouts.region(ArcRanksMenuLayouts.PASSPORT, "ranks")[index], item(spec, locale().render("gui.rank.$state.name", player, values), lore))
        }
        renderPromotion(player, inventory, offer)
        inventory.setItem(slot("contracts"), item(settings().gui.contracts, locale().render("daily.entry.name", player),
            locale().renderLines("daily.entry.lore", player)))
        if (settings().features.perks) {
            inventory.setItem(slot("perks"), item(settings().gui.perks, locale().render("gui.passport.perks.name", player),
                locale().renderLines("gui.passport.perks.lore", player)))
        }
        renderAdminControls(player, inventory, snapshot)
    }

    private fun renderPromotion(player: Player, inventory: Inventory, offer: RankPurchaseView) {
        val blocked = offer.blocked
        val name = when {
            offer.target == null -> locale().render("gui.promotion.top.name", player)
            blocked == null -> offer.label(if (offer.authorized) "finish" else "chest-buy", mapOf("rank" to offer.rankName))
            else -> offer.label("chest-next", mapOf("rank" to offer.rankName))
        }
        fun fact(row: Pair<Component, Component>) = offer.label("lore-row", mapOf("label" to row.first, "value" to row.second))
        val lore = buildList {
            add(Component.empty())
            if (offer.target != null) {
                addAll(offer.funds().map(::fact))
                add(Component.empty())
                add(fact(offer.fullTime()))
                offer.earlyHeading()?.let { heading ->
                    add(heading)
                    addAll(offer.earlyGoals().map(::fact))
                }
            }
            if (blocked == null) {
                add(Component.empty())
                add(offer.label(if (offer.authorized) "chest-finish" else "chest-review"))
            } else if (blocked != "incomplete" && blocked != "insufficient") {
                if (offer.target != null) add(Component.empty())
                add(offer.label(blocked))
            }
        }
        telemetry?.record(ProductEvent.RECOMMENDATION_SHOWN, ProductDimension(when {
            offer.target == null -> "top"
            blocked == null -> "ready"
            else -> "active"
        }))
        inventory.setItem(slot("promotion"), item(if (blocked == null) settings().gui.promotion
            else settings().gui.item("passport-guide", GuiItemSpec("MAP", 0)), name, lore))
    }

    private fun renderBenefits(player: Player, rank: RankDefinition): List<Component> {
        val sectionByStart = rank.benefitSections.associateBy { it.startIndex }
        return buildList {
            rank.benefitKeys.forEachIndexed { index, benefitKey ->
                sectionByStart[index]?.let { section ->
                    if (index > 0) add(locale().render("gui.rank.sections.spacer", player))
                    add(locale().render(section.titleKey, player))
                }
                add(locale().render(benefitKey, player))
            }
        }
    }

    private fun renderAdminControls(player: Player, inventory: Inventory, snapshot: RankPlayerSnapshot) {
        if (player.hasPermission(ADMIN_GRANT_PERMISSION)) {
            inventory.setItem(
                slot("admin-advance"),
                item(
                    settings().gui.item("passport-admin-advance", GuiItemSpec("COMMAND_BLOCK", 0)),
                    locale().render("gui.passport.admin.advance.name", player),
                    locale().renderLines(
                        "gui.passport.admin.advance.lore",
                        player,
                        mapOf("step" to locale().renderPlaytime(checkNotNull(snapshot.evaluation).activeMinutesCurrent, null, player)),
                    ),
                ),
            )
        }
        if (player.hasPermission(ADMIN_ANALYTICS_PERMISSION)) {
            inventory.setItem(
                slot("admin-analytics"),
                item(
                    settings().gui.item("passport-admin-analytics", GuiItemSpec("SPYGLASS", 0)),
                    locale().render("gui.passport.admin.analytics.name", player),
                    locale().renderLines("gui.passport.admin.analytics.lore", player),
                ),
            )
        }
    }

    private fun item(spec: GuiItemSpec, name: Component, lore: List<Component>) = items.item(spec, name, lore)

    private fun slot(id: String): Int = layouts.slot(ArcRanksMenuLayouts.PASSPORT, id)

    companion object {
        const val ADMIN_GRANT_PERMISSION = "arcranks.admin.grant"
        const val ADMIN_ANALYTICS_PERMISSION = "arcranks.admin.analytics"
    }
}

private class RankPassportHolder(
    override val playerId: UUID,
    override val configGeneration: Long,
) : ArcRanksInventoryHolder {
    lateinit var menuInventory: Inventory
    var snapshot: RankPlayerSnapshot? = null
    var offer: RankPurchaseView? = null
    var actionPending = false

    override fun getInventory(): Inventory = menuInventory
}
