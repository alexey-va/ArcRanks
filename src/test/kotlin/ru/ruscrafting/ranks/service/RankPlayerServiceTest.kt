package ru.ruscrafting.ranks.service

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import ru.ruscrafting.ranks.domain.MasteryLevel
import ru.ruscrafting.ranks.domain.PlayerProgressProfile
import ru.ruscrafting.ranks.domain.ProgressMetric
import ru.ruscrafting.ranks.domain.ProgressSnapshot
import ru.ruscrafting.ranks.domain.RankCatalog
import ru.ruscrafting.ranks.domain.RankDefinition
import ru.ruscrafting.ranks.domain.RankEvaluator
import ru.ruscrafting.ranks.domain.RankId
import ru.ruscrafting.ranks.domain.SpecializationPath
import ru.ruscrafting.ranks.perk.PerkId
import ru.ruscrafting.ranks.perk.PerkSelection
import ru.ruscrafting.ranks.progress.ProgressMutation
import ru.ruscrafting.ranks.rankstate.RankReplaceResult
import ru.ruscrafting.ranks.rankstate.RankState
import ru.ruscrafting.ranks.rankstate.RankStateGateway
import ru.ruscrafting.ranks.storage.ExternalProgressEvent
import ru.ruscrafting.ranks.storage.ExternalProgressResult
import ru.ruscrafting.ranks.storage.ProgressRepository
import java.util.UUID
import java.util.concurrent.CompletableFuture

class RankPlayerServiceTest : StringSpec({
    "persisted active-time refresh uses database state and fences off older loads" {
        val playerId = UUID.randomUUID()
        val cache = RankSnapshotCache()
        val activeProfile = PlayerProgressProfile(
            ProgressSnapshot(mapOf(ProgressMetric.ACTIVE_MINUTES to 41L)),
            SpecializationPath.FARMING,
        )
        val committedProfile = activeProfile.copy(
            progress = ProgressSnapshot(mapOf(ProgressMetric.ACTIVE_MINUTES to 42L)),
        )
        cache.put(playerId, testSnapshot().copy(profile = activeProfile))
        val staleProgressLoad = CompletableFuture<PlayerProgressProfile>()
        var profileReads = 0
        val service = RankPlayerService(
            rankState = object : RankStateGateway {
                override fun load(playerId: UUID): CompletableFuture<RankState> =
                    CompletableFuture.completedFuture(RankState.Missing)

                override fun replaceExact(playerId: UUID, expected: RankId, target: RankId): CompletableFuture<RankReplaceResult> =
                    error("Rank replacement is not used by this fixture")
            },
            progress = object : ProgressRepository {
                override fun initialize(): CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)

                override fun load(playerId: UUID): CompletableFuture<PlayerProgressProfile> = when (profileReads++) {
                    0 -> staleProgressLoad
                    else -> CompletableFuture.completedFuture(committedProfile)
                }

                override fun applyMutations(playerId: UUID, mutations: List<ProgressMutation>): CompletableFuture<Unit> =
                    error("Progress mutation is not used by this fixture")

                override fun selectFocus(playerId: UUID, path: SpecializationPath): CompletableFuture<Unit> =
                    error("Focus selection is not used by this fixture")

                override fun recordExternalEvent(event: ExternalProgressEvent): CompletableFuture<ExternalProgressResult> =
                    error("External progress events are not used by this fixture")
            },
            evaluator = { RankEvaluator(testRankCatalog()) },
            cache = cache,
            perks = { CompletableFuture.completedFuture(PerkSelection.EMPTY) },
        )

        val staleLoad = service.load(playerId)
        service.refreshAfterActiveTimePersistence(playerId).join()
        cache.get(playerId)?.profile?.progress?.value(ProgressMetric.ACTIVE_MINUTES) shouldBe 42L

        staleProgressLoad.complete(activeProfile)
        staleLoad.join()
        cache.get(playerId)?.profile?.progress?.value(ProgressMetric.ACTIVE_MINUTES) shouldBe 42L
        cache.perkProgress(playerId)?.mastery shouldBe committedProfile.availablePerkLevels(0)
    }

    "late load cannot repopulate the cache after player invalidation" {
        val fixture = playerServiceFixture()

        val pendingLoad = fixture.service.load(fixture.playerId)
        fixture.cache.remove(fixture.playerId)
        fixture.completeLoad()

        pendingLoad.join() shouldBe testSnapshot()
        fixture.cache.get(fixture.playerId) shouldBe null
        fixture.cache.size() shouldBe 0
    }

    "late load cannot repopulate the cache after a global clear" {
        val fixture = playerServiceFixture()

        val pendingLoad = fixture.service.load(fixture.playerId)
        fixture.cache.clear()
        fixture.completeLoad()

        pendingLoad.join() shouldBe testSnapshot()
        fixture.cache.get(fixture.playerId) shouldBe null
        fixture.cache.size() shouldBe 0
    }

    "perk mutation wins over a stale reload warmup" {
        val fixture = playerServiceFixture()
        val oldPerk = PerkId("farming_momentum")
        val newPerk = PerkId("builder_precision")
        fixture.cache.put(
            fixture.playerId,
            testSnapshot().copy(activePerks = setOf(oldPerk), perkSlots = mapOf(1 to oldPerk)),
        )
        fixture.cache.invalidateSnapshots()

        val pendingLoad = fixture.service.load(fixture.playerId)
        fixture.cache.updatePerks(fixture.playerId, PerkSelection(listOf(newPerk)))
        fixture.completeLoad()

        pendingLoad.join() shouldBe testSnapshot()
        fixture.cache.get(fixture.playerId) shouldBe null
        fixture.cache.perkProgress(fixture.playerId) shouldBe PerkProgressContext(testSnapshot().mastery, setOf(newPerk))
    }

    "load pins the evaluator and combines rank with frozen legacy access instead of live progress" {
        val playerId = UUID.randomUUID()
        val rankLoad = CompletableFuture<RankState>()
        val progressLoad = CompletableFuture<PlayerProgressProfile>()
        val perkLoad = CompletableFuture<PerkSelection>()
        val initialCatalog = testRankCatalog("ranks.initial.name")
        val reloadedCatalog = testRankCatalog("ranks.reloaded.name")
        var currentEvaluator = RankEvaluator(initialCatalog)
        var configurationReads = 0
        val service = RankPlayerService(
            rankState = PendingRankStateGateway(rankLoad),
            progress = PendingProgressRepository(progressLoad),
            evaluator = {
                configurationReads++
                currentEvaluator
            },
            cache = RankSnapshotCache(),
            perks = { perkLoad },
        )

        val load = service.load(playerId)
        currentEvaluator = RankEvaluator(reloadedCatalog)
        rankLoad.complete(RankState.Exact(RankId("pioneer")))
        progressLoad.complete(
            PlayerProgressProfile(
                ProgressSnapshot(mapOf(ProgressMetric.CROPS_HARVESTED to Long.MAX_VALUE)),
                SpecializationPath.FARMING,
                mapOf(SpecializationPath.BUILDING to MasteryLevel.III),
            ),
        )
        perkLoad.complete(PerkSelection.EMPTY)

        val snapshot = load.join()
        snapshot.evaluation?.currentRank?.displayNameKey shouldBe "ranks.initial.name"
        snapshot.mastery[SpecializationPath.BUILDING] shouldBe MasteryLevel.III
        snapshot.mastery[SpecializationPath.FARMING] shouldBe MasteryLevel.I
        configurationReads shouldBe 1
    }
})

