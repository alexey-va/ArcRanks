package ru.ruscrafting.ranks.command

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.Called
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Server
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.command.RemoteConsoleCommandSender
import org.bukkit.command.BlockCommandSender
import org.bukkit.entity.Player
import ru.arc.core.LifecycleTaskScope
import ru.ruscrafting.ranks.admin.AdminProgressService
import ru.ruscrafting.ranks.analytics.AnalyticsService
import ru.ruscrafting.ranks.analytics.TelemetryHealthSnapshot
import ru.ruscrafting.ranks.api.RankProgressApi
import ru.ruscrafting.ranks.config.ArcRanksSettings
import ru.ruscrafting.ranks.contract.ContractService
import ru.ruscrafting.ranks.dialog.RankDialogController
import ru.ruscrafting.ranks.config.PromotionMode
import ru.ruscrafting.ranks.gui.AnalyticsMenu
import ru.ruscrafting.ranks.gui.ContractMenu
import ru.ruscrafting.ranks.gui.RankPassportMenu
import ru.ruscrafting.ranks.promotion.PromotionService
import ru.ruscrafting.ranks.reload.ArcRanksReloadResult
import ru.ruscrafting.ranks.service.RankPlayerService
import ru.ruscrafting.ranks.text.RankLocale
import java.nio.file.Files
import java.util.UUID

