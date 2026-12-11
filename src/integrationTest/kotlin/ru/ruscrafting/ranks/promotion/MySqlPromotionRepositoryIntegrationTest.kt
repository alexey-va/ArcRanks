package ru.ruscrafting.ranks.promotion

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import ru.arc.sql.MySqlMigrator
import ru.arc.sql.SqlConnectionConfig
import ru.arc.sql.SqlRuntime
import ru.arc.sql.SqlSslMode
import ru.arc.testing.containers.MySqlTestService
import ru.arc.testing.containers.MySqlTestSettings
import ru.ruscrafting.ranks.domain.RankId
import ru.ruscrafting.ranks.storage.RankMigrations
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

class MySqlPromotionRepositoryIntegrationTest : StringSpec({
    "paid generations serialize nodes and fence old writers, while in-flight legacy grants still finish" {
        MySqlTestService.start(MySqlTestSettings(database = "arc_ranks_saga_test")).use { mysql ->
            val endpoint = mysql.endpoint
            SqlRuntime.create(
                SqlConnectionConfig(endpoint.host, endpoint.port, endpoint.database, endpoint.username, endpoint.password,
                    sslMode = SqlSslMode.DISABLED, minimumIdle = 0, maximumPoolSize = 4),
                "arc-ranks-saga-test",
            ).use { runtime ->
                val from = RankId("settler")
                val target = RankId("peasant")
                val next = RankId("citizen")
                val legacy = UUID.randomUUID()
                runtime.executor.submit { MySqlMigrator(runtime.dataSource, "arc_ranks").migrate(RankMigrations.ALL.filter { it.version <= 21 }) }.join()
                runtime.executor.transaction { oldPrepare(it, legacy) }.join()

                val repo = MySqlPromotionRepository(runtime)
                repo.initialize().join()
                repo.initialize().join()
                val old = repo.current(legacy).join()!!
                old.state shouldBe PromotionState.PREPARED
                repo.paymentStatus(legacy, target).join() shouldBe PromotionPaymentStatus.AUTHORIZED
                // v21 recovery uses its original, five-column history insert.
                runtime.executor.transaction { c ->
                    c.prepareStatement("UPDATE arc_ranks_promotion_state SET state='COMPLETED' WHERE player_uuid=?").use {
                        it.setString(1, legacy.toString())
                        it.executeUpdate() shouldBe 1
                    }
                    oldHistory(c, legacy, "COMPLETED")
                }.join()

                val player = UUID.randomUUID()
                shouldThrow<CompletionException> { runtime.executor.transaction { oldPrepare(it, player) }.join() }
                repo.current(player).join() shouldBe null
                repo.paymentStatus(player, target).join() shouldBe PromotionPaymentStatus.DUE

                val otherServer = MySqlPromotionRepository(runtime)
                repo.prepare(player, from, target, 100, 0, allowDebit = false).join() shouldBe PromotionPrepareResult.Changed
                repo.paymentStatus(player, target).join() shouldBe PromotionPaymentStatus.DUE
                val attempts = listOf(repo.prepare(player, from, target, 100, 0, allowDebit = true), otherServer.prepare(player, from, target, 100, 0, allowDebit = true))
                CompletableFuture.allOf(*attempts.toTypedArray()).join()
                val outcomes = attempts.map { it.join() }
                outcomes.count { it == PromotionPrepareResult.Checking } shouldBe 1
                val debit = outcomes.filterIsInstance<PromotionPrepareResult.Debit>().single().saga
                debit.pendingPriceCoins shouldBe 100
                otherServer.prepare(player, from, next, 200, 0, allowDebit = true).join() shouldBe PromotionPrepareResult.Changed
                repo.paymentStatus(player, target).join() shouldBe PromotionPaymentStatus.CHECKING
                repo.recoverDebit(debit).join() shouldBe false
                // v21 sees a closed grant. Its attempted generation rollover hits the v22 history fence
                // and rolls back, even while the provider on the new server is still processing payment.
                runtime.executor.read { c -> rawState(c, player) }.join() shouldBe "COMPLETED"
                shouldThrow<CompletionException> {
                    runtime.executor.transaction { c ->
                        c.prepareStatement("UPDATE arc_ranks_promotion_state SET generation=generation+1, state='PREPARED' WHERE player_uuid=? AND state='COMPLETED'").use {
                            it.setString(1, player.toString()); it.executeUpdate() shouldBe 1
                        }
                        oldHistory(c, player, "PREPARED")
                    }.join()
                }
                repo.current(player).join() shouldBe debit

                repo.finishDebit(debit, paid = true).join() shouldBe true
                repo.finishDebit(debit, paid = false).join() shouldBe false
                val approved = repo.current(player).join()!!
                approved shouldBe debit.copy(state = PromotionState.PREPARED, pendingPriceCoins = null)
                repo.paymentStatus(player, target).join() shouldBe PromotionPaymentStatus.AUTHORIZED
                repo.transition(approved, PromotionState.PREPARED, PromotionState.RETRYABLE).join() shouldBe true
                repo.transition(approved, PromotionState.PREPARED, PromotionState.COMPLETED).join() shouldBe false
                repo.transition(approved.copy(state = PromotionState.RETRYABLE), PromotionState.RETRYABLE, PromotionState.COMPLETED).join() shouldBe true
                repo.prepare(player, from, target, 120, 0, allowDebit = true).join() shouldBe PromotionPrepareResult.Changed
                // Staff later reset the LuckPerms rank. An old-price receipt authorizes a fresh grant without a fresh charge.
                val reclaim = repo.prepare(player, from, target, 120, debit.generation, allowDebit = false).join() as PromotionPrepareResult.Ready
                reclaim.saga.generation shouldBe 2
                repo.transition(reclaim.saga, PromotionState.PREPARED, PromotionState.COMPLETED).join() shouldBe true

                val declined = (repo.prepare(player, target, next, 200, 2, allowDebit = true).join() as PromotionPrepareResult.Debit).saga
                repo.finishDebit(declined, paid = false).join() shouldBe true
                repo.paymentStatus(player, next).join() shouldBe PromotionPaymentStatus.DUE
                val later = (repo.prepare(player, target, next, 250, 3, allowDebit = true).join() as PromotionPrepareResult.Debit).saga
                repo.finishDebit(declined, paid = true).join() shouldBe false
                repo.recoverDebit(later).join() shouldBe false

                // Administrative reconciliation records the exact known debit. Normal recovery admits
                // the original generation without re-entering the money provider.
                runtime.executor.transaction { c ->
                    c.prepareStatement("""UPDATE arc_one_time_uses SET status='COMMITTED', committed_at=CURRENT_TIMESTAMP(3)
                        WHERE purpose='rank_promotion' AND claimant_id=UNHEX(REPLACE(?, '-', '')) AND claim_scope=? AND status='CLAIMED'""").use {
                        it.setString(1, player.toString())
                        it.setString(2, "citizen.250")
                        it.executeUpdate() shouldBe 1
                    }
                }.join()
                repo.recoverDebit(later).join() shouldBe true
                repo.current(player).join() shouldBe later.copy(state = PromotionState.PREPARED, pendingPriceCoins = null)
            }
        }
    }
})

/** Exact v21 writer shape. Both statements commit before any LuckPerms call in that version. */
private fun oldPrepare(c: Connection, player: UUID) {
    c.prepareStatement("""INSERT IGNORE INTO arc_ranks_promotion_state (player_uuid, generation, from_rank, target_rank, state)
        VALUES (?, 1, 'settler', 'peasant', 'PREPARED')""").use {
        it.setString(1, player.toString())
        it.executeUpdate() shouldBe 1
    }
    oldHistory(c, player, "PREPARED")
}

private fun oldHistory(c: Connection, player: UUID, state: String) {
    c.prepareStatement("""INSERT INTO arc_ranks_promotion_history (player_uuid, generation, from_rank, target_rank, state)
        VALUES (?, 1, 'settler', 'peasant', ?)""").use {
        it.setString(1, player.toString())
        it.setString(2, state)
        it.executeUpdate() shouldBe 1
    }
}

private fun rawState(c: Connection, player: UUID): String =
    c.prepareStatement("SELECT state FROM arc_ranks_promotion_state WHERE player_uuid=?").use {
        it.setString(1, player.toString())
        it.executeQuery().use { rows -> check(rows.next()); rows.getString(1) }
    }
