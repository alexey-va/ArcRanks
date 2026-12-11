package ru.ruscrafting.ranks.promotion

import ru.arc.onetime.OneTimeUseClaim
import ru.arc.onetime.OneTimeUseClaimResult
import ru.arc.onetime.OneTimeUseCommitResult
import ru.arc.onetime.OneTimeUseReleaseResult
import ru.arc.sql.MySqlMigrator
import ru.arc.sql.SqlRuntime
import ru.arc.sql.onetime.MySqlOneTimeUsePartition
import ru.arc.sql.onetime.MySqlOneTimeUseStore
import ru.ruscrafting.ranks.domain.MAX_RANK_PRICE_COINS
import ru.ruscrafting.ranks.domain.RankId
import ru.ruscrafting.ranks.storage.RankMigrations
import java.sql.Connection
import java.sql.Types
import java.util.UUID
import java.util.concurrent.CompletableFuture

class MySqlPromotionRepository(private val runtime: SqlRuntime) : PromotionRepository {
    private val receipts = MySqlOneTimeUseStore(MySqlOneTimeUsePartition(PURPOSE))

    fun initialize(): CompletableFuture<Unit> = runtime.executor
        .submit { MySqlMigrator(runtime.dataSource, "arc_ranks").migrate(RankMigrations.ALL) }
        .thenApply { Unit }

    override fun current(playerId: UUID): CompletableFuture<PromotionSaga?> =
        runtime.executor.read { connection -> read(connection, playerId) }

    override fun paymentStatus(playerId: UUID, target: RankId): CompletableFuture<PromotionPaymentStatus> =
        runtime.executor.read { connection ->
            val saga = read(connection, playerId)
            if (saga?.target == target && saga.state !in setOf(PromotionState.COMPLETED, PromotionState.PAYMENT_PENDING)) {
                return@read PromotionPaymentStatus.AUTHORIZED
            }
            if (saga?.state == PromotionState.PAYMENT_PENDING && saga.target != target) return@read PromotionPaymentStatus.CHECKING
            val receipt = promotionReceipt(playerId, target)
            connection.prepareStatement(
                """SELECT `status` FROM `arc_one_time_uses`
                   WHERE `purpose` = ? AND `use_id` = UNHEX(REPLACE(?, '-', '')) AND `fingerprint` = ? AND `claimant_id` = UNHEX(REPLACE(?, '-', ''))""",
            ).use { statement ->
                statement.setString(1, PURPOSE)
                statement.setString(2, receipt.useId.toString())
                statement.setBytes(3, receipt.fingerprint.bytes())
                statement.setString(4, playerId.toString())
                statement.executeQuery().use { rows ->
                    when {
                        rows.next() -> if (rows.getString(1) == "COMMITTED") PromotionPaymentStatus.AUTHORIZED else PromotionPaymentStatus.CHECKING
                        saga?.target == target && saga.state == PromotionState.PAYMENT_PENDING -> PromotionPaymentStatus.CHECKING
                        else -> PromotionPaymentStatus.DUE
                    }
                }
            }
        }

    override fun prepare(
        playerId: UUID, from: RankId, target: RankId, priceCoins: Long, observedGeneration: Long, allowDebit: Boolean,
    ): CompletableFuture<PromotionPrepareResult> {
        require(priceCoins in 1..MAX_RANK_PRICE_COINS)
        return runtime.executor.transaction { connection ->
            // The same row serializes ALL target ranks for this player, including the first purchase on two servers.
            connection.prepareStatement(
                """INSERT INTO `arc_ranks_promotion_state` (`player_uuid`, `generation`, `from_rank`, `target_rank`, `state`)
                   VALUES (?, 0, ?, ?, 'COMPLETED') ON DUPLICATE KEY UPDATE `player_uuid` = `player_uuid`""",
            ).use { statement ->
                statement.setString(1, playerId.toString())
                statement.setString(2, from.value)
                statement.setString(3, from.value)
                statement.executeUpdate()
            }
            val existing = checkNotNull(read(connection, playerId, lock = true))
            if (existing.state != PromotionState.COMPLETED) {
                return@transaction when {
                    existing.from != from || existing.target != target -> PromotionPrepareResult.Changed
                    existing.state == PromotionState.PAYMENT_PENDING -> PromotionPrepareResult.Checking
                    else -> PromotionPrepareResult.Ready(existing)
                }
            }
            if (existing.generation != observedGeneration) return@transaction PromotionPrepareResult.Changed
            val pending = PromotionSaga(playerId, existing.generation + 1, from, target, PromotionState.PAYMENT_PENDING, priceCoins)
            when (val claim = receipts.claim(connection, pending.debitClaim())) {
                OneTimeUseClaimResult.AlreadyConsumed -> {
                    val approved = pending.approved()
                    write(connection, approved)
                    PromotionPrepareResult.Ready(approved)
                }
                is OneTimeUseClaimResult.Acquired -> {
                    check(claim.claim.newlyCreated) { "Unresolved debit on completed promotion generation" }
                    if (!allowDebit) {
                        // A legacy grant may already have finished on another server since the dialog opened.
                        check(receipts.release(connection, claim.claim) == OneTimeUseReleaseResult.RELEASED)
                        return@transaction PromotionPrepareResult.Changed
                    }
                    write(connection, pending)
                    PromotionPrepareResult.Debit(pending)
                }
                else -> PromotionPrepareResult.Checking
            }
        }
    }

