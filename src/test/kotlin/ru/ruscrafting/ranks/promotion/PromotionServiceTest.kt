package ru.ruscrafting.ranks.promotion

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import ru.ruscrafting.ranks.config.PromotionMode
import ru.ruscrafting.ranks.domain.PlayerProgressProfile
import ru.ruscrafting.ranks.domain.ProgressMetric
import ru.ruscrafting.ranks.domain.ProgressSnapshot
import ru.ruscrafting.ranks.domain.RankCatalog
import ru.ruscrafting.ranks.domain.RankDefinition
import ru.ruscrafting.ranks.domain.RankEvaluator
import ru.ruscrafting.ranks.domain.RankId
import ru.ruscrafting.ranks.domain.SpecializationPath
import ru.ruscrafting.ranks.progress.ProgressBuffer
import ru.ruscrafting.ranks.rankstate.RankReplaceResult
import ru.ruscrafting.ranks.rankstate.RankState
import ru.ruscrafting.ranks.rankstate.RankStateGateway
import ru.ruscrafting.ranks.storage.ProgressRepository
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Logger

class PromotionServiceTest : StringSpec({
    "both full time and an early goal withdraw the confirmed price exactly once before granting" {
        for (snapshot in listOf(progress(60), progress(30, fish = 1))) {
            val f = Fixture(snapshot)
            f.promote().join() shouldBe PromotionResult.Promoted(PEASANT)
            f.promote().join() shouldBe PromotionResult.TopRank
            f.service.resume(f.player).join() shouldBe null
            f.trace shouldBe listOf("reserve", "debit:100", "commit", "grant", "APPLIED", "COMPLETED", "celebrate")
        }
    }

    "unmet progress, shadow, stale target or price and conflicting LuckPerms parents never open payment" {
        val early = Fixture(progress(30))
        (early.promote().join() is PromotionResult.NotEligible) shouldBe true
        early.trace shouldBe emptyList()

        val f = Fixture()
        f.service.promote(f.player, SETTLER, PRICE, allowDebit = true).join() shouldBe PromotionResult.StaleConfirmation
        f.service.promote(f.player, PEASANT, PRICE + 1, allowDebit = true).join() shouldBe PromotionResult.StaleConfirmation
        f.configuration = f.configuration.copy(mode = PromotionMode.SHADOW)
        f.promote().join() shouldBe PromotionResult.StaleConfirmation
        f.configuration = f.configuration.copy(mode = PromotionMode.ACTIVE)
        f.gateway.state = RankState.Conflict(listOf("default", "pesant"))
        f.promote().join() shouldBe PromotionResult.RankStateProblem(f.gateway.state)
        f.trace shouldBe emptyList()
    }

    "configuration reload between reservation and provider entry invalidates an old quote" {
        val f = Fixture()
        f.wallet.beforeDebit = { f.configuration = config(PRICE + 1) }
        f.promote().join() shouldBe PromotionResult.StaleConfirmation
        f.trace shouldBe listOf("reserve", "release")
        f.promotions.saga?.state shouldBe PromotionState.COMPLETED
        f.wallet.beforeDebit = {}
        f.service.promote(f.player, PEASANT, PRICE + 1, allowDebit = true).join() shouldBe PromotionResult.Promoted(PEASANT)
    }

    "confirmed refusal and missing provider release the reservation for a new confirmation" {
        for ((debit, expected) in listOf(PromotionDebit.INSUFFICIENT to PromotionResult.InsufficientFunds,
            PromotionDebit.UNAVAILABLE to PromotionResult.PaymentUnavailable)) {
            val f = Fixture()
            f.wallet.result = debit
            f.promote().join() shouldBe expected
            f.gateway.state shouldBe RankState.Exact(SETTLER)
            f.promotions.paid shouldBe false
            f.service.resume(f.player).join() shouldBe null
            f.wallet.result = PromotionDebit.PAID
            f.promote().join() shouldBe PromotionResult.Promoted(PEASANT)
            f.promotions.saga?.generation shouldBe 2L
        }
    }

    "a second node and a duplicate click cannot charge an in-flight generation" {
        val f = Fixture()
        val second = f.service()
        val provider = CompletableFuture<PromotionDebit>()
        f.wallet.pending = provider
        val first = f.promote()
        f.promote().join() shouldBe PromotionResult.Busy
        second.promote(f.player, PEASANT, PRICE, allowDebit = true).join() shouldBe PromotionResult.PaymentUncertain
        f.gateway.state shouldBe RankState.Exact(SETTLER)
        provider.complete(PromotionDebit.PAID)
        first.join() shouldBe PromotionResult.Promoted(PEASANT)
        f.trace.count { it.startsWith("debit:") } shouldBe 1
    }

    "closing a waiting observer cannot cancel the accepted purchase or strand its player lock" {
        val f = Fixture()
        val provider = CompletableFuture<PromotionDebit>()
        f.wallet.pending = provider
        val observer = f.promote()
        observer.cancel(false) shouldBe true
        f.promote().join() shouldBe PromotionResult.Busy
        provider.complete(PromotionDebit.PAID)
        f.promote().join() shouldBe PromotionResult.TopRank
        f.trace.count { it.startsWith("debit:") } shouldBe 1
    }

    "an unknown provider outcome or failed SQL confirmation never grants or retries a debit" {
        for (sqlFailure in listOf(false, true)) {
            val f = Fixture()
            f.wallet.result = if (sqlFailure) PromotionDebit.PAID else PromotionDebit.UNKNOWN
            f.promotions.failSettlement = sqlFailure
            f.promote().join() shouldBe PromotionResult.PaymentUncertain
            f.service.resume(f.player).join() shouldBe PromotionResult.PaymentUncertain
            f.promote().join() shouldBe PromotionResult.PaymentUncertain
            f.gateway.state shouldBe RankState.Exact(SETTLER)
            f.trace.count { it.startsWith("debit:") } shouldBe 1
            f.promotions.paid shouldBe false
            // Positive provider evidence reconciled by an operator can finish, even after repricing.
            f.promotions.paid = true
            f.configuration = config(PRICE + 5)
            f.service.resume(f.player).join() shouldBe PromotionResult.Promoted(PEASANT)
            f.trace.count { it.startsWith("debit:") } shouldBe 1
        }
    }

    "a paid LuckPerms failure can finish without a provider and after a price change" {
        val f = Fixture()
        f.gateway.result = RankReplaceResult.VERIFICATION_FAILED
        f.promote().join() shouldBe PromotionResult.Retryable
        f.promotions.saga?.state shouldBe PromotionState.RETRYABLE
        f.promotions.paid shouldBe true
        f.wallet.result = PromotionDebit.UNAVAILABLE
        f.configuration = config(PRICE + 5)
        f.gateway.result = RankReplaceResult.APPLIED
        f.service.promote(f.player, PEASANT, PRICE + 5, allowDebit = false).join() shouldBe PromotionResult.Promoted(PEASANT)
        f.trace.count { it.startsWith("debit:") } shouldBe 1
    }

    "join finishes a pre-upgrade applied generation without charging, repeating LuckPerms or celebrating" {
        val f = Fixture(ProgressSnapshot.EMPTY)
        f.promotions.saga = PromotionSaga(f.player, 7, SETTLER, PEASANT, PromotionState.APPLIED)
        f.gateway.state = RankState.Exact(PEASANT)
        f.service.resume(f.player).join() shouldBe PromotionResult.Recovered(PEASANT)
        f.trace shouldBe listOf("COMPLETED")
    }

    "a lost acknowledgement finishes the previous rank before any new purchase" {
        val f = Fixture()
        f.gateway.state = RankState.Exact(PEASANT)
        f.promotions.saga = PromotionSaga(f.player, 7, SETTLER, PEASANT, PromotionState.APPLIED)
        f.service.promote(f.player, RankId("citizen"), 500L, allowDebit = true).join() shouldBe PromotionResult.Recovered(PEASANT)
        f.trace shouldBe listOf("COMPLETED")
    }

    "finishing a legacy grant can never silently switch to a paid purchase" {
        val f = Fixture()
        f.promotions.saga = PromotionSaga(f.player, 7, SETTLER, PEASANT, PromotionState.COMPLETED)
        f.service.promote(f.player, PEASANT, PRICE, allowDebit = false).join() shouldBe PromotionResult.StaleConfirmation
        f.trace shouldBe emptyList()
        f.gateway.state shouldBe RankState.Exact(SETTLER)
        f.promote().join() shouldBe PromotionResult.Promoted(PEASANT)
        f.trace.count { it.startsWith("debit:") } shouldBe 1
    }

    "an administrative rank removal is kept on join, and reclaiming a paid target needs no second debit" {
        val f = Fixture()
        f.promote().join() shouldBe PromotionResult.Promoted(PEASANT)
        f.gateway.state = RankState.Exact(SETTLER)
        f.service.resume(f.player).join() shouldBe null
        f.gateway.state shouldBe RankState.Exact(SETTLER)
        f.configuration = config(PRICE + 10)
        f.service.promote(f.player, PEASANT, PRICE + 10, allowDebit = false).join() shouldBe PromotionResult.Promoted(PEASANT)
        f.trace.count { it.startsWith("debit:") } shouldBe 1
    }
})

