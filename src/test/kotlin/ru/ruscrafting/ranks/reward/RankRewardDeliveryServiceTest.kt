package ru.ruscrafting.ranks.reward

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.entity.Player
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import ru.arc.onetime.OneTimeUseAbandonResult
import ru.arc.onetime.OneTimeUseClaim
import ru.arc.onetime.OneTimeUseClaimRequest
import ru.arc.onetime.OneTimeUseClaimResult
import ru.arc.onetime.OneTimeUseCommitResult
import ru.arc.onetime.OneTimeUseLedger
import ru.arc.onetime.OneTimeUseReleaseResult
import ru.ruscrafting.ranks.contract.ContractRewardApplyResult
import ru.ruscrafting.ranks.contract.ContractRewardComponent
import ru.ruscrafting.ranks.contract.ContractRewardDeliveryResult
import ru.ruscrafting.ranks.contract.RewardInventoryState
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Logger

class RankRewardDeliveryServiceTest : StringSpec({
    "Spawn must not commit a weekly key into the inventory replaced by the incoming snapshot" {
        val fixture = fixture()
        val money = ContractRewardComponent.Money(1_500)
        val key = ContractRewardComponent.CrateKey(1, "case_weekly")
        val weekly = RankReward("weekly_builder", "daily", listOf(money, key))
        var keys = 0
        fixture.repository.pendingHandler = {
            CompletableFuture.completedFuture(if (fixture.repository.granted.isEmpty()) listOf(weekly) else emptyList())
        }
        fixture.ledger.claimHandler = { request ->
            if (request.identity == weekly.identity(money)) OneTimeUseClaimResult.AlreadyConsumed
            else OneTimeUseClaimResult.Acquired(OneTimeUseClaim.acquired(request, newlyCreated = true))
        }
        fixture.provider.handler = { _, component ->
            fixture.provider.applied += component
            if (component == key) keys++
            ContractRewardApplyResult.APPLIED
        }

        fixture.provider.locked = true
        fixture.service.deliverPending(fixture.player)
        fixture.scheduler.tick(40)
        // The transfer restores the Survival inventory, which does not include the Spawn key.
        keys = 0
        fixture.ledger.claims.map { it.identity } shouldBe listOf(weekly.identity(money))
        fixture.repository.granted shouldBe emptyList()
        fixture.ledger.commits shouldBe emptyList()
        fixture.provider.applied shouldBe emptyList()
        fixture.provider.locked = false
        fixture.scheduler.tick(40)
        keys shouldBe 1
        fixture.service.deliverPending(fixture.player)
        drain(fixture.scheduler)

        keys shouldBe 1
        fixture.provider.applied shouldBe listOf(key)
        fixture.ledger.commits.map { it.identity } shouldBe listOf(weekly.identity(key))
        fixture.repository.granted shouldBe listOf(weekly.id)
    }

    "inventory locking while the claim is in flight releases it and stops retries on disconnect" {
        val fixture = fixture()
        val key = ContractRewardComponent.CrateKey(1, "case_weekly")
        val reward = RankReward("lock-after-claim", "daily", listOf(key))
        val pending = fixture.service.deliver(fixture.player, reward)
        fixture.provider.locked = true
        fixture.scheduler.tick(5)
        pending.join() shouldBe ContractRewardDeliveryResult.PENDING
        fixture.ledger.releases.size shouldBe 1
        every { fixture.player.isOnline } returns false
        fixture.scheduler.tick(40)
        fixture.scheduler.pendingCount() shouldBe 0
        fixture.provider.applied shouldBe emptyList()
        fixture.repository.granted shouldBe emptyList()
    }

    "a fast rejoin resumes pending rewards on the new player instead of the disconnected session" {
        val fixture = fixture()
        val firstLoad = CompletableFuture<List<RankReward>>()
        val id = fixture.player.uniqueId
        val rejoined = mockk<Player> {
            every { uniqueId } returns id
            every { isOnline } returns true
        }
        val reward = RankReward("rejoined", "daily", listOf(ContractRewardComponent.CrateKey(1, "case_weekly")))
        fixture.repository.pendingHandler = { firstLoad }
        fixture.service.deliverPending(fixture.player)
        every { fixture.player.isOnline } returns false
        fixture.service.deliverPending(rejoined)
        firstLoad.complete(listOf(reward))
        drain(fixture.scheduler)
        fixture.repository.granted shouldBe listOf(reward.id)
    }

    "weekly native keys use the durable reward ledger and retry unavailable delivery" {
        val fixture = fixture()
        val reward = RankReward("weekly-key", "daily", listOf(ContractRewardComponent.CrateKey(1, "case_weekly")))
        var available = false
        fixture.provider.handler = { _, component ->
            if (!available) ContractRewardApplyResult.REJECTED
            else {
                fixture.provider.applied += component
                ContractRewardApplyResult.APPLIED
            }
        }
        val pending = fixture.service.deliver(fixture.player, reward)
        drain(fixture.scheduler)
        pending.join() shouldBe ContractRewardDeliveryResult.PENDING
        fixture.repository.granted shouldBe emptyList()
        available = true
        val delivered = fixture.service.deliver(fixture.player, reward)
        drain(fixture.scheduler)
        delivered.join() shouldBe ContractRewardDeliveryResult.GRANTED
        fixture.provider.applied shouldContainExactly reward.components
        fixture.ledger.commits.size shouldBe 1
    }

    "weekly money is applied once when the key is delivered on a later attempt" {
        val fixture = fixture()
        val money = ContractRewardComponent.Money(1_500)
        val key = ContractRewardComponent.CrateKey(1, "case_weekly")
        val reward = RankReward("weekly-money-and-key", "daily", listOf(money, key))
        var keyAvailable = false
        fixture.provider.handler = { _, component ->
            if (component == key && !keyAvailable) ContractRewardApplyResult.REJECTED
            else {
                fixture.provider.applied += component
                ContractRewardApplyResult.APPLIED
            }
        }
        fixture.ledger.claimHandler = { request ->
            if (fixture.ledger.commits.any { it.identity == request.identity }) OneTimeUseClaimResult.AlreadyConsumed
            else OneTimeUseClaimResult.Acquired(OneTimeUseClaim.acquired(request, newlyCreated = true))
        }

        val pending = fixture.service.deliver(fixture.player, reward)
        drain(fixture.scheduler)
        pending.join() shouldBe ContractRewardDeliveryResult.PENDING
        fixture.provider.applied shouldContainExactly listOf(money)
        fixture.repository.granted shouldBe emptyList()

        keyAvailable = true
        val delivered = fixture.service.deliver(fixture.player, reward)
        drain(fixture.scheduler)
        delivered.join() shouldBe ContractRewardDeliveryResult.GRANTED
        fixture.provider.applied shouldContainExactly reward.components
        fixture.ledger.commits.map { it.identity } shouldBe listOf(reward.identity(money), reward.identity(key))
        fixture.repository.granted shouldBe listOf(reward.id)
    }

    "daily preset items use the existing one-time ledger delivery path" {
        val fixture = fixture()
        val reward = RankReward("daily-item", "daily", listOf(ContractRewardComponent.Item(2, "enchant_supply")))

        val result = fixture.service.deliver(fixture.player, reward)
        drain(fixture.scheduler)

        result.join() shouldBe ContractRewardDeliveryResult.GRANTED
        fixture.provider.applied shouldContainExactly reward.components
        fixture.ledger.claims.size shouldBe 1
        fixture.ledger.commits.size shouldBe 1
        fixture.repository.granted shouldBe listOf(reward.id)
    }

    "applied money and tokens commit independently before granting the reward" {
        val fixture = fixture()
        val reward = RankReward(
            "daily-success",
            "daily",
            listOf(ContractRewardComponent.Money(250), ContractRewardComponent.Tokens(3, "tokens")),
        )

        val result = fixture.service.deliver(fixture.player, reward)
        drain(fixture.scheduler)

        result.join() shouldBe ContractRewardDeliveryResult.GRANTED
        fixture.provider.applied shouldContainExactly reward.components
        fixture.ledger.commits.size shouldBe 2
        fixture.repository.granted shouldBe listOf(reward.id)
        fixture.granted shouldBe listOf(reward.id)
    }

    "already consumed skips the provider and still finalizes the reward" {
        val fixture = fixture()
        val reward = reward("already-consumed")
        fixture.ledger.claimHandler = { OneTimeUseClaimResult.AlreadyConsumed }

        val result = fixture.service.deliver(fixture.player, reward)
        drain(fixture.scheduler)

        result.join() shouldBe ContractRewardDeliveryResult.GRANTED
        fixture.provider.applied shouldBe emptyList()
        fixture.ledger.commits shouldBe emptyList()
        fixture.repository.granted shouldBe listOf(reward.id)
    }

    "provider rejection releases the claim and a later delivery retries it" {
        val fixture = fixture()
        val reward = reward("retry")
        var attempts = 0
        fixture.provider.handler = { _, component ->
            fixture.provider.applied += component
            attempts++
            if (attempts == 1) ContractRewardApplyResult.REJECTED else ContractRewardApplyResult.APPLIED
        }

        val first = fixture.service.deliver(fixture.player, reward)
        drain(fixture.scheduler)
        first.join() shouldBe ContractRewardDeliveryResult.PENDING
        fixture.ledger.releases.size shouldBe 1
        fixture.repository.granted shouldBe emptyList()

        val second = fixture.service.deliver(fixture.player, reward)
        drain(fixture.scheduler)
        second.join() shouldBe ContractRewardDeliveryResult.GRANTED
        fixture.ledger.commits.size shouldBe 1
        fixture.repository.granted shouldBe listOf(reward.id)
    }

    "effect failure abandons the claim for recovery and never applies the next component" {
        val fixture = fixture()
        val reward = RankReward(
            "effect-unknown",
            "daily",
            listOf(ContractRewardComponent.Money(100), ContractRewardComponent.Tokens(1, "tokens")),
        )
        fixture.provider.handler = { _, _ -> error("provider outcome unknown") }

        val result = fixture.service.deliver(fixture.player, reward)
        drain(fixture.scheduler)

        result.join() shouldBe ContractRewardDeliveryResult.RECOVERY
        fixture.provider.applied.size shouldBe 0
        fixture.ledger.abandons.size shouldBe 1
        fixture.repository.recovery shouldBe listOf(reward.id to "effect_unknown")
        fixture.repository.granted shouldBe emptyList()
    }

    "a recovered claim is abandoned into recovery without applying the provider" {
        val fixture = fixture()
        val reward = reward("claim-recovered")
        fixture.ledger.claimHandler = { request ->
            OneTimeUseClaimResult.Acquired(OneTimeUseClaim.acquired(request, newlyCreated = false))
        }

        val result = fixture.service.deliver(fixture.player, reward)
        drain(fixture.scheduler)

        result.join() shouldBe ContractRewardDeliveryResult.RECOVERY
        fixture.provider.applied shouldBe emptyList()
        fixture.ledger.abandons.size shouldBe 1
        fixture.repository.recovery shouldBe listOf(reward.id to "claim_recovered")
    }

    "an ambiguous commit resolved as already committed completes without a second effect" {
        val fixture = fixture()
        val reward = reward("commit-resolved")
        fixture.ledger.commitHandler = { CompletableFuture.failedFuture(IllegalStateException("commit timeout")) }
        fixture.ledger.abandonHandler = { CompletableFuture.completedFuture(OneTimeUseAbandonResult.ALREADY_COMMITTED) }

        val result = fixture.service.deliver(fixture.player, reward)
        drain(fixture.scheduler)

        result.join() shouldBe ContractRewardDeliveryResult.GRANTED
        fixture.provider.applied shouldBe reward.components
        fixture.ledger.abandons.size shouldBe 1
        fixture.repository.granted shouldBe listOf(reward.id)
        fixture.repository.recovery shouldBe emptyList()
    }

    "overlapping pending deliveries drain the queued request without losing notifications" {
        val fixture = fixture()
        val first = reward("pending-one")
        val second = reward("pending-two")
        val firstLoad = CompletableFuture<List<RankReward>>()
        var pendingCalls = 0
        fixture.repository.pendingHandler = {
            pendingCalls++
            if (pendingCalls == 1) firstLoad else CompletableFuture.completedFuture(listOf(second))
        }

        fixture.service.deliverPending(fixture.player)
        fixture.service.deliverPending(fixture.player)
        pendingCalls shouldBe 1

        firstLoad.complete(listOf(first))
        drain(fixture.scheduler)

        pendingCalls shouldBe 2
        fixture.granted shouldContainExactly listOf(first.id, second.id)
        fixture.repository.granted shouldContainExactly listOf(first.id, second.id)
    }
})