    override fun finishDebit(saga: PromotionSaga, paid: Boolean): CompletableFuture<Boolean> =
        runtime.executor.transaction { connection ->
            require(saga.state == PromotionState.PAYMENT_PENDING)
            if (read(connection, saga.playerId, lock = true) != saga) return@transaction false
            val claim = OneTimeUseClaim.acquired(saga.debitClaim(), newlyCreated = false)
            if (paid) {
                check(receipts.commit(connection, claim) in setOf(OneTimeUseCommitResult.COMMITTED, OneTimeUseCommitResult.ALREADY_COMMITTED))
                write(connection, saga.approved())
            } else {
                check(receipts.release(connection, claim) == OneTimeUseReleaseResult.RELEASED)
                write(connection, saga.copy(state = PromotionState.COMPLETED, pendingPriceCoins = null))
            }
            true
        }

    // Only a positively reconciled COMMITTED receipt can resume an interrupted provider call.
    override fun recoverDebit(saga: PromotionSaga): CompletableFuture<Boolean> = runtime.executor.transaction { connection ->
        require(saga.state == PromotionState.PAYMENT_PENDING)
        if (read(connection, saga.playerId, lock = true) != saga) return@transaction false
        when (val claim = receipts.claim(connection, saga.debitClaim())) {
            OneTimeUseClaimResult.AlreadyConsumed -> {
                write(connection, saga.approved())
                true
            }
            is OneTimeUseClaimResult.Acquired -> {
                check(!claim.claim.newlyCreated) { "Pending promotion is missing its original debit claim" }
                false
            }
            else -> false
        }
    }

    override fun transition(
        saga: PromotionSaga, expected: PromotionState, target: PromotionState,
    ): CompletableFuture<Boolean> {
        require(when (expected) {
            PromotionState.PREPARED -> target in setOf(PromotionState.APPLIED, PromotionState.RETRYABLE, PromotionState.COMPLETED)
            PromotionState.APPLIED -> target in setOf(PromotionState.COMPLETED, PromotionState.RETRYABLE)
            PromotionState.RETRYABLE -> target in setOf(PromotionState.APPLIED, PromotionState.COMPLETED)
            else -> false
        }) { "Illegal promotion transition $expected -> $target" }
        return runtime.executor.transaction { connection ->
            val updated = connection.prepareStatement(
                """UPDATE `arc_ranks_promotion_state` SET `state` = ?
                   WHERE `player_uuid` = ? AND `generation` = ? AND `state` = ? AND `pending_price` IS NULL""",
            ).use { statement ->
                statement.setString(1, target.name)
                statement.setString(2, saga.playerId.toString())
                statement.setLong(3, saga.generation)
                statement.setString(4, expected.name)
                statement.executeUpdate() == 1
            }
            if (updated) appendHistory(connection, saga.copy(state = target))
            updated
        }
    }

    private fun read(connection: Connection, playerId: UUID, lock: Boolean = false): PromotionSaga? =
        connection.prepareStatement(
            """SELECT `generation`, `from_rank`, `target_rank`, `state`, `pending_price`
               FROM `arc_ranks_promotion_state` WHERE `player_uuid` = ?${if (lock) " FOR UPDATE" else ""}""",
        ).use { statement ->
            statement.setString(1, playerId.toString())
            statement.executeQuery().use { rows ->
                if (!rows.next()) return null
                val pendingPrice = rows.getLong("pending_price").takeUnless { rows.wasNull() }
                val state = PromotionState.valueOf(rows.getString("state"))
                check(pendingPrice == null || state == PromotionState.COMPLETED)
                PromotionSaga(
                    playerId, rows.getLong("generation"), RankId(rows.getString("from_rank")), RankId(rows.getString("target_rank")),
                    if (pendingPrice != null) PromotionState.PAYMENT_PENDING else state, pendingPrice,
                )
            }
        }

    /** Caller holds the player row lock. An unpaid reservation is invisible to v21's active-grant reader. */
    private fun write(connection: Connection, saga: PromotionSaga) {
        connection.prepareStatement(
            """UPDATE `arc_ranks_promotion_state` SET `generation` = ?, `from_rank` = ?, `target_rank` = ?, `state` = ?, `pending_price` = ?
               WHERE `player_uuid` = ?""",
        ).use { statement ->
            statement.setLong(1, saga.generation)
            statement.setString(2, saga.from.value)
            statement.setString(3, saga.target.value)
            statement.setString(4, if (saga.state == PromotionState.PAYMENT_PENDING) PromotionState.COMPLETED.name else saga.state.name)
            if (saga.pendingPriceCoins == null) statement.setNull(5, Types.BIGINT) else statement.setLong(5, saga.pendingPriceCoins)
            statement.setString(6, saga.playerId.toString())
            check(statement.executeUpdate() == 1) { "Promotion row disappeared while locked" }
        }
        // A failed debit closes only the reservation. It did not complete a rank grant.
        if (saga.state == PromotionState.PREPARED) appendHistory(connection, saga)
    }

    private fun appendHistory(connection: Connection, saga: PromotionSaga) {
        connection.prepareStatement(
            """INSERT INTO `arc_ranks_promotion_history` (`player_uuid`, `generation`, `from_rank`, `target_rank`, `state`, `terms_accepted`)
               VALUES (?, ?, ?, ?, ?, TRUE)""",
        ).use { statement ->
            statement.setString(1, saga.playerId.toString())
            statement.setLong(2, saga.generation)
            statement.setString(3, saga.from.value)
            statement.setString(4, saga.target.value)
            statement.setString(5, saga.state.name)
            statement.executeUpdate()
        }
    }

    private companion object {
        const val PURPOSE = "rank_promotion"
    }
}
