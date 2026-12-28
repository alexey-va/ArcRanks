package ru.ruscrafting.ranks.command

import net.kyori.adventure.text.Component
import org.bukkit.Server
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.arc.observability.StructuredDebugLine
import ru.ruscrafting.ranks.admin.AdminProgressAdvanceResult
import ru.ruscrafting.ranks.admin.AdminProgressService
import ru.ruscrafting.ranks.analytics.AnalyticsService
import ru.ruscrafting.ranks.analytics.TelemetryHealthSnapshot
import ru.ruscrafting.ranks.api.RankProgressApi
import ru.ruscrafting.ranks.config.ArcRanksSettings
import ru.ruscrafting.ranks.config.PromotionMode
import ru.ruscrafting.ranks.contract.ContractAdminCompleteResult
import ru.ruscrafting.ranks.contract.ContractService
import ru.ruscrafting.ranks.domain.NextStep
import ru.ruscrafting.ranks.domain.ProgressMetric
import ru.ruscrafting.ranks.domain.RankEligibility
import ru.ruscrafting.ranks.gui.RankPassportMenu
import ru.ruscrafting.ranks.gui.RankPurchaseData
import ru.ruscrafting.ranks.gui.loadPurchase
import ru.ruscrafting.ranks.gui.ContractMenu
import ru.ruscrafting.ranks.gui.AnalyticsMenu
import ru.ruscrafting.ranks.dialog.RankDialogController
import ru.ruscrafting.ranks.promotion.PromotionPaymentStatus
import ru.ruscrafting.ranks.promotion.PromotionService
import ru.ruscrafting.ranks.rankstate.RankState
import ru.ruscrafting.ranks.reload.ArcRanksReloadResult
import ru.ruscrafting.ranks.service.RankPlayerService
import ru.ruscrafting.ranks.service.RankPlayerSnapshot
import ru.ruscrafting.ranks.text.RankLocale
import ru.ruscrafting.ranks.storage.ExternalProgressResult
import java.util.UUID