class RankSnapshotCacheTest : StringSpec({
    "an earlier load cannot restore a higher perk tier after a newer rank was observed" {
        val cache = RankSnapshotCache()
        val playerId = UUID.randomUUID()
        val old = cache.captureToken(playerId)
        val current = cache.captureToken(playerId)
        val demoted = testSnapshot()
        val before = demoted.copy(mastery = testProfile().availablePerkLevels(9))

        cache.putIfCurrent(playerId, current, demoted) shouldBe true
        cache.putIfCurrent(playerId, old, before) shouldBe false
        cache.perkProgress(playerId)?.mastery shouldBe demoted.mastery
    }

    "a current write token permits exactly the current cache generation" {
        val cache = RankSnapshotCache()
        val playerId = UUID.randomUUID()
        val token = cache.captureToken(playerId)

        cache.putIfCurrent(playerId, token, testSnapshot()) shouldBe true
        cache.get(playerId) shouldBe testSnapshot()
    }

    "remove invalidates the player token without blocking a later session" {
        val cache = RankSnapshotCache()
        val playerId = UUID.randomUUID()
        val staleToken = cache.captureToken(playerId)

        cache.remove(playerId)

        cache.putIfCurrent(playerId, staleToken, testSnapshot()) shouldBe false
        val currentToken = cache.captureToken(playerId)
        cache.putIfCurrent(playerId, currentToken, testSnapshot()) shouldBe true
        cache.get(playerId) shouldBe testSnapshot()
    }

    "clear invalidates every captured token and removes every snapshot" {
        val cache = RankSnapshotCache()
        val firstPlayer = UUID.randomUUID()
        val secondPlayer = UUID.randomUUID()
        cache.put(firstPlayer, testSnapshot())
        cache.put(secondPlayer, testSnapshot())
        val firstToken = cache.captureToken(firstPlayer)
        val secondToken = cache.captureToken(secondPlayer)

        cache.clear()

        cache.putIfCurrent(firstPlayer, firstToken, testSnapshot()) shouldBe false
        cache.putIfCurrent(secondPlayer, secondToken, testSnapshot()) shouldBe false
        cache.size() shouldBe 0

        val nextGeneration = cache.captureToken(firstPlayer)
        cache.putIfCurrent(firstPlayer, nextGeneration, testSnapshot()) shouldBe true
        cache.get(firstPlayer) shouldBe testSnapshot()
    }

    "snapshot invalidation preserves last-known perk progress context for reload" {
        val cache = RankSnapshotCache()
        val playerId = UUID.randomUUID()
        val perkId = PerkId("farming_momentum")
        val snapshot = testSnapshot().copy(activePerks = setOf(perkId), perkSlots = mapOf(1 to perkId))
        cache.put(playerId, snapshot)
        val staleToken = cache.captureToken(playerId)

        cache.invalidateSnapshots()

        cache.get(playerId) shouldBe null
        cache.perkProgress(playerId) shouldBe PerkProgressContext(snapshot.mastery, setOf(perkId))
        cache.putIfCurrent(playerId, staleToken, snapshot) shouldBe false
    }

    "full clear removes preserved perk progress context" {
        val cache = RankSnapshotCache()
        val playerId = UUID.randomUUID()
        cache.put(playerId, testSnapshot())

        cache.clear()

        cache.perkProgress(playerId) shouldBe null
    }
})