private class DeliveryFixture(
    val scheduler: TestTaskScheduler,
    val player: Player,
    val repository: FakeRewardRepository,
    val ledger: FakeRewardLedger,
    val provider: FakeRewardProvider,
    val granted: MutableList<String>,
    val service: RankRewardDeliveryService,
)

private fun fixture(): DeliveryFixture {
    val scheduler = TestTaskScheduler()
    val tasks = LifecycleTaskScope(scheduler)
    val playerId = UUID.randomUUID()
    val player = mockk<Player> {
        every { uniqueId } returns playerId
        every { isOnline } returns true
    }
    val repository = FakeRewardRepository()
    val ledger = FakeRewardLedger()
    val provider = FakeRewardProvider()
    val granted = mutableListOf<String>()
    val service = RankRewardDeliveryService(
        repository,
        ledger,
        provider,
        tasks,
        Logger.getLogger("RankRewardDeliveryServiceTest"),
    ) { _, reward -> granted += reward.id }
    return DeliveryFixture(scheduler, player, repository, ledger, provider, granted, service)
}

private fun reward(id: String) = RankReward(id, "daily", listOf(ContractRewardComponent.Money(10)))

private fun drain(scheduler: TestTaskScheduler) {
    repeat(32) {
        if (scheduler.pendingCount() == 0) return
        scheduler.executeImmediate()
    }
    check(scheduler.pendingCount() == 0) { "delivery callback queue did not drain" }
}

