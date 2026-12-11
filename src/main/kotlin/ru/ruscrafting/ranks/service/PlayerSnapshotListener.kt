package ru.ruscrafting.ranks.service

import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.arc.logging.ArcLogging
import ru.ruscrafting.ranks.analytics.PlayerSignal
import ru.ruscrafting.ranks.analytics.ProductDimension
import ru.ruscrafting.ranks.analytics.ProductEvent
import ru.ruscrafting.ranks.analytics.ProductTelemetry
import ru.ruscrafting.ranks.promotion.PromotionResult
import ru.ruscrafting.ranks.promotion.PromotionService
import ru.ruscrafting.ranks.rankstate.RankState
import java.util.UUID

class PlayerSnapshotListener(
    private val players: RankPlayerService,
    private val cache: RankSnapshotCache,
    private val telemetry: ProductTelemetry?,
    private val promotions: PromotionService,
    private val tasks: LifecycleTaskScope,
) : Listener {
    @EventHandler
    fun onJoin(event: PlayerJoinEvent) = warm(event.player)

    fun warm(player: Player) {
        val playerId = player.uniqueId
        promotions.resume(playerId).whenCompleteSync(tasks) { result, failure ->
            if (failure != null) {
                ArcLogging.warn("Could not resume ArcRanks promotion for {}: {}", playerId, failure.javaClass.simpleName)
            } else if (result == PromotionResult.PaymentUncertain) {
                ArcLogging.warn("Pending rank payment for {} requires reconciliation", playerId)
            }
            if (player.isOnline) loadSnapshot(playerId)
        }
    }

    private fun loadSnapshot(playerId: UUID) {
        players.load(playerId).thenAccept { snapshot ->
            val rank = (snapshot.rankState as? RankState.Exact)?.rankId
            telemetry?.record(
                ProductEvent.PLAYER_SEEN,
                ProductDimension(rank?.let { "rank:${it.value}" } ?: "rank:unknown"),
            )
            telemetry?.recordPlayer(playerId, PlayerSignal.SEEN, rank)
        }.exceptionally { failure ->
            ArcLogging.warn("Could not warm ArcRanks snapshot for {}: {}", playerId, failure.javaClass.simpleName)
            null
        }
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        cache.remove(event.player.uniqueId)
    }
}