class RankCommand(
    private val server: Server,
    private val settings: () -> ArcRanksSettings,
    private val locale: () -> RankLocale,
    private val players: RankPlayerService,
    private val progressApi: RankProgressApi,
    private val adminProgress: AdminProgressService,
    private val promotions: PromotionService,
    private val menu: RankPassportMenu,
    private val contractMenu: ContractMenu,
    private val contracts: ContractService,
    private val analyticsMenu: AnalyticsMenu,
    private val analytics: AnalyticsService,
    private val analyticsHealth: () -> TelemetryHealthSnapshot,
    private val tasks: LifecycleTaskScope,
    private val reload: () -> java.util.concurrent.CompletableFuture<ArcRanksReloadResult>,
    private val dialogs: RankDialogController,
    private val status: () -> Status,
    private val openDailyQuests: (Player) -> Unit = {},
    private val openClanQuests: (Player) -> Unit = {},
    private val questAdmin: QuestAdminCommand? = null,
    private val celebrationScenes: () -> List<String> = { emptyList() },
    private val playCelebration: (Player, String) -> Boolean = { _, _ -> false },
    private val playAllCelebrations: (Player) -> Int = { 0 },
    private val openQuestDisplaySettings: (Player) -> Unit = {},
    private val openQuestJournal: (Player) -> Unit = openDailyQuests,
    private val openWeeklyQuests: (Player) -> Unit = openDailyQuests,
    private val clanId: (UUID) -> String? = { null },
) : CommandExecutor, TabCompleter {
    class Status(
        val version: String, val generation: Long, val ranks: Int, val questTemplates: Int,
        val mysql: Boolean, val luckPerms: Boolean, val vault: Boolean, val reloading: Boolean,
        val cachedPlayers: Int, val pending: Int, val rejected: Long,
    ) {
        val ready get() = mysql && luckPerms
    }

    private fun localConsole(sender: CommandSender) = sender is ConsoleCommandSender && sender !is RemoteConsoleCommandSender

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (args.firstOrNull().equals("debug", true)) {
            when {
                !localConsole(sender) || !command.name.equals("rank", true) -> noPermission(sender)
                args.size != 1 -> sender.sendMessage(Component.text("/rank debug"))
                else -> debug(sender)
            }
            return true
        }
        // The descriptor admits the operator console even when arcranks.use defaults to false.
        if (command.name.equals("rank", true) && !localConsole(sender) && !sender.hasPermission("arcranks.use")) {
            noPermission(sender)
            return true
        }
        if (command.name.equals("rankup", ignoreCase = true)) {
            val player = sender as? Player ?: return playerOnly(sender)
            when {
                !player.hasPermission("arcranks.rankup") -> noPermission(player)
                settings().promotionMode != PromotionMode.ACTIVE -> player.sendMessage(locale().chat("commands.shadow-mode", player))
                else -> dialogs.beginPromotion(player)
            }
            return true
        }
        if (command.name.equals("quests", ignoreCase = true)) {
            if (args.isEmpty()) withPlayer(sender, openQuestJournal)
            else if (args.size == 1 && args[0].lowercase() in setOf("clan", "team")) withPlayer(sender, openClanQuests)
            else if (args.singleOrNull().equals("daily", true)) withPlayer(sender, openDailyQuests)
            else if (args.singleOrNull().equals("weekly", true)) withPlayer(sender, openWeeklyQuests)
            else sender.sendMessage(locale().chat("commands.help", sender))
            return true
        }
        if (command.name.equals("perks", ignoreCase = true)) {
            if (args.isEmpty()) withPlayer(sender, dialogs::beginFlowAndOpenPerks)
            else sender.sendMessage(locale().chat("commands.help", sender))
            return true
        }
        if (args.isEmpty()) {
            val player = sender as? Player ?: return playerOnly(sender)
            dialogs.beginFlowAndOpen(player)
            return true
        }
        when (args[0].lowercase()) {
            "dialog" -> withPlayer(sender, dialogs::beginFlowAndOpen)
            "chest" -> withPlayer(sender, menu::open)
            "why" -> withPlayer(sender) { player ->
                promotions.loadPurchase(players, player.uniqueId).whenCompleteSync(tasks) { quote, failure ->
                    if (!player.isOnline) return@whenCompleteSync
                    if (failure != null || quote == null) player.sendMessage(locale().chat("commands.storage-unavailable", player))
                    else sendWhy(player, quote)
                }
            }
            "benefits" -> withPlayerSnapshot(sender, ::sendBenefits)
            "quests", "journal" -> withPlayer(sender,
                if (args.getOrNull(1)?.lowercase() in setOf("clan", "team")) openClanQuests else openQuestJournal)
            "daily", "contracts" -> withPlayer(sender,
                if (args.getOrNull(1)?.lowercase() in setOf("clan", "team")) openClanQuests else openDailyQuests)
            "clan", "team" -> withPlayer(sender, openClanQuests)
            "quest-display" -> if (args.size == 1) withPlayer(sender, openQuestDisplaySettings)
                else sender.sendMessage(locale().chat("commands.help", sender))
            "legacy-contracts" -> withPlayer(sender, contractMenu::open)
            "perks" -> withPlayer(sender, dialogs::beginFlowAndOpenPerks)
            "kit", "weekly" -> sender.sendMessage(locale().chat("commands.weekly-kit.retired", sender))
            "help" -> {
                sender.sendMessage(locale().chat("commands.help", sender))
                if (canViewAdmin(sender)) sender.sendMessage(locale().chat("commands.admin.hint", sender))
            }
            "admin" -> admin(sender, args.drop(1))
            else -> sender.sendMessage(locale().chat("commands.help", sender))
        }
        return true
    }

    override fun onTabComplete(sender: CommandSender, command: Command, alias: String, args: Array<out String>): List<String> {
        if (command.name.equals("quests", true) && args.size == 1 && sender.hasPermission("arcranks.use")) {
            return listOf("daily", "weekly", "clan").filter { option ->
                option.startsWith(args[0], ignoreCase = true) &&
                    (option != "clan" || sender is Player && clanId(sender.uniqueId) != null)
            }
        }
        if (!command.name.equals("rank", true) || !localConsole(sender) && !sender.hasPermission("arcranks.use")) {
            return emptyList()
        }
        if (args.firstOrNull().equals("debug", true)) return if (args.size == 1 && localConsole(sender)) listOf("debug") else emptyList()
        val adminActions = adminActions(sender)
        if (args.firstOrNull().equals("admin", true) && !canViewAdmin(sender, adminActions)) return emptyList()
        if (args.size >= 3 && args[0].equals("admin", true) && args[1].lowercase() !in adminActions) return emptyList()
        if (args.size >= 3 && args[0].equals("admin", true) && args[1].equals("quests", true)) {
            return questAdmin?.complete(sender, args.drop(2)) ?: emptyList()
        }
        val options = when {
            args.size == 1 -> (if (sender is Player) listOf("quests", "chest", "dialog", "why", "benefits", "perks") else emptyList()) +
                (if (canViewAdmin(sender, adminActions)) listOf("admin") else emptyList()) +
                (if (localConsole(sender)) listOf("debug") else emptyList()) + "help"
            args.size == 2 && args[0].equals("admin", true) ->
                adminActions
            args.size == 3 && args[0].equals("admin", true) && args[1].equals("effects", true) ->
                if (sender is Player) listOf("list", "play", "all") else listOf("list")
            args.size == 4 && args[0].equals("admin", true) && args[1].equals("effects", true) && args[2].equals("play", true) && sender is Player ->
                celebrationScenes()
            args.size == 3 && args[0].equals("admin", true) && args[1].equals("advance", true) ->
                server.onlinePlayers.map(Player::getName)
            args.size == 3 && args[0].equals("admin", true) && args[1].equals("contract", true) -> listOf("complete")
            args.size == 4 && args[0].equals("admin", true) && args[1].equals("contract", true) && args[2].equals("complete", true) ->
                server.onlinePlayers.map(Player::getName)
            args.size == 3 && args[0].equals("admin", true) && args[1].equals("analytics", true) ->
                settings().analytics.windows.map(Int::toString)
            args.size == 3 && args[0].equals("admin", true) && args[1].lowercase() in setOf("inspect", "simulate", "grant") ->
                server.onlinePlayers.map(Player::getName)
            args.size == 4 && args[0].equals("admin", true) && args[1].equals("grant", true) ->
                ProgressMetric.entries.filter { it.grantable() }.map { it.name.lowercase() }
            else -> emptyList()
        }
        return options.filter { it.startsWith(args.lastOrNull().orEmpty(), ignoreCase = true) }
    }

    private fun adminActions(sender: CommandSender) =
        listOf("inspect", "grant", "advance", "simulate", "analytics", "contract", "quests", "effects", "reload")
            .filter { sender.hasPermission("arcranks.admin.${if (it == "advance") "grant" else it}") }
            .filter { it != "quests" || questAdmin != null }

    private fun canViewAdmin(sender: CommandSender, actions: List<String> = adminActions(sender)) =
        localConsole(sender) || sender is Player && sender.isOnline && actions.isNotEmpty()

    private fun overview(sender: CommandSender) {
        val actions = adminActions(sender)
        if (!canViewAdmin(sender, actions)) return noPermission(sender)
        val current = status()
        val text = locale()
        val mode = when {
            !current.ready -> "unavailable"
            settings().promotionMode != PromotionMode.ACTIVE -> "shadow"
            !current.vault -> "no-wallet"
            else -> "active"
        }
        sender.sendMessage(text.chat("commands.admin.overview", sender, mapOf(
            "ranks" to text.text(current.ranks), "quests" to text.text(current.questTemplates),
            "mode" to text.render("commands.admin.mode-$mode", sender), "pending" to text.text(current.pending),
        )))
        listOf("inspect", "analytics", "quests", "reload", "simulate", "effects", "advance", "contract")
            .filter { it in actions }.take(3).forEach { sender.sendMessage(text.chat("commands.admin.hint-$it", sender)) }
    }

    private fun debug(sender: CommandSender) {
        val current = status()
        val config = settings()
        val health = analyticsHealth()
        sender.sendMessage(Component.text(StructuredDebugLine("ARCRANKS_DEBUG").line(
            "version" to current.version, "ready" to current.ready, "mysql" to current.mysql,
            "luckperms" to current.luckPerms, "vault" to current.vault, "promotion_mode" to config.promotionMode,
            "generation" to current.generation, "reloading" to current.reloading, "ranks" to current.ranks,
            "quest_templates" to current.questTemplates, "cached_players" to current.cachedPlayers,
            "progress_pending" to current.pending, "progress_capacity" to config.maximumBufferEntries,
            "progress_rejected" to current.rejected, "flush_ticks" to config.flushTicks,
            "analytics_enabled" to config.analytics.enabled, "metrics_pending" to health.pendingMetricKeys,
            "players_pending" to health.pendingPlayers, "metrics_dropped" to health.droppedMetricKeys,
            "players_dropped" to health.droppedPlayers, "flush_failures" to health.flushFailures,
            "flushing" to health.flushInProgress, "last_flush_epoch_ms" to health.lastSuccessfulFlushEpochMillis.takeIf { it > 0L },
        )))
    }

    private fun withPlayerSnapshot(sender: CommandSender, action: (Player, RankPlayerSnapshot) -> Unit) {
        val player = sender as? Player
        if (player == null) {
            playerOnly(sender)
            return
        }
        sender.sendMessage(locale().chat("commands.loading", sender))
        players.load(player.uniqueId).whenCompleteSync(tasks) { snapshot, failure ->
            if (failure != null || snapshot == null) sender.sendMessage(locale().chat("commands.storage-unavailable", sender))
            else action(player, snapshot)
        }
    }

    private fun sendWhy(player: Player, quote: RankPurchaseData) {
        val snapshot = quote.snapshot
        val evaluation = snapshot.evaluation
        if (evaluation == null) {
            player.sendMessage(locale().chat(rankStateMessage(snapshot.rankState), player))
            return
        }
        val text = locale()
        val next = evaluation.nextRank
        if (next == null) {
            player.sendMessage(text.chat("commands.why.top", player))
            return
        }
        val values = mapOf(
            "rank" to text.render(next.displayNameKey, player),
            "price" to text.text(next.priceCoins),
        )
        when {
            !player.hasPermission("arcranks.rankup") -> noPermission(player)
            settings().promotionMode != PromotionMode.ACTIVE -> player.sendMessage(text.chat("commands.shadow-mode", player))
            quote.status == null -> player.sendMessage(text.chat("commands.storage-unavailable", player))
            quote.status == PromotionPaymentStatus.AUTHORIZED -> player.sendMessage(text.chat("commands.why.paid", player, values))
            quote.status == PromotionPaymentStatus.CHECKING -> player.sendMessage(text.chat("commands.why.checking", player, values))
            evaluation.eligibility != RankEligibility.READY -> {
                val time = evaluation.activeMinutesCurrent
                val achieved = evaluation.earlyGoals.any { it.completed }
                val minutes = (if (achieved) next.earlyMinutes else next.activeMinutesRequired) - time
                val goal = evaluation.recommendation as? NextStep.EarlyGoal
                val key = when {
                    achieved -> "commands.why.core"
                    goal != null -> "commands.why.goal"
                    else -> "commands.why.early"
                }
                player.sendMessage(text.chat(key, player, values + mapOf(
                    "remaining" to text.renderPlaytime(minutes, null, player),
                    "early" to text.renderPlaytime(next.earlyMinutes, null, player),
                    "goal" to (goal?.let { text.render("rank-trials." + it.metric.name.lowercase(), player) } ?: Component.empty()),
                    "count" to text.text(goal?.remaining ?: 0L),
                )))
            }
            else -> {
                val balance = quote.balance?.takeIf(Double::isFinite)
                val key = when {
                    balance == null -> "commands.why.no-wallet"
                    balance < next.priceCoins -> "commands.why.funds"
                    else -> "commands.why.ready"
                }
                val amount = balance?.toBigDecimal()?.stripTrailingZeros()?.toPlainString().orEmpty()
                player.sendMessage(text.chat(key, player, values + ("balance" to text.text(amount))))
            }
        }
    }

    private fun sendBenefits(player: Player, snapshot: RankPlayerSnapshot) {
        val evaluation = snapshot.evaluation
        if (evaluation == null) {
            player.sendMessage(locale().chat(rankStateMessage(snapshot.rankState), player))
            return
        }
        val rank = evaluation.nextRank ?: evaluation.currentRank
        player.sendMessage(locale().chat("commands.benefits.header", player, mapOf("rank" to locale().render(rank.displayNameKey, player))))
        rank.benefitKeys.forEach { benefit ->
            player.sendMessage(locale().chat(benefit, player))
        }
    }

    private fun admin(sender: CommandSender, args: List<String>) {
        when (args.firstOrNull()?.lowercase()) {
            null, "help" -> overview(sender)
            "debug" -> noPermission(sender)
            "reload" -> {
                if (!sender.hasPermission("arcranks.admin.reload")) return noPermission(sender)
                reload().whenCompleteSync(tasks) { result, failure ->
                if (failure != null || result == null) {
                    sender.sendMessage(locale().chat("commands.storage-unavailable", sender))
                    return@whenCompleteSync
                }
                when (result) {
                    is ArcRanksReloadResult.Applied -> sender.sendMessage(locale().chat("commands.reload.success", sender))
                    is ArcRanksReloadResult.NoChanges -> sender.sendMessage(locale().chat("commands.reload.no-changes", sender))
                    is ArcRanksReloadResult.RestartRequired -> sender.sendMessage(
                        locale().chat(
                            "commands.reload.restart-required",
                            sender,
                            mapOf("paths" to locale().text(result.paths.sorted().joinToString(", "))),
                        ),
                    )
                    ArcRanksReloadResult.Busy -> sender.sendMessage(locale().chat("commands.reload.busy", sender))
                    is ArcRanksReloadResult.Invalid -> sender.sendMessage(
                        locale().chat("commands.reload.failure", sender, mapOf("reason" to locale().text(result.reason))),
                    )
                    is ArcRanksReloadResult.RolledBack -> sender.sendMessage(
                        locale().chat("commands.reload.failure", sender, mapOf("reason" to locale().text(result.reason))),
                    )
                }
                }
            }
            "inspect", "simulate" -> inspect(sender, args, simulate = args.first().equals("simulate", true))
            "grant" -> grant(sender, args)
            "advance" -> adminAdvance(sender, args.getOrNull(1))
            "analytics" -> analytics(sender, args.getOrNull(1))
            "contract" -> adminContract(sender, args)
            "kit" -> sender.sendMessage(locale().chat("commands.weekly-kit.retired", sender))
            "quests" -> questAdmin?.execute(sender, args.drop(1))
            "effects" -> adminEffects(sender, args.drop(1))
            else -> sender.sendMessage(locale().chat("commands.help", sender))
        }
    }

    private fun adminEffects(sender: CommandSender, args: List<String>) {
        if (!sender.hasPermission("arcranks.admin.effects")) return noPermission(sender)
        when (args.firstOrNull()?.lowercase()) {
            "list" -> sender.sendMessage(
                locale().chat(
                    "commands.admin.effects-list",
                    sender,
                    mapOf("scenes" to locale().text(celebrationScenes().joinToString(", "))),
                ),
            )
            "play" -> {
                val player = sender as? Player
                if (player == null) {
                    playerOnly(sender)
                    return
                }
                val scene = args.getOrNull(1)
                if (scene == null || !playCelebration(player, scene)) {
                    sender.sendMessage(locale().chat("commands.admin.effects-invalid", sender))
                } else {
                    sender.sendMessage(locale().chat("commands.admin.effects-playing", sender, mapOf("scene" to locale().text(scene))))
                }
            }
            "all" -> {
                val player = sender as? Player
                if (player == null) {
                    playerOnly(sender)
                    return
                }
                val count = playAllCelebrations(player)
                sender.sendMessage(locale().chat("commands.admin.effects-all", sender, mapOf("count" to locale().text(count))))
            }
            else -> sender.sendMessage(locale().chat("commands.admin.effects-help", sender))
        }
    }

    private fun adminAdvance(sender: CommandSender, rawTarget: String?) {
        if (!sender.hasPermission(RankPassportMenu.ADMIN_GRANT_PERMISSION)) return noPermission(sender)
        val target = if (rawTarget == null) sender as? Player else server.getPlayerExact(rawTarget)
        if (target == null) {
            sender.sendMessage(locale().chat("commands.admin.advance-invalid", sender))
            return
        }
        players.load(target.uniqueId).whenCompleteSync(tasks) { snapshot, loadFailure ->
            val evaluation = snapshot?.evaluation
            if (loadFailure != null || evaluation == null) {
                sender.sendMessage(locale().chat("commands.storage-unavailable", sender))
                return@whenCompleteSync
            }
            adminProgress.advance(target.uniqueId, evaluation).whenCompleteSync(tasks) { result, failure ->
                val key = when {
                    failure != null || result == null -> "commands.storage-unavailable"
                    result is AdminProgressAdvanceResult.Applied -> "commands.admin.advance-applied"
                    result == AdminProgressAdvanceResult.Duplicate -> "commands.admin.advance-duplicate"
                    result == AdminProgressAdvanceResult.TopRank -> "commands.admin.advance-top"
                    else -> "commands.admin.advance-ready"
                }
                val values = buildMap {
                    put("player", locale().text(target.name))
                    if (result is AdminProgressAdvanceResult.Applied) put("amount", locale().text(result.amount))
                }
                sender.sendMessage(locale().chat(key, sender, values))
            }
        }
    }

    private fun adminContract(sender: CommandSender, args: List<String>) {
        if (!sender.hasPermission(ContractMenu.ADMIN_CONTRACT_PERMISSION)) return noPermission(sender)
        if (!args.getOrNull(1).equals("complete", ignoreCase = true)) {
            sender.sendMessage(locale().chat("commands.admin.contract-invalid", sender))
            return
        }
        val rawTarget = args.getOrNull(2)
        val target = if (rawTarget == null) sender as? Player else server.getPlayerExact(rawTarget)
        if (target == null) {
            sender.sendMessage(locale().chat("commands.admin.contract-invalid", sender))
            return
        }
        val actor = (sender as? Player)?.uniqueId?.toString() ?: "CONSOLE"
        contracts.adminComplete(target.uniqueId, actor).whenCompleteSync(tasks) { result, failure ->
            val key = when {
                failure != null || result == null -> "commands.contracts.storage-unavailable"
                result is ContractAdminCompleteResult.Completed -> "commands.admin.contract-completed"
                result is ContractAdminCompleteResult.AlreadyReady -> "commands.admin.contract-already-ready"
                result is ContractAdminCompleteResult.NoActive -> "commands.admin.contract-no-active"
                result is ContractAdminCompleteResult.StorageUnavailable -> "commands.contracts.storage-unavailable"
                else -> "commands.contracts.storage-unavailable"
            }
            sender.sendMessage(locale().chat(key, sender, mapOf("player" to locale().text(target.name))))
        }
    }

    private fun analytics(sender: CommandSender, rawDays: String?) {
        if (!sender.hasPermission("arcranks.admin.analytics")) return noPermission(sender)
        val days = rawDays?.toIntOrNull() ?: settings().analytics.defaultWindow
        if (days !in settings().analytics.windows) {
            sender.sendMessage(locale().chat("commands.admin.analytics-invalid", sender))
            return
        }
        if (sender is Player) {
            analyticsMenu.open(sender, days)
            return
        }
        analytics.summary(days).whenCompleteSync(tasks) { summary, failure ->
            if (failure != null || summary == null) {
                sender.sendMessage(locale().chat("commands.storage-unavailable", sender))
                return@whenCompleteSync
            }
            val health = analyticsHealth()
            sender.sendMessage(
                locale().chat(
                    "commands.admin.analytics",
                    sender,
                    mapOf(
                        "days" to locale().text(days),
                        "players" to locale().text(summary.uniqueSeenPlayers),
                        "passport" to locale().text(summary.passportPlayers),
                        "accepted" to locale().text(summary.contractAcceptedPlayers),
                        "completed" to locale().text(summary.contractCompletedPlayers),
                        "perks" to locale().text(summary.perkSelectedPlayers),
                        "promotions" to locale().text(summary.promotionSuccesses),
                        "dropped" to locale().text(health.droppedMetricKeys + health.droppedPlayers),
                    ),
                ),
            )
        }
    }

    private fun withPlayer(sender: CommandSender, action: (Player) -> Unit) {
        val player = sender as? Player
        if (player == null) playerOnly(sender) else action(player)
    }

    private fun inspect(sender: CommandSender, args: List<String>, simulate: Boolean) {
        val permission = if (simulate) "arcranks.admin.simulate" else "arcranks.admin.inspect"
        if (!sender.hasPermission(permission)) return noPermission(sender)
        val target = args.getOrNull(1)?.let(server::getPlayerExact)
        if (target == null) {
            sender.sendMessage(locale().chat("commands.help", sender))
            return
        }
        players.load(target.uniqueId).whenCompleteSync(tasks) { snapshot, failure ->
            if (failure != null || snapshot == null) {
                sender.sendMessage(locale().chat("commands.storage-unavailable", sender))
                return@whenCompleteSync
            }
            val evaluation = snapshot.evaluation
            val current = evaluation?.currentRank?.let { locale().render(it.displayNameKey, sender) } ?: locale().text("?")
            val next = evaluation?.nextRank?.let { locale().render(it.displayNameKey, sender) } ?: locale().text("—")
            val key = if (simulate) "commands.admin.simulate" else "commands.admin.inspect"
            val values = if (simulate) mapOf(
                "player" to locale().text(target.name),
                "result" to locale().text(evaluation?.eligibility ?: snapshot.rankState),
            ) else mapOf("player" to locale().text(target.name), "rank" to current, "next" to next)
            sender.sendMessage(locale().chat(key, sender, values))
        }
    }

    private fun grant(sender: CommandSender, args: List<String>) {
        if (!sender.hasPermission("arcranks.admin.grant")) return noPermission(sender)
        val target = args.getOrNull(1)?.let(server::getPlayerExact)
        val metric = ProgressMetric.entries.firstOrNull { it.name.equals(args.getOrNull(2), ignoreCase = true) }
            ?.takeIf { it.grantable() }
        val amount = args.getOrNull(3)?.toLongOrNull()?.takeIf { it > 0 }
        val eventId = args.getOrNull(4)
        if (target == null || metric == null || amount == null || eventId == null) {
            sender.sendMessage(locale().chat("commands.admin.grant-invalid", sender))
            return
        }
        progressApi.record("admin", eventId, target.uniqueId, metric, amount).whenCompleteSync(tasks) { result, failure ->
            if (failure != null || result == null) {
                sender.sendMessage(locale().chat("commands.storage-unavailable", sender))
            } else if (result == ExternalProgressResult.DUPLICATE) {
                sender.sendMessage(locale().chat("commands.admin.grant-duplicate", sender, mapOf(
                    "event-id" to locale().text(eventId),
                )))
            } else {
                sender.sendMessage(locale().chat("commands.admin.grant-success", sender, mapOf(
                    "player" to locale().text(target.name),
                    "metric" to locale().text(metric.name.lowercase()),
                    "amount" to locale().text(amount),
                )))
            }
        }
    }

    private fun rankStateMessage(state: RankState): String = when (state) {
        RankState.Missing -> "commands.rank-state.missing"
        is RankState.Conflict -> "commands.rank-state.conflict"
        is RankState.Unknown -> "commands.rank-state.unknown"
        is RankState.Exact -> "commands.promotion.retryable"
    }

    private fun playerOnly(sender: CommandSender): Boolean {
        sender.sendMessage(locale().chat("commands.player-only", sender))
        return true
    }

    private fun noPermission(sender: CommandSender) {
        sender.sendMessage(locale().chat("commands.no-permission", sender))
    }
}

private fun ProgressMetric.grantable(): Boolean = this != ProgressMetric.WEALTH_PEAK &&
    this !in ProgressMetric.EARLY_PROMOTION_ACTIVITY_METRICS