class RankCommandTest : StringSpec({
    "rank aliases show a permission-filtered overview and only local console sees the debug snapshot" {
        val root = Files.createTempDirectory("arcranks-command")
        try {
            val locale = RankLocale(root, { "ru" }, { false })
            val server = mockk<Server>()
            var reads = 0
            val command = rankCommand(locale = locale, server = server, status = {
                reads++
                RankCommand.Status("9.8.7", 18, 9, 43, true, true, true, false, 8, 17, 2)
            })
            val rank = namedCommand("rank")
            val admin = mockk<Player>(relaxed = true)
            every { admin.isOnline } returns true
            every { admin.hasPermission("arcranks.use") } returns true
            every { admin.hasPermission("arcranks.admin.inspect") } returns true
            val messages = rankMessages(admin)
            command.onCommand(admin, rank, "rang", arrayOf("AdMin")) shouldBe true
            messages.plain() shouldContain "Рангов 9 · Шаблонов заданий 43"
            messages.plain() shouldContain "В очереди на запись 17"
            messages.plain() shouldContain "/rank admin inspect"
            messages.plain() shouldNotContain "reload"
            messages.plain() shouldNotContain "mysql"
            command.onCommand(admin, rank, "rang", arrayOf("debug"))
            command.onCommand(admin, rank, "ranks", arrayOf("help"))
            messages.plain() shouldContain "У вас нет прав"
            messages.plain().lowercase() shouldNotContain "debug"
            reads shouldBe 1
            command.onTabComplete(admin, rank, "ranks", arrayOf("")) shouldContain "admin"
            command.onTabComplete(admin, rank, "ranks", arrayOf("admin", "")) shouldBe listOf("inspect")
            val console = mockk<ConsoleCommandSender>(relaxed = true)
            every { console.hasPermission("arcranks.admin.reload") } returns true
            val output = rankMessages(console)
            command.onCommand(console, rank, "rank", arrayOf("admin"))
            output.plain() shouldContain "/rank admin reload"
            output.plain() shouldNotContain "/rank admin inspect"
            command.onTabComplete(console, rank, "rang", arrayOf("d")) shouldBe listOf("debug")
            command.onTabComplete(console, rank, "rank", arrayOf("debug", "")) shouldBe emptyList()
            repeat(2) { command.onCommand(console, rank, "ranks", arrayOf("DeBUG")) }
            output.plain() shouldContain "ARCRANKS_DEBUG version=9.8.7 ready=true"
            output.plain() shouldContain "progress_pending=17"
            output.plain() shouldContain "progress_rejected=2"
            output.plain() shouldContain "last_flush_epoch_ms=-"
            command.onCommand(console, rank, "rank", arrayOf("debug", "bad"))
            reads shouldBe 4
            verify { server wasNot Called }
        } finally {
            ru.arc.config.ConfigManager.clear()
            root.toFile().deleteRecursively()
        }
    }

    "ordinary players OP and remote sources cannot execute or discover debug or bypass the base permission" {
        val rank = namedCommand("rank")
        val server = mockk<Server>()
        val dialogs = mockk<RankDialogController>()
        val command = rankCommand(server = server, dialogs = dialogs)
        val regular = mockk<Player>(relaxed = true)
        val op = mockk<Player>(relaxed = true)
        for (sender in listOf(regular, op, mockk<RemoteConsoleCommandSender>(relaxed = true), mockk<BlockCommandSender>(relaxed = true))) {
            every { sender.hasPermission(any<String>()) } returns (sender !== regular)
            every { sender.hasPermission("arcranks.use") } returns true
            if (sender is Player) every { sender.isOnline } returns true
            val messages = rankMessages(sender)
            command.onCommand(sender, rank, "rang", arrayOf("DeBuG"))
            command.onCommand(sender, rank, "ranks", arrayOf("debug", "help"))
            command.onCommand(sender, rank, "rank", arrayOf("admin", "debug"))
            command.onCommand(sender, rank, "rank", arrayOf("help"))
            if (sender !== op) {
                command.onCommand(sender, rank, "rank", arrayOf("admin"))
                command.onTabComplete(sender, rank, "rang", arrayOf("ad")) shouldBe emptyList()
                command.onTabComplete(sender, rank, "rank", arrayOf("admin", "")) shouldBe emptyList()
            }
            messages.plain().lowercase() shouldNotContain "debug"
            command.onTabComplete(sender, rank, "rank", arrayOf("de")) shouldBe emptyList()
            command.onTabComplete(sender, rank, "rank", arrayOf("debug", "")) shouldBe emptyList()
            command.onTabComplete(sender, rank, "rank", arrayOf("ADMIN", "debug", "")) shouldBe emptyList()
        }
        every { op.hasPermission("arcranks.use") } returns false
        command.onCommand(op, rank, "rank", emptyArray())
        command.onCommand(op, rank, "rank", arrayOf("admin", "inspect", "Target"))
        command.onCommand(op, rank, "rank", arrayOf("admin"))
        command.onTabComplete(op, rank, "rank", arrayOf("")) shouldBe emptyList()
        verify { server wasNot Called }
        verify { dialogs wasNot Called }
    }

    "settings command opens quest display settings without adding a quest-menu route" {
        val player = mockk<Player>(relaxed = true)
        every { player.hasPermission("arcranks.use") } returns true
        val opened = mutableListOf<Player>()
        val command = rankCommand(openQuestDisplaySettings = { opened += it })
        val rank = namedCommand("rank")
        command.onCommand(player, rank, "rank", arrayOf("quest-display")) shouldBe true
        opened shouldBe listOf(player)
        command.onCommand(player, rank, "rank", arrayOf("quest-display", "unexpected")) shouldBe true
        opened shouldBe listOf(player)
        command.onTabComplete(player, rank, "rank", arrayOf("quest-dis")) shouldBe emptyList()
    }

    "legacy weekly kit commands report retirement and are absent from all suggestions" {
        val player = mockk<Player>(relaxed = true)
        every { player.hasPermission(any<String>()) } returns true
        val locale = testRankLocale()
        val server = mockk<Server>()
        val command = rankCommand(locale = locale, server = server)
        val rank = namedCommand("rank")

        listOf(arrayOf("kit"), arrayOf("weekly"), arrayOf("admin", "kit", "reset", "Target")).forEach { args ->
            command.onCommand(player, rank, "rank", args) shouldBe true
        }

        verify(exactly = 3) { locale.chat("commands.weekly-kit.retired", player, any()) }
        verify { server wasNot Called }
        command.onTabComplete(player, rank, "rank", arrayOf("kit")) shouldBe emptyList()
        command.onTabComplete(player, rank, "rank", arrayOf("weekly")) shouldBe emptyList()
        command.onTabComplete(player, rank, "rank", arrayOf("admin", "kit")) shouldBe emptyList()
        command.onTabComplete(player, rank, "rank", arrayOf("admin", "kit", "")) shouldBe emptyList()
    }

    "journal routes and explicit recurring quest routes remain distinct" {
        val player = mockk<Player>(relaxed = true)
        every { player.hasPermission("arcranks.use") } returns true
        var journal = 0
        var daily = 0
        var weekly = 0
        val command = rankCommand(
            openDailyQuests = { daily++ }, openQuestJournal = { journal++ }, openWeeklyQuests = { weekly++ },
        )
        val quests = namedCommand("quests")

        command.onCommand(player, quests, "quests", emptyArray()) shouldBe true
        command.onCommand(player, namedCommand("rank"), "rank", arrayOf("quests")) shouldBe true
        journal shouldBe 2
        daily shouldBe 0
        command.onCommand(player, quests, "quests", arrayOf("daily")) shouldBe true
        command.onCommand(player, namedCommand("rank"), "rank", arrayOf("daily")) shouldBe true
        daily shouldBe 2
        weekly shouldBe 0
        command.onCommand(player, quests, "quests", arrayOf("Weekly")) shouldBe true
        command.onCommand(player, quests, "quests", arrayOf("weekly", "extra")) shouldBe true
        command.onCommand(player, quests, "quests", arrayOf("unexpected")) shouldBe true
        weekly shouldBe 1
        journal shouldBe 2
        daily shouldBe 2
        command.onTabComplete(player, quests, "quests", emptyArray()) shouldBe emptyList()
        command.onTabComplete(player, quests, "quests", arrayOf("un")) shouldBe emptyList()
        command.onTabComplete(player, quests, "quests", arrayOf("wee")) shouldBe listOf("weekly")
    }

    "only confirmed players get the clan completion and explicit clan commands still open" {
        val playerId = UUID.randomUUID()
        val player = mockk<Player>(relaxed = true)
        every { player.uniqueId } returns playerId
        every { player.hasPermission("arcranks.use") } returns true
        val console = mockk<ConsoleCommandSender>(relaxed = true)
        every { console.hasPermission("arcranks.use") } returns true
        var membership: String? = null
        val opened = mutableListOf<Player>()
        val command = rankCommand(openClanQuests = { opened += it }, clanId = { id ->
            membership.takeIf { id == playerId }
        })
        val quests = namedCommand("quests")
        val rank = namedCommand("rank")

        command.onTabComplete(player, quests, "quests", arrayOf("")) shouldBe listOf("daily", "weekly")
        command.onTabComplete(player, quests, "quests", arrayOf("cla")) shouldBe emptyList()
        command.onCommand(player, quests, "quests", arrayOf("clan")) shouldBe true
        command.onCommand(player, rank, "rank", arrayOf("clan")) shouldBe true
        opened shouldBe listOf(player, player)

        membership = "justteams:7"
        command.onTabComplete(player, quests, "quests", arrayOf("")) shouldBe listOf("daily", "weekly", "clan")
        command.onTabComplete(player, quests, "quests", arrayOf("CLA")) shouldBe listOf("clan")
        command.onTabComplete(console, quests, "quests", arrayOf("")) shouldBe listOf("daily", "weekly")
        command.onTabComplete(player, rank, "rank", arrayOf("cla")) shouldBe emptyList()
    }

    "rank quests remains a compatible daily quest route" {
        val player = mockk<Player>(relaxed = true)
        every { player.hasPermission("arcranks.use") } returns true
        val opened = mutableListOf<Player>()
        val command = rankCommand(openDailyQuests = { opened += it })
        val rank = namedCommand("rank")

        command.onCommand(player, rank, "rank", arrayOf("quests")) shouldBe true
        opened shouldBe listOf(player)
        command.onTabComplete(player, rank, "rank", arrayOf("")) shouldContain "quests"
    }

    "rankup only opens the confirmation flow and hidden counters cannot be granted" {
        val player = mockk<Player>(relaxed = true)
        val dialogs = mockk<RankDialogController>(relaxed = true)
        val command = rankCommand(dialogs = dialogs)
        command.onCommand(player, namedCommand("rankup"), "rankup", emptyArray())
        verify(exactly = 0) { dialogs.beginPromotion(any()) }
        every { player.hasPermission(any<String>()) } returns true
        command.onCommand(player, namedCommand("rankup"), "rankup", emptyArray())
        verify(exactly = 1) { dialogs.beginPromotion(player) }
        val rank = namedCommand("rank")
        command.onTabComplete(player, rank, "rank", arrayOf("focus")) shouldBe emptyList()
        command.onTabComplete(player, rank, "rank", arrayOf("admin", "grant", "Target", "quest_")) shouldBe emptyList()
    }

    "direct perks command opens the same native dialog as rank perks" {
        val player = mockk<Player>(relaxed = true)
        every { player.hasPermission("arcranks.use") } returns true
        val dialogs = mockk<RankDialogController>(relaxed = true)
        val command = rankCommand(dialogs = dialogs)

        command.onCommand(player, namedCommand("perks"), "perks", emptyArray()) shouldBe true
        command.onCommand(player, namedCommand("rank"), "rank", arrayOf("perks")) shouldBe true

        verify(exactly = 2) { dialogs.beginFlowAndOpenPerks(player) }
        command.onTabComplete(player, namedCommand("perks"), "perks", emptyArray()) shouldBe emptyList()
    }

    "admin completion exposes only permitted actions and actual player slots" {
        val target = mockk<Player> { every { name } returns "Target" }
        val server = mockk<Server> { every { onlinePlayers } returns listOf(target) }
        val player = mockk<Player>(relaxed = true)
        every { player.isOnline } returns true
        every { player.hasPermission("arcranks.use") } returns true
        val command = rankCommand(server = server)
        val rank = namedCommand("rank")
        command.onTabComplete(player, rank, "rank", arrayOf("ad")) shouldBe emptyList()
        command.onTabComplete(player, rank, "rank", arrayOf("admin", "inspect", "")) shouldBe emptyList()

        every { player.hasPermission("arcranks.admin.grant") } returns true
        command.onTabComplete(player, rank, "rank", arrayOf("admin", "")) shouldBe listOf("grant", "advance")
        command.onTabComplete(player, rank, "rank", arrayOf("AdMiN", "GRANT", "ta")) shouldBe listOf("Target")
        command.onTabComplete(player, rank, "rank", arrayOf("admin", "GRANT", "Target", "active_")) shouldBe listOf("active_minutes")
        listOf(arrayOf("admin", "unknown", ""), arrayOf("admin", "reload", ""), arrayOf("admin", "grant", "Target", "active_minutes", "1", "id", ""), arrayOf("why", "")).forEach {
            command.onTabComplete(player, rank, "rank", it) shouldBe emptyList()
        }
        every { player.hasPermission("arcranks.use") } returns false
        command.onTabComplete(player, rank, "rank", arrayOf("admin", "grant", "")) shouldBe emptyList()
    }
})

