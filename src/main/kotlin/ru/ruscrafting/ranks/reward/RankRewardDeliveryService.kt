package ru.ruscrafting.ranks.reward

import org.bukkit.entity.Player
import org.bukkit.Bukkit
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.arc.observability.StructuredDebugLine
import ru.arc.onetime.OneTimeUseAbandonResult
import ru.arc.onetime.OneTimeUseClaim
import ru.arc.onetime.OneTimeUseClaimRequest
import ru.arc.onetime.OneTimeUseClaimResult
import ru.arc.onetime.OneTimeUseCommitResult
import ru.arc.onetime.OneTimeUseLedger
import ru.arc.onetime.OneTimeUseReleaseResult
import ru.arc.onetime.OneTimeUseScope
import ru.arc.paper.api.ArcTelemetryProvider
import ru.ruscrafting.ranks.contract.ContractRewardApplyResult
import ru.ruscrafting.ranks.contract.ContractRewardComponent
import ru.ruscrafting.ranks.contract.ContractRewardDeliveryResult
import ru.ruscrafting.ranks.contract.ContractRewardProvider
import ru.ruscrafting.ranks.contract.RewardInventoryState
import ru.ruscrafting.ranks.analytics.ExternalArcProductTelemetryBridge
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger

/** Delivers rank rewards through one durable, cross-server state machine. */
class RankRewardDeliveryService(
    private val repository: RankRewardRepository,
    private val ledger: OneTimeUseLedger,
    private val provider: ContractRewardProvider,
    private val tasks: LifecycleTaskScope,
    private val logger: Logger,
    private val onGranted: (Player, RankReward) -> Unit = { _, _ -> },
) : Listener {
    private val activePlayers = ConcurrentHashMap.newKeySet<UUID>()
    private val requestedAgain = ConcurrentHashMap<UUID, Player>()
    private val waitingForSync = mutableMapOf<UUID, Player>()
    private val scope = OneTimeUseScope.parse("network")
    private val debug = StructuredDebugLine("ARCRANKS_RANK_REWARD")

    @EventHandler
    fun onJoin(event: PlayerJoinEvent) {
        deliverPending(event.player)
    }

    fun deliverPending(player: Player) {
        if (!activePlayers.add(player.uniqueId)) {
            requestedAgain[player.uniqueId] = player
            return
        }
        repository.pendingRewards(player.uniqueId).whenCompleteSync(tasks) { pending, failure ->
            if (failure != null) {
                logger.log(Level.WARNING, "Could not load pending rank rewards", failure)
                finish(player)
            } else {
                deliverPendingAt(player, pending.orEmpty(), 0)
            }
        }
    }

    fun deliver(player: Player, reward: RankReward): CompletableFuture<ContractRewardDeliveryResult> {
        if (!activePlayers.add(player.uniqueId)) {
            return CompletableFuture.completedFuture(ContractRewardDeliveryResult.PENDING)
        }
        val future = CompletableFuture<ContractRewardDeliveryResult>()
        deliverComponent(player, reward, reward.components, 0, future)
        future.whenComplete { _, _ -> finish(player) }
        return future
    }

    private fun finish(player: Player) {
        activePlayers.remove(player.uniqueId)
        requestedAgain.remove(player.uniqueId)?.takeIf { it.isOnline }?.let(::deliverPending)
    }

    private fun deliverPendingAt(player: Player, rewards: List<RankReward>, index: Int) {
        if (!player.isOnline || index >= rewards.size) {
            finish(player)
            return
        }
        val completion = CompletableFuture<ContractRewardDeliveryResult>()
        deliverComponent(player, rewards[index], rewards[index].components, 0, completion)
        completion.whenCompleteSync(tasks) { _, _ -> deliverPendingAt(player, rewards, index + 1) }
    }

    private fun deliverComponent(
        player: Player,
        reward: RankReward,
        components: List<ContractRewardComponent>,
        index: Int,
        completion: CompletableFuture<ContractRewardDeliveryResult>,
    ) {
        if (index >= components.size) {
            repository.markRewardGranted(player.uniqueId, reward.id).whenCompleteSync(tasks) { marked, failure ->
                if (failure == null && marked == true) {
                    recordDailyQuestReward(player.uniqueId, reward)
                    try {
                        onGranted(player, reward)
                    } catch (callbackFailure: Throwable) {
                        logger.log(
                            Level.SEVERE,
                            debug.line("namespace" to reward.namespace, "reward" to reward.id, "outcome" to "granted_callback_failed"),
                            callbackFailure,
                        )
                    }
                    completion.complete(ContractRewardDeliveryResult.GRANTED)
                } else {
                    logger.log(Level.SEVERE, debug.line("namespace" to reward.namespace, "reward" to reward.id, "outcome" to "state_unknown"), failure)
                    completion.complete(ContractRewardDeliveryResult.RECOVERY)
                }
            }
            return
        }
        if (!player.isOnline) {
            completion.complete(ContractRewardDeliveryResult.PENDING)
            return
        }
        val component = components[index]
        if (!canApply(player, component)) {
            completion.complete(ContractRewardDeliveryResult.PENDING)
            return
        }
        val identity = reward.identity(component)
        ledger.claim(
            OneTimeUseClaimRequest(identity, identity.useId, player.uniqueId, scope),
        ).whenCompleteSync(tasks) { result, failure ->
            if (failure != null) {
                logger.log(Level.WARNING, debug.line("namespace" to reward.namespace, "reward" to reward.id, "component" to component.key, "outcome" to "claim_unknown"), failure)
                completion.complete(ContractRewardDeliveryResult.PENDING)
                return@whenCompleteSync
            }
            when (result) {
                is OneTimeUseClaimResult.Acquired -> if (result.claim.newlyCreated) {
                    applyComponent(player, reward, components, index, result.claim, completion)
                } else {
                    abandonForRecovery(player, reward, component, result.claim, "claim_recovered", completion) {
                        deliverComponent(player, reward, components, index + 1, completion)
                    }
                }
                OneTimeUseClaimResult.AlreadyConsumed -> deliverComponent(player, reward, components, index + 1, completion)
                OneTimeUseClaimResult.Busy -> completion.complete(ContractRewardDeliveryResult.PENDING)
                OneTimeUseClaimResult.IdentityConflict,
                OneTimeUseClaimResult.Missing,
                null,
                -> markRecovery(player, reward, component, "claim_conflict", completion)
            }
        }
    }

    private fun applyComponent(
        player: Player,
        reward: RankReward,
        components: List<ContractRewardComponent>,
        index: Int,
        claim: OneTimeUseClaim,
        completion: CompletableFuture<ContractRewardDeliveryResult>,
    ) {
        val component = components[index]
        if (!player.isOnline || !canApply(player, component)) {
            release(player, reward, component, claim, completion)
            return
        }
        val auditToken = ArcAuditRewardBridge.mark(
            player.uniqueId,
            reward.namespace,
            component,
            claim.identity.useId.toString(),
        )
        val result = try {
            provider.apply(player, component)
        } catch (failure: Throwable) {
            ArcAuditRewardBridge.cancel(player.uniqueId, auditToken)
            logger.log(Level.SEVERE, debug.line("namespace" to reward.namespace, "reward" to reward.id, "component" to component.key, "outcome" to "effect_unknown"), failure)
            abandonForRecovery(player, reward, component, claim, "effect_unknown", completion) {
                deliverComponent(player, reward, components, index + 1, completion)
            }
            return
        }
        if (result == ContractRewardApplyResult.REJECTED) {
            ArcAuditRewardBridge.cancel(player.uniqueId, auditToken)
            release(player, reward, component, claim, completion)
            return
        }
        ledger.commit(claim).whenCompleteSync(tasks) { committed, failure ->
            if (failure == null && committed in setOf(OneTimeUseCommitResult.COMMITTED, OneTimeUseCommitResult.ALREADY_COMMITTED)) {
                deliverComponent(player, reward, components, index + 1, completion)
            } else {
                logger.log(Level.SEVERE, debug.line("namespace" to reward.namespace, "reward" to reward.id, "component" to component.key, "outcome" to "commit_unknown"), failure)
                abandonForRecovery(player, reward, component, claim, "commit_unknown", completion) {
                    deliverComponent(player, reward, components, index + 1, completion)
                }
            }
        }
    }

    private fun canApply(player: Player, component: ContractRewardComponent): Boolean {
        if (component !is ContractRewardComponent.CrateKey && component !is ContractRewardComponent.Item) return true
        val state = provider.inventoryState(player, component)
        if (state == RewardInventoryState.SYNCING) retryAfterSync(player, component)
        return state == RewardInventoryState.READY
    }

    // Do not hold a claim or poll SQL while a snapshot is in flight. A fresh pass
    // checks the durable components again, including money already paid on Survival.
    private fun retryAfterSync(player: Player, component: ContractRewardComponent) {
        val id = player.uniqueId
        if (waitingForSync.put(id, player) === player) return
        tasks.runLater(10L) {
            if (waitingForSync[id] !== player) return@runLater
            waitingForSync.remove(id)
            if (player.isOnline && canApply(player, component)) deliverPending(player)
        }
    }

    private fun release(
        player: Player,
        reward: RankReward,
        component: ContractRewardComponent,
        claim: OneTimeUseClaim,
        completion: CompletableFuture<ContractRewardDeliveryResult>,
    ) {
        ledger.release(claim).whenCompleteSync(tasks) { released, failure ->
            if (failure == null && released in setOf(OneTimeUseReleaseResult.RELEASED, OneTimeUseReleaseResult.ALREADY_RELEASED)) {
                completion.complete(ContractRewardDeliveryResult.PENDING)
            } else {
                markRecovery(player, reward, component, "release_unknown", completion)
            }
        }
    }

    private fun abandonForRecovery(
        player: Player,
        reward: RankReward,
        component: ContractRewardComponent,
        claim: OneTimeUseClaim,
        code: String,
        completion: CompletableFuture<ContractRewardDeliveryResult>,
        onAlreadyCommitted: () -> Unit,
    ) {
        ledger.abandon(claim).whenCompleteSync(tasks) { abandoned, failure ->
            if (failure == null && abandoned == OneTimeUseAbandonResult.ALREADY_COMMITTED) {
                onAlreadyCommitted()
            } else {
                markRecovery(player, reward, component, code, completion)
            }
        }
    }

    private fun markRecovery(
        player: Player,
        reward: RankReward,
        component: ContractRewardComponent,
        code: String,
        completion: CompletableFuture<ContractRewardDeliveryResult>,
    ) {
        repository.markRewardRecovery(player.uniqueId, reward.id, code).whenCompleteSync(tasks) { marked, failure ->
            if (failure == null && marked == true && reward.namespace == "daily") {
                ExternalArcProductTelemetryBridge.dailyQuestRewardRecovery(
                    player.uniqueId, reward.id, reward.questSummary?.questId, code,
                )
            }
            if (failure != null) logger.log(Level.SEVERE, "Could not retain rank reward for recovery", failure)
            logger.warning(debug.line("namespace" to reward.namespace, "reward" to reward.id, "component" to component.key, "outcome" to "recovery", "code" to code))
            completion.complete(ContractRewardDeliveryResult.RECOVERY)
        }
    }

    private fun recordDailyQuestReward(playerId: UUID, reward: RankReward) {
        if (reward.namespace != "daily") return
        val summary = reward.questSummary ?: return
        val money = reward.components.filterIsInstance<ContractRewardComponent.Money>().sumOf { it.amount }
        val tokens = reward.components.filterIsInstance<ContractRewardComponent.Tokens>()
        val attributes = buildMap {
            put("money_amount", money.toString())
            put("money_currency", "coins")
            if (tokens.isNotEmpty()) {
                put("token_amount", tokens.sumOf { it.amount }.toString())
                put("token_currency", tokens.first().currency)
            }
            reward.components.filterIsInstance<ContractRewardComponent.CrateKey>().singleOrNull()?.let { key ->
                put("crate_key_id", key.keyId)
                put("crate_key_amount", key.amount.toString())
            }
        }
        ExternalArcProductTelemetryBridge.dailyQuestRewardClaimed(playerId, reward.id, summary.questId, attributes)
    }
}

internal object ArcAuditRewardBridge {
    private val audit by lazy { Bukkit.getServicesManager().load(ArcTelemetryProvider::class.java) }

    fun mark(
        playerId: UUID,
        namespace: String,
        component: ContractRewardComponent,
        rewardId: String,
    ): String? {
        val currency = when (component) {
            is ContractRewardComponent.Money -> "vault"
            is ContractRewardComponent.Tokens -> component.currency
            is ContractRewardComponent.Item -> return null
            is ContractRewardComponent.CrateKey -> return null
        }
        val reason = when (namespace) {
            RankReward.CONTRACT_NAMESPACE -> "contract_reward"
            "daily" -> "daily_reward"
            else -> "${namespace}_reward"
        }
        return runCatching {
            audit?.markExternalReward(playerId, "ranks", reason, component.amount.toDouble(), currency, rewardId)
        }.getOrNull()
    }

    fun cancel(playerId: UUID, token: String?) {
        if (token == null) return
        runCatching { audit?.cancelAudit(playerId, token) }
    }
}