private data class RankPlayerServiceFixture(
    val playerId: UUID,
    val cache: RankSnapshotCache,
    val rankLoad: CompletableFuture<RankState>,
    val progressLoad: CompletableFuture<PlayerProgressProfile>,
    val perkLoad: CompletableFuture<PerkSelection>,
    val service: RankPlayerService,
) {
    fun completeLoad() {
        rankLoad.complete(RankState.Missing)
        progressLoad.complete(testProfile())
        perkLoad.complete(PerkSelection.EMPTY)
    }
}

private fun playerServiceFixture(): RankPlayerServiceFixture {
    val playerId = UUID.randomUUID()
    val cache = RankSnapshotCache()
    val rankLoad = CompletableFuture<RankState>()
    val progressLoad = CompletableFuture<PlayerProgressProfile>()
    val perkLoad = CompletableFuture<PerkSelection>()
    val progress = PendingProgressRepository(progressLoad)
    val service = RankPlayerService(
        rankState = PendingRankStateGateway(rankLoad),
        progress = progress,
        evaluator = { RankEvaluator(testRankCatalog()) },
        cache = cache,
        perks = { perkLoad },
    )
    return RankPlayerServiceFixture(
        playerId = playerId,
        cache = cache,
        rankLoad = rankLoad,
        progressLoad = progressLoad,
        perkLoad = perkLoad,
        service = service,
    )
}

private fun testSnapshot() = RankPlayerSnapshot(
    rankState = RankState.Missing,
    profile = testProfile(),
    evaluation = null,
    mastery = SpecializationPath.entries.associateWith { MasteryLevel.NONE },
    activePerks = emptySet<PerkId>(),
    perkSlots = emptyMap(),
)

private fun testProfile() = PlayerProgressProfile(ProgressSnapshot.EMPTY, SpecializationPath.FARMING)

private fun testRankCatalog(displayNameKey: String = "ranks.settler.name") = RankCatalog(
    listOf(
        RankDefinition(
            id = RankId("settler"),
            luckPermsGroup = "default",
            order = 1,
            displayNameKey = displayNameKey,
            activeMinutesRequired = 0,
            priceCoins = 0,
            earlyMinutes = 0,
            earlyGoals = emptyMap(),
            benefitKeys = listOf("ranks.settler.benefit"),
        ),
        RankDefinition(
            id = RankId("pioneer"), luckPermsGroup = "pioneer", order = 2,
            displayNameKey = displayNameKey, activeMinutesRequired = 2, priceCoins = 1, earlyMinutes = 1,
            earlyGoals = mapOf(ProgressMetric.FISH_COUNT to 1L), benefitKeys = listOf("ranks.pioneer.benefit"),
        ),
    ),
)

private class PendingRankStateGateway(
    private val pendingLoad: CompletableFuture<RankState>,
) : RankStateGateway {
    override fun load(playerId: UUID): CompletableFuture<RankState> = pendingLoad

    override fun replaceExact(
        playerId: UUID,
        expected: RankId,
        target: RankId,
    ): CompletableFuture<RankReplaceResult> = error("Rank replacement is not used by this fixture")
}

private class PendingProgressRepository(
    private val pendingLoad: CompletableFuture<PlayerProgressProfile>,
) : ProgressRepository {
    override fun initialize(): CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)

    override fun load(playerId: UUID): CompletableFuture<PlayerProgressProfile> = pendingLoad

    override fun applyMutations(
        playerId: UUID,
        mutations: List<ProgressMutation>,
    ): CompletableFuture<Unit> = error("Progress mutation is not used by this fixture")

    override fun selectFocus(playerId: UUID, path: SpecializationPath): CompletableFuture<Unit> =
        error("Focus selection is not used by this fixture")

    override fun recordExternalEvent(event: ExternalProgressEvent): CompletableFuture<ExternalProgressResult> =
        error("External progress events are not used by this fixture")
}
