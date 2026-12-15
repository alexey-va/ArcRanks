package ru.ruscrafting.ranks.contract

import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import ru.ruscrafting.ecia.api.CrateLocationService

/** The shared reward claim stays pending until the player reaches the hub. */
internal object NativeCrateKeyReward {
    fun apply(player: Player, serverId: String, reward: ContractRewardComponent.CrateKey): Boolean {
        if (serverId != "spawn" || !player.isOnline) return false
        val owner = player.server.pluginManager.getPlugin("ArcExcellentCrates")?.takeIf { it.isEnabled } ?: return false
        val template = try {
            Class.forName("ru.ruscrafting.ecia.api.CrateLocationService", false, javaClass.classLoader)
            Templates.ready(owner, reward.keyId)
        } catch (_: ClassNotFoundException) {
            null
        } catch (_: LinkageError) {
            null
        } catch (_: RuntimeException) {
            // Template reads cannot grant items. An unavailable provider is safe to retry.
            null
        } ?: return false
        val item = template.clone().also { it.amount = reward.amount.toInt() }
        if (!canFit(player.inventory.storageContents, item, player.inventory.maxStackSize)) return false
        // After the first inventory mutation, failures must reach recovery rather than retry.
        check(player.inventory.addItem(item).isEmpty()) { "Native crate key inventory changed during reward delivery" }
        return true
    }

    /** Isolate the optional API. A late reply must never grant against a released ledger claim. */
    private object Templates {
        private val keyMarker = NamespacedKey("excellentcrates", "crate_key.id")

        fun ready(owner: Plugin, keyId: String): ItemStack? {
            val services = owner.server.servicesManager
            val registration = services.getRegistration(CrateLocationService::class.java) ?: return null
            if (registration.plugin !== owner) return null
            val item = registration.provider.keyTemplateAsync(keyId).getNow(null) ?: return null
            if (!owner.isEnabled || services.getRegistration(CrateLocationService::class.java) !== registration) return null
            if (item.isEmpty || item.amount != 1) return null
            val data = item.itemMeta.persistentDataContainer
            if (data.get(keyMarker, PersistentDataType.STRING) != keyId) return null
            if (data.keys.any { it.namespace == "ecia" && it.key.startsWith("periodic_key_") }) return null
            return item
        }
    }

    internal fun canFit(contents: Array<ItemStack?>, item: ItemStack, inventoryStackLimit: Int): Boolean {
        val limit = minOf(item.maxStackSize, inventoryStackLimit)
        val capacity = contents.sumOf { existing ->
            when {
                existing == null || existing.type.isAir -> limit
                existing.isSimilar(item) -> (limit - existing.amount).coerceAtLeast(0)
                else -> 0
            }
        }
        return capacity >= item.amount
    }
}