private val SETTLER = RankId("settler")
private val PEASANT = RankId("peasant")
private const val PRICE = 100L

private fun config(price: Long = PRICE): PromotionConfiguration {
    val catalog = RankCatalog(listOf(
        RankDefinition(SETTLER, "default", 1, "ranks.settler.name", 0, 0, 0, emptyMap(), listOf("ranks.settler.benefit")),
        RankDefinition(PEASANT, "pesant", 2, "ranks.peasant.name", 60, price, 30, mapOf(ProgressMetric.FISH_COUNT to 1L), listOf("ranks.peasant.benefit")),
    ))
    return PromotionConfiguration(catalog, RankEvaluator(catalog), PromotionMode.ACTIVE)
}

private fun progress(minutes: Long, fish: Long = 0) = ProgressSnapshot(mapOf(ProgressMetric.ACTIVE_MINUTES to minutes, ProgressMetric.FISH_COUNT to fish))

private class Fixture(snapshot: ProgressSnapshot = progress(60)) {
    val player: UUID = UUID.randomUUID()
    val trace = mutableListOf<String>()
    var configuration = config()
    val gateway = FakeRankGateway(trace)
    val wallet = FakeWallet(trace)
    val promotions = MemoryPromotionRepository(trace)
    private val progress = mockk<ProgressRepository>().also {
        every { it.load(player) } returns CompletableFuture.completedFuture(PlayerProgressProfile(snapshot, SpecializationPath.FARMING))
    }
    val service = service()
    fun service() = PromotionService(
        { configuration }, progress, ProgressBuffer(16) { _, _ -> CompletableFuture.completedFuture(Unit) }, gateway, promotions, wallet,
        { _, _ -> trace += "celebrate" }, Logger.getLogger("PromotionServiceTest"),
    )
    fun promote() = service.promote(player, PEASANT, PRICE, allowDebit = true)
}

