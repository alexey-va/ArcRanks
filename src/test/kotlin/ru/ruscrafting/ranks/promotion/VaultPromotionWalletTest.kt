package ru.ruscrafting.ranks.promotion

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.milkbowl.vault.economy.Economy
import net.milkbowl.vault.economy.EconomyResponse
import org.bukkit.Server
import org.bukkit.entity.Player
import org.bukkit.plugin.RegisteredServiceProvider
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.TestTaskScheduler
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

class VaultPromotionWalletTest : StringSpec({
    "only the confirmed whole-coin amount is withdrawn, with a valid resulting balance" {
        val f = WalletFixture()
        f.coins = 101.75
        f.balance() shouldBe 101.75
        f.withdraw() shouldBe PromotionDebit.PAID
        f.coins shouldBe 1.75
        verify(exactly = 1) { f.economy.withdrawPlayer(f.player, 100.0) }
    }

    "unregistered economy, missing online player, stale quote and insufficient coins call no provider mutation" {
        val f = WalletFixture()
        f.coins = 99.99
        f.withdraw() shouldBe PromotionDebit.INSUFFICIENT
        f.coins = 100.0
        f.withdraw { false } shouldBe PromotionDebit.STALE
        f.online = false
        f.withdraw() shouldBe PromotionDebit.UNAVAILABLE
        f.online = true
        f.registered = false
        f.balance() shouldBe null
        f.withdraw() shouldBe PromotionDebit.UNAVAILABLE
        verify(exactly = 0) { f.economy.withdrawPlayer(any<Player>(), any<Double>()) }
    }

    "provider exception, incorrect amount or a rejection after mutation is ambiguous" {
        val f = WalletFixture()
        every { f.economy.withdrawPlayer(f.player, 100.0) } throws IllegalStateException("unknown provider outcome")
        f.withdraw() shouldBe PromotionDebit.UNKNOWN
        every { f.economy.withdrawPlayer(f.player, 100.0) } answers {
            f.coins -= 1.0; EconomyResponse(1.0, f.coins, EconomyResponse.ResponseType.SUCCESS, null)
        }
        f.withdraw() shouldBe PromotionDebit.UNKNOWN
        f.coins = 100.0
        every { f.economy.withdrawPlayer(f.player, 100.0) } answers {
            f.coins = 0.0; EconomyResponse(0.0, 0.0, EconomyResponse.ResponseType.FAILURE, "refused")
        }
        f.withdraw() shouldBe PromotionDebit.UNKNOWN
    }

    "cancelling a queued Paper debit is safe to retry" {
        val f = WalletFixture()
        val debit = f.wallet.debit(f.id, 100, f.claim) { true }
        f.scope.close()
        debit.join() shouldBe PromotionDebit.UNAVAILABLE
        verify(exactly = 0) { f.economy.withdrawPlayer(any<Player>(), any<Double>()) }
    }

    "Redis checks persistence, cached money, tax and passes the UUID, player name, exact price and unique reason" {
        val f = WalletFixture(useRedis = true)
        f.redis.persisted = 90.0
        f.balance() shouldBe null
        f.withdraw() shouldBe PromotionDebit.UNAVAILABLE
        f.redis.persisted = 100.0
        f.redis.tax = 0.1
        f.balance() shouldBe null
        f.withdraw() shouldBe PromotionDebit.UNAVAILABLE
        f.redis.calls shouldBe emptyList()
        f.redis.tax = 0.0
        f.balance() shouldBe 100.0
        f.withdraw() shouldBe PromotionDebit.PAID
        f.redis.calls shouldBe listOf(listOf(f.id, "rank-test", 100.0, "arc-rank:${f.claim}"))
        f.redis.persisted shouldBe 0.0
        verify(exactly = 0) { f.economy.withdrawPlayer(f.player, any<Double>()) }
    }

    "Redis success without durable deduction remains under reconciliation" {
        val f = WalletFixture(useRedis = true)
        f.redis.persistDebit = false
        f.withdraw() shouldBe PromotionDebit.UNKNOWN
        f.redis.calls.size shouldBe 1
        f.coins shouldBe 0.0
        f.redis.persisted shouldBe 100.0
    }
})

private class WalletFixture(useRedis: Boolean = false) {
    val id: UUID = UUID.randomUUID()
    val claim: UUID = UUID.randomUUID()
    var coins = 100.0
    var online = true
    var registered = true
    val player: Player = mockk {
        every { name } returns "rank-test"
        every { hasPermission("arcranks.rankup") } returns true
    }
    val economy: Economy = mockk {
        every { isEnabled } returns true
        every { getBalance(player) } answers { coins }
        every { withdrawPlayer(this@WalletFixture.player, 100.0) } answers {
            coins -= 100.0
            EconomyResponse(100.0, coins, EconomyResponse.ResponseType.SUCCESS, null)
        }
    }
    val redis = TestRedisCurrency(economy) { coins -= it }
    private val registration: RegisteredServiceProvider<Economy> = mockk {
        every { provider } returns if (useRedis) redis else economy
    }
    private val server: Server = mockk {
        every { getPlayer(id) } answers { if (online) player else null }
        every { servicesManager.getRegistration(Economy::class.java) } answers { if (registered) registration else null }
    }
    private val scheduler = TestTaskScheduler()
    val scope = LifecycleTaskScope(scheduler)
    val wallet = if (useRedis) VaultPromotionWallet(server, scope, Executor(Runnable::run)) {
        VaultPromotionWallet.RedisCurrency(it, TestRedisCurrency::class.java)
    } else VaultPromotionWallet(server, scope, Executor(Runnable::run))

    fun balance(): Double? = drain(wallet.balance(id))
    fun withdraw(valid: () -> Boolean = { true }) = drain(wallet.debit(id, 100, claim, valid))

    private fun <T> drain(future: CompletableFuture<T>): T {
        repeat(5) { scheduler.executeImmediate() }
        check(future.isDone)
        return future.join()
    }
}

/** Matches the optional public RedisEconomy 4.5 UUID API without loading a server plugin in unit tests. */
class TestRedisCurrency(delegate: Economy, private val charge: (Double) -> Unit) : Economy by delegate {
    var persisted = 100.0
    var persistDebit = true
    var tax = 0.0
    val calls = mutableListOf<List<Any>>()
    fun getCurrencyName() = "vault"
    fun getTransactionTax() = tax
    fun isTaxOnlyPay() = false
    fun getAccountRedis(player: UUID): CompletableFuture<Double> = CompletableFuture.completedFuture(persisted)
    fun withdrawPlayer(player: UUID, name: String, coins: Double, reason: String): EconomyResponse {
        calls += listOf(player, name, coins, reason)
        charge(coins)
        if (persistDebit) persisted -= coins
        return EconomyResponse(coins, persisted, EconomyResponse.ResponseType.SUCCESS, null)
    }
}
