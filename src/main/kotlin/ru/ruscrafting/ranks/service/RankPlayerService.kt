package ru.ruscrafting.ranks.service

import ru.ruscrafting.ranks.domain.MasteryLevel
import ru.ruscrafting.ranks.domain.PlayerProgressProfile
import ru.ruscrafting.ranks.domain.RankEvaluation
import ru.ruscrafting.ranks.domain.RankEvaluator
import ru.ruscrafting.ranks.domain.RankId
import ru.ruscrafting.ranks.domain.SpecializationPath
import ru.ruscrafting.ranks.perk.PerkId
import ru.ruscrafting.ranks.perk.PerkSelection
import ru.ruscrafting.ranks.rankstate.RankState
import ru.ruscrafting.ranks.rankstate.RankStateGateway
import ru.ruscrafting.ranks.storage.ProgressRepository
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

data class RankPlayerSnapshot(
    val rankState: RankState,
    val profile: PlayerProgressProfile,
    val evaluation: RankEvaluation?,
    val mastery: Map<SpecializationPath, MasteryLevel>,
    val activePerks: Set<PerkId>,
    val perkSlots: Map<Int, PerkId> = activePerks.withIndex().associate { (index, perkId) -> index + 1 to perkId },
)

data class PerkProgressContext(
    val mastery: Map<SpecializationPath, MasteryLevel>,
    val activePerks: Set<PerkId>,
)

class RankSnapshotCache {
    private val snapshots = ConcurrentHashMap<UUID, RankPlayerSnapshot>()
    private val perkProgress = ConcurrentHashMap<UUID, PerkProgressContext>()
    private val generationMonitor = Any()
    private var globalGeneration: Any = Any()
    private val playerGenerations = mutableMapOf<UUID, Any>()

    fun get(playerId: UUID): RankPlayerSnapshot? = snapshots[playerId]

    fun put(playerId: UUID, snapshot: RankPlayerSnapshot) {
        synchronized(generationMonitor) {
            playerGenerations[playerId] = Any()
            snapshots[playerId] = snapshot
            perkProgress[playerId] = snapshot.perkProgressContext()
        }
    }

    fun perkProgress(playerId: UUID): PerkProgressContext? = perkProgress[playerId]

    /** A later load of the same player may observe a newer LuckPerms rank. */
    internal fun captureToken(playerId: UUID): WriteToken = synchronized(generationMonitor) {
        val generation = Any()
        playerGenerations[playerId] = generation
        WriteToken(
            owner = this,
            playerId = playerId,
            globalGeneration = globalGeneration,
            playerGeneration = generation,
        )
    }

    /** Writes only while neither this player nor the whole cache has been invalidated. */
    internal fun putIfCurrent(playerId: UUID, token: WriteToken, snapshot: RankPlayerSnapshot): Boolean =
        synchronized(generationMonitor) {
            if (
                token.owner !== this ||
                token.playerId != playerId ||
                token.globalGeneration !== globalGeneration ||
                playerGenerations[playerId] !== token.playerGeneration
            ) {
                return@synchronized false
            }
            snapshots[playerId] = snapshot
            perkProgress[playerId] = snapshot.perkProgressContext()
            true
        }

    internal class WriteToken internal constructor(
        internal val owner: RankSnapshotCache,
        internal val playerId: UUID,
        internal val globalGeneration: Any,
        internal val playerGeneration: Any,
    )

    fun clear() {
        synchronized(generationMonitor) {
            globalGeneration = Any()
            playerGenerations.clear()
            snapshots.clear()
            perkProgress.clear()
        }
    }

    /** Invalidates rank snapshots while preserving the last known equipment and perk access during reload. */
    fun invalidateSnapshots() {
        synchronized(generationMonitor) {
            globalGeneration = Any()
            playerGenerations.clear()
            snapshots.clear()
        }
    }

    fun invalidateSnapshot(playerId: UUID) {
        synchronized(generationMonitor) {
            playerGenerations[playerId] = Any()
            snapshots.remove(playerId)
        }
    }

    fun remove(playerId: UUID) {
        synchronized(generationMonitor) {
            playerGenerations.remove(playerId)
            snapshots.remove(playerId)
            perkProgress.remove(playerId)
        }
    }

    fun updatePerks(playerId: UUID, selection: PerkSelection) {
        synchronized(generationMonitor) {
            // A selection mutation wins over every load that started before it, including
            // reload warmups where the derived snapshot has already been invalidated.
            playerGenerations[playerId] = Any()
            perkProgress.computeIfPresent(playerId) { _, context ->
                context.copy(activePerks = selection.active.toSet())
            }
            snapshots[playerId]?.let { snapshot ->
                val updated = snapshot.copy(activePerks = selection.active.toSet(), perkSlots = selection.slots)
                snapshots[playerId] = updated
                perkProgress[playerId] = updated.perkProgressContext()
            }
        }
    }

    fun size(): Int = snapshots.size
}

private fun RankPlayerSnapshot.perkProgressContext(): PerkProgressContext =
    PerkProgressContext(mastery, activePerks.toSet())

class RankPlayerService(
    private val rankState: RankStateGateway,
    private val progress: ProgressRepository,
    private val evaluator: () -> RankEvaluator,
    private val cache: RankSnapshotCache,
    private val perks: (UUID) -> CompletableFuture<PerkSelection>,
) {
    fun load(playerId: UUID): CompletableFuture<RankPlayerSnapshot> {
        val cacheToken = cache.captureToken(playerId)
        val currentEvaluator = evaluator()
        return rankState.load(playerId).thenCombine(progress.load(playerId)) { state, profile -> state to profile }
            .thenCombine(perks(playerId)) { (state, profile), selection ->
                val evaluation = (state as? RankState.Exact)?.let { currentEvaluator.evaluate(it.rankId, profile.progress) }
                RankPlayerSnapshot(
                    rankState = state,
                    profile = profile,
                    evaluation = evaluation,
                    mastery = profile.availablePerkLevels(evaluation?.currentRank?.order ?: 0),
                    activePerks = selection.active.toSet(),
                    perkSlots = selection.slots,
                ).also { cache.putIfCurrent(playerId, cacheToken, it) }
            }
    }

    /** Reloads committed active-time progress and fences off loads started before its write. */
    fun refreshAfterActiveTimePersistence(playerId: UUID): CompletableFuture<RankPlayerSnapshot> {
        cache.invalidateSnapshot(playerId)
        return load(playerId)
    }

    fun cachedRank(playerId: UUID): RankId? =
        (cache.get(playerId)?.rankState as? RankState.Exact)?.rankId
}