private class FakeRankGateway(private val trace: MutableList<String>) : RankStateGateway {
    var state: RankState = RankState.Exact(SETTLER)
    var result = RankReplaceResult.APPLIED
    override fun load(playerId: UUID) = CompletableFuture.completedFuture(state)
    override fun replaceExact(playerId: UUID, expected: RankId, target: RankId): CompletableFuture<RankReplaceResult> {
        trace += "grant"
        if (result == RankReplaceResult.APPLIED) state = RankState.Exact(target)
        return CompletableFuture.completedFuture(result)
    }
}

private class FakeWallet(private val trace: MutableList<String>) : PromotionWallet {
    var result = PromotionDebit.PAID
    var pending: CompletableFuture<PromotionDebit>? = null
    var beforeDebit: () -> Unit = {}
    override fun balance(playerId: UUID) = CompletableFuture.completedFuture<Double?>(100.0)
    override fun debit(playerId: UUID, priceCoins: Long, claimId: UUID, stillValid: () -> Boolean): CompletableFuture<PromotionDebit> {
        beforeDebit()
        if (!stillValid()) return CompletableFuture.completedFuture(PromotionDebit.STALE)
        trace += "debit:$priceCoins"
        return pending ?: CompletableFuture.completedFuture(result)
    }
}

private class MemoryPromotionRepository(private val trace: MutableList<String>) : PromotionRepository {
    var saga: PromotionSaga? = null
    var paid = false
    var failSettlement = false
    override fun current(playerId: UUID) = CompletableFuture.completedFuture(saga)
    override fun paymentStatus(playerId: UUID, target: RankId) = CompletableFuture.completedFuture(
        if (paid) PromotionPaymentStatus.AUTHORIZED else if (saga?.state == PromotionState.PAYMENT_PENDING) PromotionPaymentStatus.CHECKING else PromotionPaymentStatus.DUE,
    )
    override fun prepare(playerId: UUID, from: RankId, target: RankId, priceCoins: Long, observedGeneration: Long, allowDebit: Boolean): CompletableFuture<PromotionPrepareResult> {
        if (!paid && !allowDebit) return CompletableFuture.completedFuture(PromotionPrepareResult.Changed)
        val pending = PromotionSaga(playerId, observedGeneration + 1, from, target, PromotionState.PAYMENT_PENDING, priceCoins)
        trace += "reserve"
        saga = if (paid) pending.approved() else pending
        return CompletableFuture.completedFuture(if (paid) PromotionPrepareResult.Ready(pending.approved()) else PromotionPrepareResult.Debit(pending))
    }
    override fun finishDebit(saga: PromotionSaga, paid: Boolean): CompletableFuture<Boolean> {
        if (failSettlement) return CompletableFuture.failedFuture(IllegalStateException("simulated SQL loss"))
        trace += if (paid) "commit" else "release"
        this.paid = paid
        this.saga = if (paid) saga.approved() else saga.copy(state = PromotionState.COMPLETED, pendingPriceCoins = null)
        return CompletableFuture.completedFuture(true)
    }
    override fun recoverDebit(saga: PromotionSaga): CompletableFuture<Boolean> {
        if (paid) this.saga = saga.approved()
        return CompletableFuture.completedFuture(paid)
    }
    override fun transition(saga: PromotionSaga, expected: PromotionState, target: PromotionState): CompletableFuture<Boolean> {
        if (this.saga != saga || saga.state != expected) return CompletableFuture.completedFuture(false)
        this.saga = saga.copy(state = target)
        trace += target.name
        return CompletableFuture.completedFuture(true)
    }
}