private class FakeRewardRepository : RankRewardRepository {
    var pendingHandler: (UUID) -> CompletableFuture<List<RankReward>> = {
        CompletableFuture.completedFuture(emptyList())
    }
    val granted = mutableListOf<String>()
    val recovery = mutableListOf<Pair<String, String>>()

    override fun pendingRewards(playerId: UUID) = pendingHandler(playerId)

    override fun markRewardGranted(playerId: UUID, rewardId: String) =
        CompletableFuture.completedFuture(true).also { granted += rewardId }

    override fun markRewardRecovery(playerId: UUID, rewardId: String, failureCode: String) =
        CompletableFuture.completedFuture(true).also { recovery += rewardId to failureCode }
}

private class FakeRewardLedger : OneTimeUseLedger {
    var claimHandler: (OneTimeUseClaimRequest) -> OneTimeUseClaimResult = { request ->
        OneTimeUseClaimResult.Acquired(OneTimeUseClaim.acquired(request, newlyCreated = true))
    }
    var commitHandler: (OneTimeUseClaim) -> CompletableFuture<OneTimeUseCommitResult> = {
        CompletableFuture.completedFuture(OneTimeUseCommitResult.COMMITTED)
    }
    var releaseHandler: (OneTimeUseClaim) -> CompletableFuture<OneTimeUseReleaseResult> = {
        CompletableFuture.completedFuture(OneTimeUseReleaseResult.RELEASED)
    }
    var abandonHandler: (OneTimeUseClaim) -> CompletableFuture<OneTimeUseAbandonResult> = {
        CompletableFuture.completedFuture(OneTimeUseAbandonResult.RETAINED_FOR_RECOVERY)
    }
    val claims = mutableListOf<OneTimeUseClaimRequest>()
    val commits = mutableListOf<OneTimeUseClaim>()
    val releases = mutableListOf<OneTimeUseClaim>()
    val abandons = mutableListOf<OneTimeUseClaim>()

    override fun claim(request: OneTimeUseClaimRequest) =
        CompletableFuture.completedFuture(claimHandler(request)).also { claims += request }

    override fun commit(claim: OneTimeUseClaim) = commitHandler(claim).also { commits += claim }

    override fun release(claim: OneTimeUseClaim) = releaseHandler(claim).also { releases += claim }

    override fun abandon(claim: OneTimeUseClaim) = abandonHandler(claim).also { abandons += claim }
}

private class FakeRewardProvider : ru.ruscrafting.ranks.contract.ContractRewardProvider {
    var locked = false
    override fun inventoryState(player: Player, component: ContractRewardComponent) =
        if (locked) RewardInventoryState.SYNCING else RewardInventoryState.READY
    val applied = mutableListOf<ContractRewardComponent>()
    var handler: (Player, ContractRewardComponent) -> ContractRewardApplyResult = { _, component ->
        applied += component
        ContractRewardApplyResult.APPLIED
    }

    override fun apply(player: Player, component: ContractRewardComponent) = handler(player, component)
}