private fun namedCommand(name: String): Command = mockk {
    every { this@mockk.name } returns name
}

private fun rankMessages(sender: CommandSender) = mutableListOf<Component>().also { messages ->
    every { sender.sendMessage(capture<Component>(messages)) } just Runs
}

private fun List<Component>.plain() = joinToString("\n", transform = PlainTextComponentSerializer.plainText()::serialize)

private fun testRankLocale() = mockk<RankLocale> {
    every { render(any(), any(), any()) } returns Component.empty()
    every { chat(any(), any(), any()) } returns Component.empty()
}

private fun rankCommand(
    openDailyQuests: (Player) -> Unit = {},
    openWeeklyQuests: (Player) -> Unit = openDailyQuests,
    openQuestJournal: (Player) -> Unit = openDailyQuests,
    openQuestDisplaySettings: (Player) -> Unit = {},
    dialogs: RankDialogController = mockk(relaxed = true),
    server: Server = mockk(relaxed = true),
    locale: RankLocale = testRankLocale(),
    status: () -> RankCommand.Status = { error("Unexpected status read") },
    openClanQuests: (Player) -> Unit = {},
    clanId: (UUID) -> String? = { null },
): RankCommand {
    return RankCommand(
        server = server,
        settings = { mockk<ArcRanksSettings>(relaxed = true) { every { promotionMode } returns PromotionMode.ACTIVE } },
        locale = { locale },
        players = mockk<RankPlayerService>(relaxed = true),
        progressApi = mockk<RankProgressApi>(relaxed = true),
        adminProgress = mockk<AdminProgressService>(relaxed = true),
        promotions = mockk<PromotionService>(relaxed = true),
        menu = mockk<RankPassportMenu>(relaxed = true),
        contractMenu = mockk<ContractMenu>(relaxed = true),
        contracts = mockk<ContractService>(relaxed = true),
        analyticsMenu = mockk<AnalyticsMenu>(relaxed = true),
        analytics = mockk<AnalyticsService>(relaxed = true),
        analyticsHealth = { mockk<TelemetryHealthSnapshot>(relaxed = true) },
        tasks = mockk<LifecycleTaskScope>(relaxed = true),
        reload = { java.util.concurrent.CompletableFuture.completedFuture(ArcRanksReloadResult.NoChanges(0)) },
        dialogs = dialogs,
        status = status,
        openDailyQuests = openDailyQuests,
        openWeeklyQuests = openWeeklyQuests,
        openQuestJournal = openQuestJournal,
        openQuestDisplaySettings = openQuestDisplaySettings,
        openClanQuests = openClanQuests,
        clanId = clanId,
    )
}
