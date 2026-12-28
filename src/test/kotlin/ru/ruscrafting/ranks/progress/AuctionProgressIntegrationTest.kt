package ru.ruscrafting.ranks.progress

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.bukkit.event.Event
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import java.math.BigDecimal
import java.util.UUID

class AuctionProgressIntegrationTest : StringSpec({
    "opening the auction on the shared handler list never reaches the sale decoder" {
        val listener = object : Listener {}
        val handlers = HandlerList()
        val opened = object : Event() {
            override fun getHandlers() = handlers
        }
        val removed = FakeAuctionEvent(
            FakeAuctionItem(42, UUID.randomUUID(), UUID.randomUUID(), BigDecimal.TEN, FakeStatus.PURCHASED),
            handlers,
        )
        val decoded = mutableListOf<AuctionSaleProgress?>()
        val executor = auctionRemovalExecutor(FakeAuctionEvent::class.java) {
            decoded += decodeAuctionSale(it, maximumProgress = 100_000)
        }

        executor.execute(listener, opened)
        decoded.size shouldBe 0
        executor.execute(listener, removed)
        decoded shouldBe listOf(AuctionSaleProgress(42, removed.item.sellerUniqueId, removed.item.buyerUniqueId, 10))
    }

    "completed auction sales credit both identities using capped whole-price progress" {
        val seller = UUID.randomUUID()
        val buyer = UUID.randomUUID()

        decodeAuctionSale(
            FakeAuctionEvent(FakeAuctionItem(42, seller, buyer, BigDecimal("125000.99"), FakeStatus.PURCHASED)),
            maximumProgress = 100_000,
        ) shouldBe AuctionSaleProgress(42, seller, buyer, 100_000)
    }

    "non-purchased and zero-price removals do not create trade progress" {
        val seller = UUID.randomUUID()
        val buyer = UUID.randomUUID()

        decodeAuctionSale(
            FakeAuctionEvent(FakeAuctionItem(1, seller, buyer, BigDecimal.TEN, FakeStatus.REMOVED)),
            maximumProgress = 100_000,
        ) shouldBe null
        decodeAuctionSale(
            FakeAuctionEvent(FakeAuctionItem(2, seller, buyer, BigDecimal.ZERO, FakeStatus.PURCHASED)),
            maximumProgress = 100_000,
        ) shouldBe null
        decodeAuctionSale(
            FakeAuctionEvent(FakeAuctionItem(3, seller, seller, BigDecimal.TEN, FakeStatus.PURCHASED)),
            maximumProgress = 100_000,
        ) shouldBe null
    }
})

class FakeAuctionEvent(val item: FakeAuctionItem, private val sharedHandlers: HandlerList = HandlerList()) : Event() {
    override fun getHandlers() = sharedHandlers
}

data class FakeAuctionItem(
    val id: Int,
    val sellerUniqueId: UUID,
    val buyerUniqueId: UUID,
    val price: BigDecimal,
    val status: FakeStatus,
)

enum class FakeStatus { PURCHASED, REMOVED }
