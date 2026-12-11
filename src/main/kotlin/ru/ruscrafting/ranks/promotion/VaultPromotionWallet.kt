package ru.ruscrafting.ranks.promotion

import net.milkbowl.vault.economy.Economy
import net.milkbowl.vault.economy.EconomyResponse
import org.bukkit.Server
import ru.arc.core.LifecycleTaskScope
import ru.ruscrafting.ranks.domain.MAX_RANK_PRICE_COINS
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.math.abs

enum class PromotionDebit { PAID, INSUFFICIENT, UNAVAILABLE, STALE, UNKNOWN }

interface PromotionWallet {
    fun balance(playerId: UUID): CompletableFuture<Double?>

    fun debit(playerId: UUID, priceCoins: Long, claimId: UUID, stillValid: () -> Boolean): CompletableFuture<PromotionDebit>
}

class VaultPromotionWallet internal constructor(
    private val server: Server,
    private val tasks: LifecycleTaskScope,
    private val worker: Executor,
    private val redisCurrency: (Economy) -> RedisCurrency?,
) : PromotionWallet {
    constructor(server: Server, tasks: LifecycleTaskScope, worker: Executor) : this(server, tasks, worker, RedisCurrency::forProvider)

    override fun balance(playerId: UUID): CompletableFuture<Double?> {
        val token = token() ?: return CompletableFuture.completedFuture(null)
        return confirmedAccount(playerId, token).thenApply { it?.before }.exceptionally { null }
    }

    override fun debit(
        playerId: UUID, priceCoins: Long, claimId: UUID, stillValid: () -> Boolean,
    ): CompletableFuture<PromotionDebit> {
        require(priceCoins in 1..MAX_RANK_PRICE_COINS)
        val entered = AtomicBoolean()
        val amount = priceCoins.toDouble()
        val token = token() ?: return CompletableFuture.completedFuture(PromotionDebit.UNAVAILABLE)
        return confirmedAccount(playerId, token).thenCompose { account ->
            if (account == null) return@thenCompose CompletableFuture.completedFuture(PromotionDebit.UNAVAILABLE)
            val redis = account.redis
            tasks.callSync(token) {
                if (!stillValid()) return@callSync PromotionDebit.STALE
                val player = server.getPlayer(playerId) ?: return@callSync PromotionDebit.UNAVAILABLE
                if (!player.hasPermission("arcranks.rankup")) return@callSync PromotionDebit.STALE
                val economy = account.economy
                if (provider() !== economy || redis?.acceptsQuotedPrice() == false) return@callSync PromotionDebit.UNAVAILABLE
                val balance = economy.getBalance(player)
                if (!sameBalance(balance, account.before)) return@callSync PromotionDebit.UNAVAILABLE
                if (balance < amount) return@callSync PromotionDebit.INSUFFICIENT
                entered.set(true)
                val response = if (redis == null) economy.withdrawPlayer(player, amount)
                    else redis.withdraw(playerId, player.name, amount, "arc-rank:$claimId")
                val after = economy.getBalance(player)
                when {
                    !response.transactionSuccess() && sameBalance(after, balance) -> PromotionDebit.UNAVAILABLE
                    response.transactionSuccess() && response.amount == amount && sameBalance(after, balance - amount) -> PromotionDebit.PAID
                    else -> PromotionDebit.UNKNOWN
                }
            }.thenCompose finish@{ result ->
                // RedisEconomy returns success after its local cache write, before the queued Redis write.
                if (redis == null || !entered.get() || result == PromotionDebit.UNKNOWN) return@finish CompletableFuture.completedFuture(result)
                CompletableFuture.supplyAsync({
                    val expected = if (result == PromotionDebit.PAID) account.before - amount else account.before
                    repeat(10) { attempt ->
                        if (sameBalance(expected, redis.persisted(playerId))) return@supplyAsync result
                        if (attempt < 9) Thread.sleep(25)
                    }
                    PromotionDebit.UNKNOWN
                }, worker)
            }
        }.exceptionally { failure ->
            if (entered.get()) {
                Logger.getLogger(javaClass.name).log(Level.WARNING,
                    "Unconfirmed Vault debit player=$playerId coins=$priceCoins claim=$claimId", failure)
                PromotionDebit.UNKNOWN
            } else PromotionDebit.UNAVAILABLE
        }
    }

    private fun confirmedAccount(playerId: UUID, token: LifecycleTaskScope.Token): CompletableFuture<Account?> =
        tasks.callSync(token) {
            val player = server.getPlayer(playerId) ?: return@callSync null
            val economy = provider() ?: return@callSync null
            val redis = redisCurrency(economy)
            if (redis != null && !redis.acceptsQuotedPrice()) return@callSync null
            val before = economy.getBalance(player)
            if (!sameBalance(before, before)) null else Account(economy, before, redis)
        }.thenCompose { account ->
            if (account == null || account.redis == null) CompletableFuture.completedFuture(account)
            else CompletableFuture.supplyAsync({ account.takeIf { sameBalance(it.before, account.redis.persisted(playerId)) } }, worker)
        }

    private fun token() = try { tasks.token() } catch (_: IllegalStateException) { null }

    private fun provider(): Economy? = server.servicesManager.getRegistration(Economy::class.java)
        ?.provider?.takeIf(Economy::isEnabled)

    private data class Account(val economy: Economy, val before: Double, val redis: RedisCurrency?)

    private fun sameBalance(expected: Double, observed: Double?): Boolean {
        if (observed == null || !expected.isFinite() || !observed.isFinite() || expected < 0 || observed < 0) return false
        val tolerance = maxOf(0.00000001, Math.ulp(maxOf(expected, observed)) * 4)
        return tolerance < 0.001 && abs(expected - observed) <= tolerance
    }

    /** RedisEconomy 4.5 UUID API. Resolve its optional implementation from the registered Vault service. */
    internal class RedisCurrency(private val provider: Economy, type: Class<*>) {
        private val name = type.getMethod("getCurrencyName")
        private val tax = type.getMethod("getTransactionTax")
        private val taxOnlyPay = type.getMethod("isTaxOnlyPay")
        private val read = type.getMethod("getAccountRedis", UUID::class.java)
        private val withdraw = type.getMethod("withdrawPlayer", UUID::class.java, String::class.java, Double::class.javaPrimitiveType, String::class.java)

        fun acceptsQuotedPrice() = name.invoke(provider) == "vault" && (taxOnlyPay.invoke(provider) == true || tax.invoke(provider) == 0.0)

        fun persisted(player: UUID): Double? = (read.invoke(provider, player) as CompletionStage<*>)
            .toCompletableFuture().get(1, TimeUnit.SECONDS) as? Double

        fun withdraw(player: UUID, name: String, amount: Double, reason: String) =
            withdraw.invoke(provider, player, name, amount, reason) as EconomyResponse

        companion object {
            fun forProvider(provider: Economy): RedisCurrency? {
                val type = generateSequence<Class<*>>(provider.javaClass) { it.superclass }
                    .firstOrNull { it.name == "dev.unnm3d.rediseconomy.currency.Currency" } ?: return null
                return RedisCurrency(provider, type)
            }
        }
    }
}
