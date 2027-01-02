package ru.ruscrafting.ranks.contract

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.just
import io.mockk.Runs
import io.mockk.slot
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import net.william278.husksync.HuskSync
import net.william278.husksync.api.BukkitHuskSyncAPI
import net.william278.husksync.event.BukkitSyncCompleteEvent
import net.william278.husksync.user.BukkitUser
import org.bukkit.Server
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.logging.Logger

class RewardInventoryTest : StringSpec({
    "HuskSync must own an unlocked inventory for the exact online session" {
        val server = mockk<Server>()
        val plugin = mockk<Plugin>()
        every { plugin.server } returns server
        val player = mockk<Player>()
        val id = UUID.randomUUID()
        every { player.uniqueId } returns id
        every { server.getPlayer(id) } returns player
        every { server.logger } returns Logger.getAnonymousLogger()
        every { server.pluginManager.getPlugin("HuskSync") } returns null
        RewardInventory(plugin).state(player) shouldBe RewardInventoryState.READY

        val owner = mockk<Plugin>(moreInterfaces = arrayOf(HuskSync::class))
        every { server.pluginManager.getPlugin("HuskSync") } returns owner
        val listener = slot<RewardInventory.SyncEvents>()
        every { server.pluginManager.registerEvents(capture(listener), plugin) } just Runs
        val inventory = RewardInventory(plugin)
        every { owner.isEnabled } returns true
        val api = mockk<BukkitHuskSyncAPI>()
        val user = mockk<BukkitUser>()
        every { api.plugin } returns (owner as HuskSync)
        every { api.getUser(player) } returns user
        every { user.player } returns player
        every { user.hasDisconnected() } returns false
        every { user.isLocked } returns true
        mockkStatic(BukkitHuskSyncAPI::class)
        try {
            every { BukkitHuskSyncAPI.getInstance() } returns api
            inventory.state(player) shouldBe RewardInventoryState.SYNCING
            every { user.isLocked } returns false
            inventory.state(player) shouldBe RewardInventoryState.READY

            val join = mockk<PlayerJoinEvent>()
            every { join.player } returns player
            listener.captured.join(join)
            // An old session may clear the UUID lock and subsequently report its own completion.
            inventory.state(player) shouldBe RewardInventoryState.SYNCING
            val completed = mockk<BukkitSyncCompleteEvent>()
            every { completed.user } returns user
            val previous = mockk<Player>()
            every { previous.uniqueId } returns id
            every { user.player } returns previous
            listener.captured.complete(completed)
            inventory.state(player) shouldBe RewardInventoryState.SYNCING
            every { user.player } returns player
            every { user.isLocked } returns true
            listener.captured.complete(completed)
            inventory.state(player) shouldBe RewardInventoryState.SYNCING
            every { user.isLocked } returns false
            inventory.state(player) shouldBe RewardInventoryState.READY
            every { user.hasDisconnected() } returns true
            inventory.state(player) shouldBe RewardInventoryState.UNAVAILABLE
            every { api.getUser(player) } throws IllegalStateException("reloading")
            inventory.state(player) shouldBe RewardInventoryState.UNAVAILABLE
            every { server.getPlayer(id) } returns previous
            inventory.state(player) shouldBe RewardInventoryState.UNAVAILABLE
        } finally {
            unmockkStatic(BukkitHuskSyncAPI::class)
        }
    }
})
