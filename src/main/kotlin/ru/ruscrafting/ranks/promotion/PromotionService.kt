package ru.ruscrafting.ranks.promotion

import ru.ruscrafting.ranks.analytics.ExternalArcProductTelemetryBridge
import ru.ruscrafting.ranks.analytics.ProductDimension
import ru.ruscrafting.ranks.analytics.ProductEvent
import ru.ruscrafting.ranks.analytics.ProductTelemetry
import ru.ruscrafting.ranks.config.PromotionMode
import ru.ruscrafting.ranks.domain.MAX_RANK_PRICE_COINS
import ru.ruscrafting.ranks.domain.ProgressSnapshot
import ru.ruscrafting.ranks.domain.RankCatalog
import ru.ruscrafting.ranks.domain.RankEligibility
import ru.ruscrafting.ranks.domain.RankEvaluation
import ru.ruscrafting.ranks.domain.RankEvaluator
import ru.ruscrafting.ranks.domain.RankId
import ru.ruscrafting.ranks.progress.ProgressBuffer
import ru.ruscrafting.ranks.rankstate.RankReplaceResult
import ru.ruscrafting.ranks.rankstate.RankState
import ru.ruscrafting.ranks.rankstate.RankStateGateway
import ru.ruscrafting.ranks.storage.ProgressRepository
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger

sealed interface PromotionResult {
    data class Promoted(val rankId: RankId) : PromotionResult
    data class Recovered(val rankId: RankId) : PromotionResult
    data class NotEligible(val evaluation: RankEvaluation) : PromotionResult
    data class RankStateProblem(val state: RankState) : PromotionResult
    data object TopRank : PromotionResult
    data object Busy : PromotionResult
    data object Retryable : PromotionResult
    data object InsufficientFunds : PromotionResult
    data object PaymentUnavailable : PromotionResult
    data object PaymentUncertain : PromotionResult
    data object StaleConfirmation : PromotionResult
}

data class PromotionConfiguration(val catalog: RankCatalog, val evaluator: RankEvaluator, val mode: PromotionMode)

