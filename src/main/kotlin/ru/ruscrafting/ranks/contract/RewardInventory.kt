package ru.ruscrafting.ranks.contract

import net.william278.husksync.api.BukkitHuskSyncAPI
import net.william278.husksync.event.BukkitSyncCompleteEvent
import net.william278.husksync.user.BukkitUser
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.Plugin
import java.util.Collections
import java.util.IdentityHashMap

enum class RewardInventoryState { READY, SYNCING, UNAVAILABLE }

/** On a transfer HuskSync replaces the inventory that Paper exposes at join. */
internal class RewardInventory(plugin: Plugin) {
    private val server = plugin.server
    private val owner = server.pluginManager.getPlugin("HuskSync")
    private val joining = Collections.newSetFromMap(IdentityHashMap<Player, Boolean>())
    private var warned = false
    private var installed = false

    init {
        if (owner != null) {
            try {
                server.pluginManager.registerEvents(SyncEvents(joining), plugin)
                installed = true
            } catch (failure: LinkageError) {
                unavailable(failure)
            } catch (failure: RuntimeException) {
                unavailable(failure)
            }
        }
    }

    fun state(player: Player): RewardInventoryState {
        if (server.getPlayer(player.uniqueId) !== player) return RewardInventoryState.UNAVAILABLE
        if (server.pluginManager.getPlugin("HuskSync") !== owner) return RewardInventoryState.UNAVAILABLE
        if (owner == null) return RewardInventoryState.READY
        if (!installed || !owner.isEnabled) return RewardInventoryState.UNAVAILABLE
        if (player in joining) return RewardInventoryState.SYNCING
        return try {
            HuskSyncInventory.state(owner, player).also { warned = false }
        } catch (failure: LinkageError) {
            unavailable(failure)
        } catch (failure: RuntimeException) {
            unavailable(failure)
        }
    }

    private fun unavailable(failure: Throwable): RewardInventoryState {
        if (!warned) {
            warned = true
            server.logger.warning("[ArcRanks] Cannot check HuskSync inventory lock, physical rewards deferred (${failure.javaClass.simpleName})")
        }
        return RewardInventoryState.UNAVAILABLE
    }

    // An earlier disconnect can unlock the same UUID. Wait for this Player's own snapshot.
    internal class SyncEvents(private val joining: MutableSet<Player>) : Listener {
        @EventHandler(priority = EventPriority.LOWEST)
        fun join(event: PlayerJoinEvent) { joining.add(event.player) }

        @EventHandler(priority = EventPriority.MONITOR)
        fun complete(event: BukkitSyncCompleteEvent) { joining.remove((event.user as BukkitUser).player) }

        @EventHandler(priority = EventPriority.MONITOR)
        fun quit(event: PlayerQuitEvent) { joining.remove(event.player) }
    }

    // Completion fires before the lock is released. Also check players online at plugin startup.
    private object HuskSyncInventory {
        fun state(owner: Plugin, player: Player): RewardInventoryState {
            val api = BukkitHuskSyncAPI.getInstance()
            check(api.plugin === owner)
            val user = api.getUser(player)
            return when {
                user.player !== player || user.hasDisconnected() -> RewardInventoryState.UNAVAILABLE
                user.isLocked -> RewardInventoryState.SYNCING
                else -> RewardInventoryState.READY
            }
        }
    }
}
