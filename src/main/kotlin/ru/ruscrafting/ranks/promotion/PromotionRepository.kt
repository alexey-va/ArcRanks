package ru.ruscrafting.ranks.promotion

import ru.arc.onetime.OneTimeUseClaimRequest
import ru.arc.onetime.OneTimeUseFingerprint
import ru.arc.onetime.OneTimeUseIdentity
import ru.arc.onetime.OneTimeUseScope
import ru.ruscrafting.ranks.domain.RankId
import java.util.UUID
import java.util.concurrent.CompletableFuture

enum class PromotionState { PAYMENT_PENDING, PREPARED, APPLIED, RETRYABLE, COMPLETED }

enum class PromotionPaymentStatus { DUE, AUTHORIZED, CHECKING }

data class PromotionSaga(
    val playerId: UUID,
    val generation: Long,
    val from: RankId,
    val target: RankId,
    val state: PromotionState,
    val pendingPriceCoins: Long? = null,
) {
    internal fun approved() = copy(state = PromotionState.PREPARED, pendingPriceCoins = null)

    internal fun debitClaim() = OneTimeUseClaimRequest(
        promotionReceipt(playerId, target),
        UUID.nameUUIDFromBytes("arc-ranks:debit:$playerId:$generation".toByteArray(Charsets.UTF_8)),
        playerId,
        OneTimeUseScope.parse("${target.value}.${requireNotNull(pendingPriceCoins)}"),
    )
}

// A paid target stays paid if staff later remove it. Only a fresh generation can attempt a debit.
internal fun promotionReceipt(player: UUID, target: RankId) = OneTimeUseIdentity(
    UUID.nameUUIDFromBytes("arc-ranks:rank:$player:${target.value}".toByteArray(Charsets.UTF_8)),
    OneTimeUseFingerprint.sha256Fields("rank_promotion_v1", player.toString(), target.value),
)

sealed interface PromotionPrepareResult {
    data class Debit(val saga: PromotionSaga) : PromotionPrepareResult
    data class Ready(val saga: PromotionSaga) : PromotionPrepareResult
    data object Changed : PromotionPrepareResult
    data object Checking : PromotionPrepareResult
}

interface PromotionRepository {
    fun current(playerId: UUID): CompletableFuture<PromotionSaga?>

    fun paymentStatus(playerId: UUID, target: RankId): CompletableFuture<PromotionPaymentStatus>

    fun prepare(
        playerId: UUID, from: RankId, target: RankId, priceCoins: Long, observedGeneration: Long, allowDebit: Boolean,
    ): CompletableFuture<PromotionPrepareResult>

    fun finishDebit(saga: PromotionSaga, paid: Boolean): CompletableFuture<Boolean>

    fun recoverDebit(saga: PromotionSaga): CompletableFuture<Boolean>

    fun transition(saga: PromotionSaga, expected: PromotionState, target: PromotionState): CompletableFuture<Boolean>
}
