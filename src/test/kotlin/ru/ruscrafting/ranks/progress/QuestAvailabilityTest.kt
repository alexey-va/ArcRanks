package ru.ruscrafting.ranks.progress

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.ServicePriority
import ru.arc.contracts.api.ArcContractsService
import ru.arc.contracts.api.ArcContractsService.ContractBoardSnapshot
import ru.arc.contracts.api.ArcContractsService.ContractMode
import ru.arc.contracts.api.ArcContractsService.ContractView
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.ScheduledTask
import ru.arc.core.TaskScheduler
import ru.arc.paper.testing.MockBukkitTestRuntime
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture

class QuestAvailabilityTest : StringSpec({
    "Survival assignments use only viable open contracts from the Spawn catalog" {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("QuestAssignmentEligibility")
            val contractsPlugin = paper.createSimplePlugin("ArcContracts")
            val player = paper.addPlayer("QuestAssignment")
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val social = mockk<SocialQuestIntegration>()
            every { social.status(player.uniqueId) } returns CompletableFuture.completedFuture(emptyMap())
            val availability = QuestAvailability(plugin, tasks, social)
            try {
                fun assignedKeys(): Set<String> {
                    val result = availability.forAssignment(player.uniqueId)
                    paper.performTicks(2)
                    return result.join()
                }
                assignedKeys() shouldBe emptySet()

                val now = Instant.now()
                val dayEnd = LocalDate.ofInstant(now, ZoneOffset.UTC).plusDays(1)
                    .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                fun view(
                    id: String,
                    status: String = "open",
                    endsAt: Long = dayEnd + 86_400_000L,
                    remaining: Long = 64L,
                    reserved: Long = 0L,
                    payout: Long = 64L,
                ) = ContractView(
                    id, id, "minecraft:coal", "server_envelope", status, now.toEpochMilli() - 60_000L, endsAt,
                    4L, 500L, 0L, reserved, 64L, 0L, 0L, remaining, 0, "forge_orders", 4L, 16, payout,
                )
                val views = listOf(
                    view("forge_coal"),
                    view("forge_closed", status = "completed"),
                    view("forge_short", endsAt = dayEnd - 1L),
                    view("forge_quantity", remaining = 15L),
                    view("forge_reserved", reserved = 437L),
                    view("forge_unaffordable", payout = 101L),
                )

                val provider = mockk<ArcContractsService>()
                var board = ContractBoardSnapshot(ContractMode.OBSERVE, true, false, false, 500L, 100L, views)
                every { provider.isAvailable } returns true
                every { provider.boardSnapshot() } answers { board }
                plugin.server.servicesManager.register(ArcContractsService::class.java, provider, contractsPlugin, ServicePriority.Normal)
                assignedKeys() shouldBe setOf("contract.open:forge_coal")

                board = ContractBoardSnapshot(ContractMode.ENFORCE, true, true, false, 500L, 100L, views)
                assignedKeys() shouldBe emptySet()
                board = ContractBoardSnapshot(ContractMode.ENFORCE, true, true, true, 500L, 100L, views)
                assignedKeys() shouldBe setOf("contract.open:forge_coal")
                every { provider.isAvailable } returns false
                assignedKeys() shouldBe emptySet()
            } finally {
                availability.close()
                tasks.close()
            }
        }
    }

    "mount quests require confirmed cached ownership and tolerate an absent provider" {
        ru.arc.paper.testing.MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("MountQuestAssignment")
            val player = paper.addPlayer("MountQuestOwner")
            val tasks = LifecycleTaskScope(ru.arc.core.BukkitTaskScheduler(plugin))
            val social = mockk<SocialQuestIntegration>()
            every { social.status(player.uniqueId) } returns java.util.concurrent.CompletableFuture.completedFuture(emptyMap())
            val availability = QuestAvailability(plugin, tasks, social)
            try {
                fun eligible(): Boolean {
                    val result = availability.forAssignment(player.uniqueId)
                    paper.performTicks(2)
                    return "mount.owned" in result.join()
                }
                eligible() shouldBe false
                var owned = java.util.Optional.empty<Boolean>()
                val provider = ru.ruscrafting.ranks.api.MountQuestEligibility { owned }
                plugin.server.servicesManager.register(ru.ruscrafting.ranks.api.MountQuestEligibility::class.java,
                    provider, plugin, org.bukkit.plugin.ServicePriority.Normal)
                eligible() shouldBe false
                owned = java.util.Optional.of(false)
                eligible() shouldBe false
                owned = java.util.Optional.of(true)
                eligible() shouldBe true
            } finally {
                availability.close()
                tasks.close()
            }
        }
    }
    "only assignment checks eligibility and completion polling skips boards without social quests" {
        ru.arc.paper.testing.MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("QuestAssignmentEligibility")
            val player = paper.addPlayer("QuestAssignment")
            val tasks = LifecycleTaskScope(ru.arc.core.BukkitTaskScheduler(plugin))
            val social = mockk<SocialQuestIntegration>()
            val pending = java.util.concurrent.CompletableFuture<Map<String, Boolean>>()
            every { social.status(player.uniqueId) } returns pending
            val repository = mockk<ru.ruscrafting.ranks.quest.MySqlDailyQuestRepository>()
            every { repository.existingBoard(player.uniqueId) } returns java.util.concurrent.CompletableFuture.completedFuture(null)
            val availability = QuestAvailability(plugin, tasks, social)
            availability.install(repository, mockk<ru.ruscrafting.ranks.api.RankQuestApi>())
            try {
                val poll = availability.refresh(player.uniqueId)
                paper.performTicks(2)
                poll.isDone shouldBe true
                io.mockk.verify(exactly = 0) { social.status(any()) }
                io.mockk.verify(exactly = 0) { repository.board(any()) }
                val assignment = availability.forAssignment(player.uniqueId)
                paper.performTicks(2)
                assignment.isDone shouldBe false
                pending.complete(mapOf("discord" to false))
                assignment.join().contains("discord.unlinked") shouldBe true
                assignment.join().contains("telegram.unlinked") shouldBe false
            } finally {
                availability.close()
                tasks.close()
            }
        }
    }

    "shutdown releases queued provider queries before the main-thread SQL flush barrier" {
        val queued = mutableListOf<Runnable>()
        val scheduler = mockk<TaskScheduler>(relaxed = true)
        every { scheduler.runSync(any()) } answers {
            queued += firstArg<Runnable>()
            mockk<ScheduledTask>(relaxed = true)
        }
        val tasks = LifecycleTaskScope(scheduler)
        val plugin = mockk<Plugin>()
        val worker = ru.arc.core.BoundedAsyncExecutor("social-test")
        val resources = mutableListOf<AutoCloseable>()
        val social = SocialQuestIntegration(plugin, tasks, worker, resources::add)
        val availability = QuestAvailability(plugin, tasks, social)
        val player = UUID.randomUUID()
        val query = availability.forAssignment(player)
        query.isDone shouldBe false
        availability.close()
        query.join() shouldBe emptySet()
        availability.forAssignment(player).join() shouldBe emptySet()
        availability.refresh(player).join() shouldBe Unit
        // A stale callback must not touch Bukkit, Redis or the uninitialized repository.
        queued.forEach(Runnable::run)
        social.close()
        worker.closeAsync { resources.forEach(AutoCloseable::close) }.join()
        tasks.close()
    }
})
