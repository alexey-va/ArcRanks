package ru.ruscrafting.ranks.contract

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.ServicePriority
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.ecia.api.CrateLocationService
import java.util.concurrent.CompletableFuture

class NativeCrateKeyRewardTest : StringSpec({
    val reward = ContractRewardComponent.CrateKey(2, "case_weekly")

    "Survival defers the claim and only a fresh Spawn attempt may give a completed template" {
        withKeyProvider { player, provider ->
            val template = ordinaryKey()
            template.editMeta {
                it.displayName(Component.text("Weekly key", NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false))
                it.persistentDataContainer.set(NamespacedKey("itemsadder", "id"), PersistentDataType.STRING, "weekly")
            }
            val pending = CompletableFuture<ItemStack>()
            every { provider.keyTemplateAsync("case_weekly") } returns pending
            NativeCrateKeyReward.apply(player, "survival", reward) shouldBe false
            verify(exactly = 0) { provider.keyTemplateAsync(any()) }

            NativeCrateKeyReward.apply(player, "spawn", reward) shouldBe false
            pending.complete(template)
            player.inventory.storageContents.filterNotNull() shouldBe emptyList()

            NativeCrateKeyReward.apply(player, "spawn", reward) shouldBe true
            verify(exactly = 2) { provider.keyTemplateAsync("case_weekly") }
            val delivered = player.inventory.storageContents.filterNotNull().single()
            delivered.amount shouldBe 2
            delivered.isSimilar(template) shouldBe true
            template.amount shouldBe 1
        }
    }

    "unregistered, failed, unavailable and invalid templates all leave the inventory untouched" {
        withKeyProvider { player, provider ->
            every { provider.keyTemplateAsync("case_weekly") } throws IllegalStateException("reloading")
            NativeCrateKeyReward.apply(player, "spawn", reward) shouldBe false
            every { provider.keyTemplateAsync("case_weekly") } returns CompletableFuture.failedFuture(IllegalStateException())
            NativeCrateKeyReward.apply(player, "spawn", reward) shouldBe false
            every { provider.keyTemplateAsync("case_weekly") } returns CompletableFuture.completedFuture(null)
            NativeCrateKeyReward.apply(player, "spawn", reward) shouldBe false
            val partialPeriodic = ordinaryKey().also { item ->
                item.editMeta { meta ->
                    meta.persistentDataContainer.set(NamespacedKey("ecia", "periodic_key_owner"), PersistentDataType.STRING, "owner")
                }
            }
            for (invalid in listOf(
                ItemStack(Material.TRIPWIRE_HOOK), ordinaryKey("case_daily"), ordinaryKey().also { it.amount = 2 }, partialPeriodic,
            )) {
                every { provider.keyTemplateAsync("case_weekly") } returns CompletableFuture.completedFuture(invalid)
                NativeCrateKeyReward.apply(player, "spawn", reward) shouldBe false
            }
            player.server.servicesManager.unregister(CrateLocationService::class.java, provider)
            NativeCrateKeyReward.apply(player, "spawn", reward) shouldBe false
            player.inventory.storageContents.filterNotNull() shouldBe emptyList()
        }
    }

    "a foreign service or a registration retired during lookup cannot supply a reward" {
        withKeyProvider { player, provider ->
            val services = player.server.servicesManager
            val type = CrateLocationService::class.java
            every { provider.keyTemplateAsync("case_weekly") } answers {
                services.unregister(type, provider)
                CompletableFuture.completedFuture(ordinaryKey())
            }
            NativeCrateKeyReward.apply(player, "spawn", reward) shouldBe false
            val other = mockk<org.bukkit.plugin.Plugin>()
            services.register(type, provider, other, ServicePriority.Normal)
            NativeCrateKeyReward.apply(player, "spawn", reward) shouldBe false
            verify(exactly = 1) { provider.keyTemplateAsync(any()) }
            player.inventory.storageContents.filterNotNull() shouldBe emptyList()
        }
    }

    "uncertain inventory mutation propagates for recovery" {
        withKeyProvider { online, provider ->
            val bag = mockk<PlayerInventory>()
            val player = mockk<Player>()
            every { player.isOnline } returns true
            every { player.server } returns online.server
            every { player.inventory } returns bag
            every { bag.storageContents } returns arrayOf(null)
            every { bag.maxStackSize } returns 64
            every { bag.addItem(any()) } throws IllegalStateException("partial mutation")
            every { provider.keyTemplateAsync("case_weekly") } returns
                CompletableFuture.completedFuture(ordinaryKey())
            shouldThrow<IllegalStateException> {
                NativeCrateKeyReward.apply(player, "spawn", reward)
            }.message shouldBe "partial mutation"
        }
    }

    val key = mockk<ItemStack> {
        every { amount } returns 2
        every { maxStackSize } returns 64
    }
    fun stack(amount: Int, similar: Boolean) = mockk<ItemStack> {
        every { type } returns Material.TRIPWIRE_HOOK
        every { this@mockk.amount } returns amount
        every { isSimilar(key) } returns similar
    }

    "full inventory defers the whole key reward without partial mutation" {
        NativeCrateKeyReward.canFit(arrayOf(stack(64, true), stack(1, false)), key, 64) shouldBe false
        NativeCrateKeyReward.canFit(arrayOf(stack(63, true), stack(1, false)), key, 64) shouldBe false
    }

    "matching native metadata or an empty slot can hold the full reward" {
        NativeCrateKeyReward.canFit(arrayOf(stack(62, true)), key, 64) shouldBe true
        NativeCrateKeyReward.canFit(arrayOf(null), key, 64) shouldBe true
        NativeCrateKeyReward.canFit(arrayOf(stack(62, false)), key, 64) shouldBe false
    }
})

private fun ordinaryKey(id: String = "case_weekly") = ItemStack(Material.TRIPWIRE_HOOK).apply {
    editMeta { it.persistentDataContainer.set(NamespacedKey("excellentcrates", "crate_key.id"), PersistentDataType.STRING, id) }
}

private fun withKeyProvider(test: (Player, CrateLocationService) -> Unit) = failOnUnsupportedMockBukkitOperation {
    MockBukkitTestRuntime.open().use { paper ->
        val plugin = paper.createSimplePlugin("ArcExcellentCrates")
        val provider = mockk<CrateLocationService>()
        paper.server.servicesManager.register(CrateLocationService::class.java, provider, plugin, ServicePriority.Normal)
        test(paper.addPlayer("QuestPlayer"), provider)
    }
}