class PromotionService(
    private val configuration: () -> PromotionConfiguration,
    private val progress: ProgressRepository,
    private val buffer: ProgressBuffer,
    private val rankState: RankStateGateway,
    private val promotions: PromotionRepository,
    private val wallet: PromotionWallet,
    private val celebrate: (UUID, RankId) -> Unit,
    private val logger: Logger,
    private val telemetry: ProductTelemetry? = null,
) {
    private val inFlight = ConcurrentHashMap.newKeySet<UUID>()

    fun balance(playerId: UUID) = wallet.balance(playerId)

    fun paymentStatus(playerId: UUID, target: RankId) = promotions.paymentStatus(playerId, target)

    fun promote(
        playerId: UUID, expectedTarget: RankId, expectedPriceCoins: Long, allowDebit: Boolean,
    ): CompletableFuture<PromotionResult> {
        telemetry?.record(ProductEvent.PROMOTION_ATTEMPT, ProductDimension.NONE)
        if (!inFlight.add(playerId)) {
            recordResult(playerId, PromotionResult.Busy)
            return completed(PromotionResult.Busy)
        }
        val operation = completed(Unit).thenCompose {
            if (configuration().mode != PromotionMode.ACTIVE || expectedPriceCoins !in 1..MAX_RANK_PRICE_COINS) {
                return@thenCompose completed(PromotionResult.StaleConfirmation)
            }
            buffer.flush(playerId).thenCompose { promotions.current(playerId) }.thenCompose { current ->
                if (current != null && current.state != PromotionState.COMPLETED) {
                    if (current.target != expectedTarget) {
                        // LuckPerms may have accepted the last grant before the SQL acknowledgement was lost.
                        // Finish only that generation. Never charge for the next one on this click.
                        if (current.state == PromotionState.PAYMENT_PENDING) return@thenCompose completed(PromotionResult.PaymentUncertain)
                        return@thenCompose rankState.load(playerId).thenCompose { observed ->
                            if (observed == RankState.Exact(current.target)) complete(current, recovered = true)
                            else completed(PromotionResult.StaleConfirmation)
                        }
                    }
                    val quoted = configuration().catalog.next(current.from)
                    if (quoted?.id != expectedTarget || quoted.priceCoins != expectedPriceCoins) return@thenCompose completed(PromotionResult.StaleConfirmation)
                    recover(current)
                } else begin(playerId, expectedTarget, expectedPriceCoins, current?.generation ?: 0L, allowDebit)
            }
        }
        return operation.exceptionally { failure(playerId, it) }.whenComplete { result, _ ->
            inFlight.remove(playerId)
            if (result != null) recordResult(playerId, result)
        }.copy()
    }

    /** Join/startup recovery only follows an accepted generation. It cannot reserve or withdraw money. */
    fun resume(playerId: UUID): CompletableFuture<PromotionResult?> {
        if (!inFlight.add(playerId)) return completed(PromotionResult.Busy)
        return completed(Unit).thenCompose {
            if (configuration().mode != PromotionMode.ACTIVE) return@thenCompose completed(null)
            promotions.current(playerId).thenCompose { saga ->
                if (saga == null || saga.state == PromotionState.COMPLETED) completed(null) else recover(saga).thenApply<PromotionResult?> { it }
            }
        }.exceptionally { failure(playerId, it) }.whenComplete { result, _ ->
            inFlight.remove(playerId)
            if (result is PromotionResult.Promoted || result is PromotionResult.Recovered) recordResult(playerId, result)
        }.copy()
    }

    private fun begin(
        playerId: UUID, target: RankId, price: Long, generation: Long, allowDebit: Boolean,
    ): CompletableFuture<PromotionResult> = rankState.load(playerId).thenCompose { state ->
        val from = (state as? RankState.Exact)?.rankId ?: return@thenCompose completed(PromotionResult.RankStateProblem(state))
        progress.load(playerId).thenCompose { profile ->
            val config = configuration()
            val next = config.catalog.next(from) ?: return@thenCompose completed(PromotionResult.TopRank)
            if (config.mode != PromotionMode.ACTIVE || next.id != target || next.priceCoins != price) {
                return@thenCompose completed(PromotionResult.StaleConfirmation)
            }
            val evaluation = config.evaluator.evaluate(from, profile.progress)
            if (evaluation.eligibility != RankEligibility.READY) return@thenCompose completed(PromotionResult.NotEligible(evaluation))
            promotions.prepare(playerId, from, target, price, generation, allowDebit).thenCompose { prepared ->
                when (prepared) {
                    is PromotionPrepareResult.Debit -> {
                        check(allowDebit) { "A grant-only confirmation cannot authorize a debit" }
                        debit(prepared.saga, profile.progress)
                    }
                    is PromotionPrepareResult.Ready -> recover(prepared.saga)
                    PromotionPrepareResult.Changed -> completed(PromotionResult.StaleConfirmation)
                    PromotionPrepareResult.Checking -> completed(PromotionResult.PaymentUncertain)
                }
            }
        }
    }

    private fun debit(saga: PromotionSaga, snapshot: ProgressSnapshot): CompletableFuture<PromotionResult> {
        val price = requireNotNull(saga.pendingPriceCoins)
        val claim = saga.debitClaim().claimId
        val payment = rankState.load(saga.playerId).handle { observed, error ->
            error == null && observed == RankState.Exact(saga.from)
        }.thenCompose { matches ->
            if (!matches) return@thenCompose completed(PromotionDebit.STALE)
            wallet.debit(saga.playerId, price, claim) {
                val config = configuration()
                val next = config.catalog.next(saga.from)
                config.mode == PromotionMode.ACTIVE && next?.id == saga.target && next.priceCoins == price &&
                    config.evaluator.evaluate(saga.from, snapshot).eligibility == RankEligibility.READY
            }
        }.thenCompose { result ->
            if (result == PromotionDebit.UNKNOWN) return@thenCompose completed(result)
            promotions.finishDebit(saga, paid = result == PromotionDebit.PAID).thenApply { committed ->
                if (committed) result else PromotionDebit.UNKNOWN
            }
        }.handle { result, error ->
            if (error != null || result == PromotionDebit.UNKNOWN) {
                logger.log(Level.WARNING, "Promotion debit needs reconciliation: player=${saga.playerId} rank=${saga.target} coins=$price generation=${saga.generation} claim=$claim", error)
                PromotionDebit.UNKNOWN
            } else result
        }
        return payment.thenCompose { result ->
            when (result) {
                PromotionDebit.PAID -> recover(saga.approved())
                PromotionDebit.INSUFFICIENT -> completed(PromotionResult.InsufficientFunds)
                PromotionDebit.STALE -> completed(PromotionResult.StaleConfirmation)
                PromotionDebit.UNKNOWN -> completed(PromotionResult.PaymentUncertain)
                PromotionDebit.UNAVAILABLE -> completed(PromotionResult.PaymentUnavailable)
            }
        }
    }

    private fun recover(saga: PromotionSaga): CompletableFuture<PromotionResult> {
        if (configuration().mode != PromotionMode.ACTIVE) return completed(PromotionResult.StaleConfirmation)
        if (saga.state == PromotionState.PAYMENT_PENDING) {
            return promotions.recoverDebit(saga).thenCompose { approved ->
                if (approved) recover(saga.approved()) else completed(PromotionResult.PaymentUncertain)
            }
        }
        return rankState.load(saga.playerId).thenCompose { state ->
            when (state) {
                RankState.Exact(saga.target) -> complete(saga, recovered = true)
                RankState.Exact(saga.from) -> apply(saga)
                else -> completed(PromotionResult.RankStateProblem(state))
            }
        }
    }

    private fun apply(saga: PromotionSaga): CompletableFuture<PromotionResult> =
        rankState.replaceExact(saga.playerId, saga.from, saga.target).thenCompose { result ->
            when {
                result == RankReplaceResult.APPLIED && saga.state == PromotionState.APPLIED -> complete(saga, recovered = true)
                result == RankReplaceResult.APPLIED -> promotions.transition(saga, saga.state, PromotionState.APPLIED).thenCompose { transitioned ->
                    if (!transitioned) completed(PromotionResult.Retryable)
                    else complete(saga.copy(state = PromotionState.APPLIED), recovered = false)
                }
                else -> rankState.load(saga.playerId).thenCompose { observed ->
                    if (observed == RankState.Exact(saga.target)) complete(saga, recovered = true)
                    else if (saga.state == PromotionState.RETRYABLE) completed(PromotionResult.Retryable)
                    else promotions.transition(saga, saga.state, PromotionState.RETRYABLE).thenApply { PromotionResult.Retryable }
                }
            }
        }

    private fun complete(saga: PromotionSaga, recovered: Boolean): CompletableFuture<PromotionResult> =
        promotions.transition(saga, saga.state, PromotionState.COMPLETED).thenApply { transitioned ->
            if (!transitioned) PromotionResult.Retryable
            else if (recovered) PromotionResult.Recovered(saga.target)
            else {
                celebrate(saga.playerId, saga.target)
                PromotionResult.Promoted(saga.target)
            }
        }

    private fun failure(player: UUID, error: Throwable): PromotionResult {
        logger.log(Level.WARNING, "Could not finish rank promotion for player=$player", error)
        return PromotionResult.Retryable
    }

    private fun recordResult(playerId: UUID, result: PromotionResult) {
        val rank = when (result) {
            is PromotionResult.Promoted -> result.rankId
            is PromotionResult.Recovered -> result.rankId
            else -> null
        }
        if (rank != null) {
            telemetry?.record(ProductEvent.PROMOTION_SUCCESS, ProductDimension("result:success"))
            ExternalArcProductTelemetryBridge.promotionSucceeded(playerId, rank.value)
        } else {
            val reason = when (result) {
                is PromotionResult.NotEligible -> "not_eligible"
                is PromotionResult.RankStateProblem -> "rank_state"
                PromotionResult.Busy -> "busy"
                PromotionResult.TopRank -> "top"
                PromotionResult.InsufficientFunds -> "insufficient_funds"
                PromotionResult.PaymentUncertain -> "payment_uncertain"
                PromotionResult.PaymentUnavailable -> "payment_unavailable"
                PromotionResult.StaleConfirmation -> "stale_confirmation"
                else -> "retryable"
            }
            telemetry?.record(ProductEvent.PROMOTION_BLOCKED, ProductDimension("result:$reason"))
        }
    }

    private fun <T> completed(value: T): CompletableFuture<T> = CompletableFuture.completedFuture(value)
}
