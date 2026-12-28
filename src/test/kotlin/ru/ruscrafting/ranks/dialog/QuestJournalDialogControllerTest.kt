package ru.ruscrafting.ranks.dialog

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.papermc.paper.connection.PlayerGameConnection
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.onboarding.api.StoryQuestService
import ru.ruscrafting.ranks.clan.ClanQuestBoard
import ru.ruscrafting.ranks.quest.DailyQuestBoard
import ru.ruscrafting.ranks.quest.DailyQuestProgress
import ru.ruscrafting.ranks.quest.QuestPeriod
import ru.ruscrafting.ranks.text.RankLocale
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import java.util.logging.Logger

class QuestJournalDialogControllerTest : FunSpec({
    test("one scrollable journal shows only First Home plus all personal assignments, in either language") {
        for (language in listOf("ru", "en")) withJournal(language) {
            open()
            val board = daily.join()
            ids() shouldBe buildList {
                add("story_first_home")
                add("home_status")
                QuestPeriod.entries.forEach { period ->
                    add("section_" + period.name.lowercase())
                    add("section_" + period.name.lowercase() + "_right")
                    val goals = board.quests.filter { it.quest.period == period }
                    addAll(goals.map { "goal_" + it.quest.id })
                    if (goals.size % 2 == 1) add("fill_" + period.name.lowercase())
                }
            }
            last().columns shouldBe 2
            last().body.isEmpty() shouldBe true
            last().buttons.all { it.width == 143 } shouldBe true
            last().buttons.filterNot { it.id.value.startsWith("fill_") }.all { plain(it.tooltip).isNotBlank() } shouldBe true
            checkJoinedRows()
            clanReads shouldBe 0
            val surface = last().buttons.joinToString("\n") { plain(it.label) + plain(it.tooltip) }
            listOf("Первая смена", "Знакомство с казино", "Первое приключение", "Клановые", "Clan quests").forEach {
                surface.contains(it) shouldBe false
            }
            val home = last().buttons.first()
            plain(home.label) shouldBe if (language == "ru") "Первый дом 0/4" else "First Home 0/4"
            plain(home.tooltip).contains(if (language == "ru") "Начать" else "Start") shouldBe true
            for (state in board.quests) {
                val cell = last().buttons.single { it.id.value == "goal_${state.quest.id}" }
                val tip = plain(cell.tooltip).trim().lines()
                val weekly = state.quest.period == QuestPeriod.WEEKLY
                val period = if (language == "ru") (if (weekly) "[Неделя]" else "[День]") else (if (weekly) "[Weekly]" else "[Daily]")
                tip.first().startsWith(period) shouldBe true
                val amount = state.quest.payoutMoneyIncludingEarnedChallenge(state.challengeValue)
                if (amount > 0) tip[1].contains("+$amount") shouldBe true
                if (state.quest.tokens > 0) tip[1].contains("+${state.quest.tokens}") shouldBe true
                if (state.quest.crateKey != null) tip[2].contains("×") shouldBe true
                plain(cell.label).contains("💰") shouldBe false
                plain(cell.label).contains("…") shouldBe false
            }
            if (language == "en") plain(home.tooltip).none { it in 'А'..'я' } shouldBe true
            surface.contains("жетон(ов)") shouldBe false
            surface.contains("token(s)") shouldBe false
            exportDialogPreview(last(), "journal-start-$language")
            verify(exactly = 0) { provider.open(any(), any()) }
            verify(exactly = 0) { provider.track(any(), any()) }
            click("story_first_home")
            verify(exactly = 1) { provider.open(player.uniqueId, "first_home") }
        }
    }

    test("compact names keep the exact counter and reward for every template at the largest rank") {
        val catalog = dialogQuestCatalog
        val scale = catalog.scalingByRank.getValue("caesar")
        val assignments = catalog.pool.map { template ->
            val quest = when {
                template.period == QuestPeriod.WEEKLY -> template
                template.rareEligible -> catalog.rare(scale.apply(template), scale)
                else -> scale.apply(template)
            }
            DailyQuestProgress(quest, quest.target, stepValues = quest.plan?.steps.orEmpty().map { it.target })
        }
        for (language in listOf("ru", "en")) withJournal(language) {
            val board = daily.join().copy(quests = assignments)
            val rows = personal.rows(player, board, assignments, shownAt, DailyQuestDialogController.Rows.GRID) {}
            rows.size shouldBe assignments.size
            for ((row, state) in rows.zip(assignments)) {
                val label = row.label.atlasVariant(false)
                val caption = plain(label)
                check("…" !in caption && "grid-name" !in caption) { "${state.quest.id} $language: $caption" }
                check(requireNotNull(DialogTextLayout.naturalWidth(label)) <= 127) { caption }
                if (state.quest.plan == null) caption.endsWith("${state.value}/${state.quest.target}") shouldBe true
                if (state.quest.itemPreset != null) plain(row.tooltip).contains("${state.quest.itemAmount} ×") shouldBe true
            }
        }
    }

    test("folds are independent, keep every assignment and restore on detail Back without duplicate pages") {
        withJournal {
            member = "team:7"
            daily = CompletableFuture.completedFuture(sampleQuestBoard("caesar"))
            val data = daily.join()
            val days = data.quests.filter { it.quest.period == QuestPeriod.DAILY }.map { "goal_" + it.quest.id }
            val weeks = data.quests.filter { it.quest.period == QuestPeriod.WEEKLY }.map { "goal_" + it.quest.id }
            open()
            val all = ids()
            all.filter { it.startsWith("goal_") } shouldBe days + weeks
            all.filter { it.startsWith("clan_goal_") } shouldBe clanBoard().quests.map { "clan_goal_" + it.quest.id }
            all.distinct() shouldBe all
            last().columns shouldBe 2
            last().buttons.all { it.width == 143 } shouldBe true
            last().buttons.size % 2 shouldBe 0
            all.last() shouldBe "fill_clan"
            checkJoinedRows()
            all[all.indexOf(days.last()) + 1] shouldBe "fill_daily"
            all[all.indexOf(weeks.last()) + 1] shouldBe "fill_weekly"
            val withoutDays = all - days.toSet() - "fill_daily"
            all.none { it in setOf("next", "previous", "clan", "daily", "weekly", "refresh") } shouldBe true
            exportDialogPreview(last(), "journal-max-ru")
            click("section_daily_right")
            ids() shouldBe withoutDays
            checkJoinedRows()
            exportDialogPreview(last(), "journal-clan-ru")
            click("section_clan")
            ids() shouldBe withoutDays.filterNot { it.startsWith("clan_goal_") || it == "fill_clan" }
            click("section_weekly_right")
            ids() shouldBe listOf("story_first_home", "home_status", "section_daily", "section_daily_right",
                "section_weekly", "section_weekly_right", "section_clan", "section_clan_right")
            checkJoinedRows()
            exportDialogPreview(last(), "journal-folded-ru")
            dailyReads shouldBe 1
            clanReads shouldBe 1
            click("section_weekly")
            val folded = ids()
            click(weeks.first())
            last().id shouldBe "ranks.daily.detail"
            dismiss()
            tick()
            last().id shouldBe "ranks.journal"
            ids() shouldBe folded
            dailyReads shouldBe 2
            clanReads shouldBe 2
            click("section_clan_right")
            click("clan_goal_dungeon_run")
            last().id shouldBe "ranks.clan.detail"
            dismiss()
            tick()
            last().id shouldBe "ranks.journal"
            ids() shouldBe withoutDays
            open()
            ids() shouldBe all
        }
    }

    test("the last weekly card keeps its counter, position and click when a pair becomes a trio") {
        withJournal {
            val board = daily.join()
            val days = board.quests.filter { it.quest.period == QuestPeriod.DAILY }
            val weeks = listOf("weekly_harvest", "weekly_trail", "weekly_builder").map { id ->
                DailyQuestProgress(dialogQuestCatalog.pool.single { it.id == id }, 0)
            }
            daily = CompletableFuture.completedFuture(board.copy(quests = days + weeks.take(2)))
            open()
            val paired = ids()
            paired.none { it.startsWith("fill_") } shouldBe true
            daily = CompletableFuture.completedFuture(board.copy(quests = days + weeks))
            open()
            ids() shouldBe paired + listOf("goal_weekly_builder", "fill_weekly")
            plain(last().buttons[paired.size].label) shouldBe "Застройка 0/3"
            checkJoinedRows()
            exportDialogPreview(last(), "journal-builder-ru")
            click("goal_weekly_builder")
            last().id shouldBe "ranks.daily.detail"
        }
    }

    test("odd groups keep the last card on the left before another heading and at the end") {
        withJournal {
            available = false
            val base = daily.join()
            val oneDay = base.quests.first { it.quest.period == QuestPeriod.DAILY }
            val oneWeek = base.quests.first { it.quest.period == QuestPeriod.WEEKLY }
            daily = CompletableFuture.completedFuture(base.copy(quests = listOf(oneWeek, oneDay)))
            open()
            val solo = listOf("section_daily", "section_daily_right", "goal_${oneDay.quest.id}", "fill_daily",
                "section_weekly", "section_weekly_right", "goal_${oneWeek.quest.id}", "fill_weekly")
            ids() shouldBe solo
            checkJoinedRows()
            click("goal_${oneDay.quest.id}")
            last().id shouldBe "ranks.daily.detail"
            dismiss()
            tick()
            ids() shouldBe solo
            member = "team:7"
            open()
            ids().take(10) shouldBe solo + listOf("section_clan", "section_clan_right")
            checkJoinedRows()
            click("goal_${oneWeek.quest.id}")
            last().id shouldBe "ranks.daily.detail"
            member = null
            dismiss()
            tick()
            ids() shouldBe solo
        }
    }

    test("the journal admits only a matching current clan, including callbacks and old clicks") {
        withJournal {
            member = "team:7"
            team = CompletableFuture()
            open()
            ids().contains("section_daily") shouldBe true
            member = "team:8"
            team.complete(clanBoard())
            tick()
            ids().none { it.contains("clan") } shouldBe true
            open()
            ids().none { it.contains("clan") } shouldBe true
            member = "team:7"
            open()
            ids().contains("section_clan") shouldBe true
            member = null
            click("clan_goal_dungeon_run")
            tick()
            last().id shouldBe "ranks.journal"
            ids().none { it.contains("clan") } shouldBe true
            member = "team:7"
            open()
            member = null
            click("section_daily")
            ids().none { it.contains("clan") } shouldBe true
        }
    }

    test("a delayed board cannot reopen a dismissed journal or replace a detail or newer opening") {
        withJournal {
            val original = daily
            val pending = CompletableFuture<DailyQuestBoard>()
            daily = pending
            open()
            dismiss()
            val closed = screens.size
            pending.complete(original.join())
            tick()
            screens.size shouldBe closed
            member = "team:7"
            daily = original
            team = CompletableFuture()
            open()
            click(ids().first { it.startsWith("goal_") })
            last().id shouldBe "ranks.daily.detail"
            team.complete(clanBoard())
            tick()
            last().id shouldBe "ranks.daily.detail"
            val old = CompletableFuture<DailyQuestBoard>()
            daily = old
            open()
            daily = original
            open()
            val count = screens.size
            old.complete(sampleQuestBoard("caesar"))
            tick()
            screens.size shouldBe count
            daily = CompletableFuture()
            open()
            val previousGeneration = screens.size
            generation++
            daily.complete(original.join())
            tick()
            screens.size shouldBe previousGeneration
        }
    }

    test("a missing or failed source never replaces working sections with doors, and retry recovers") {
        withJournal {
            available = false
            member = "team:7"
            team = CompletableFuture.failedFuture(IllegalStateException("clan offline"))
            open()
            ids().first() shouldBe "section_daily"
            ids().none { it.contains("clan") } shouldBe true
            ids().takeLast(2) shouldBe listOf("refresh", "fill_refresh")
            checkJoinedRows()
            exportDialogPreview(last(), "journal-retry-ru")
            team = CompletableFuture.completedFuture(clanBoard())
            daily = CompletableFuture.failedFuture(IllegalStateException("personal offline"))
            click("refresh")
            tick()
            ids().first() shouldBe "section_clan"
            ids().takeLast(2) shouldBe listOf("refresh", "fill_refresh")
            last().buttons.all { it.width == 143 } shouldBe true
            daily = CompletableFuture.completedFuture(sampleQuestBoard("settler"))
            available = true
            ready = false
            click("refresh")
            tick()
            ids().contains("story_first_home") shouldBe false
            ids().contains("section_daily") shouldBe true
            ready = true
            click("refresh")
            tick()
            ids().first() shouldBe "story_first_home"
            ids().contains("refresh") shouldBe false
            every { provider.open(any(), any()) } returns false
            click("story_first_home")
            ids().contains("section_weekly") shouldBe true
            ids().takeLast(2) shouldBe listOf("refresh", "fill_refresh")
        }
    }

    test("only the allowlisted starter has a row, even when another story is active, completed or brand new") {
        withJournal {
            every { provider.quests(any()) } returns listOf(
                StoryQuestService.Quest("future", "Новое знакомство", "Тайный рецепт", "", 0, 2,
                    StoryQuestService.Status.AVAILABLE, false),
                StoryQuestService.Quest("casino", "Знакомство с казино", "Все этажи", "", 6, 6,
                    StoryQuestService.Status.COMPLETED, false),
                StoryQuestService.Quest("farm", "Первая смена", "Доставьте", "", 1, 2,
                    StoryQuestService.Status.ACTIVE, true),
            )
            daily = CompletableFuture.completedFuture(DailyQuestBoard(LocalDate.parse("2026-12-27"), emptyList()))
            open()
            ids() shouldBe emptyList()
            last().body.isNotEmpty() shouldBe true
            exportDialogPreview(last(), "journal-empty-ru")
            every { provider.quests(any()) } returns listOf(
                StoryQuestService.Quest("first_home", "Первый дом", "Постройте свой дом.", "Защитите участок",
                    2, 4, StoryQuestService.Status.ACTIVE, true),
            )
            member = "team:7"
            daily = CompletableFuture.completedFuture(sampleQuestBoard("settler"))
            open()
            plain(last().buttons.first().label) shouldBe "⚑ Первый дом 2/4"
            plain(last().buttons.first().tooltip).contains("В процессе") shouldBe true
            exportDialogPreview(last(), "journal-active-ru")
            plain(last().buttons.first().tooltip).contains("Защитите участок") shouldBe true
            verify(exactly = 0) { provider.track(any(), any()) }
        }
    }
})

private fun withJournal(language: String = "ru", check: JournalFixture.() -> Unit) {
    MockBukkitTestRuntime.open().use { paper ->
        val plugin = paper.createSimplePlugin("QuestJournal")
        val player = paper.addPlayer("JournalViewer")
        val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
        try {
            JournalFixture(plugin, player, tasks, language) { paper.performTicks(3) }.use { it.check() }
        } finally { tasks.close() }
    }
}

private class JournalFixture(
    plugin: Plugin, val player: Player, tasks: LifecycleTaskScope, language: String, val tick: () -> Unit,
) : AutoCloseable {
    val screens = mutableListOf<PaperDialogScreen>()
    private lateinit var registration: Any
    var ready = true
    var available = true
    var member: String? = null
    var dailyReads = 0
    var clanReads = 0
    var generation = 1L
    var daily = CompletableFuture.completedFuture(sampleQuestBoard("settler"))
    var team = CompletableFuture.completedFuture<ClanQuestBoard?>(clanBoard().copy(week = LocalDate.parse("2026-12-21")))
    val provider = mockk<StoryQuestService> {
        every { ready(any()) } answers { this@JournalFixture.ready }
        every { quests(any()) } returns listOf(
            StoryQuestService.Quest("first_home", "Первый дом", "Постройте свой дом.", "", 0, 4, StoryQuestService.Status.AVAILABLE, false),
            StoryQuestService.Quest("adventure", "Первое приключение", "Познакомьтесь с гильдией и островом Примис.", "Найдите капитана", 2, 3, StoryQuestService.Status.ACTIVE, true),
            StoryQuestService.Quest("casino", "Знакомство с казино", "Узнайте правила игр.", "", 0, 6, StoryQuestService.Status.AVAILABLE, false),
            StoryQuestService.Quest("farm", "Первая смена", "Работа на ферме завершена.", "", 2, 2, StoryQuestService.Status.COMPLETED, false),
        )
        every { open(any(), any()) } returns true
    }
    private val presenter: (Player, PaperDialogScreen, Any) -> Unit = { _, screen, session ->
        screens += screen
        registration = session
    }
    private val runtime = PaperDialogRuntime::class.java.declaredConstructors.first { it.parameterCount == 2 }
        .apply { isAccessible = true }.newInstance(plugin, presenter) as PaperDialogRuntime
    private val text = RankLocale.fresh(Path.of("src/main/resources"), { language }, { false })
    val shownAt = Instant.parse("2026-12-27T12:15:00Z")
    val personal = DailyQuestDialogController(runtime, load = { dailyReads++; daily },
        tasks = tasks, locale = { text }, openRank = {}, now = { shownAt })
    private val clan = ClanQuestDialogController(runtime, { clanReads++; team }, tasks, { text })
    val controller = QuestJournalDialogController(runtime, { provider.takeIf { available } },
        personal, clan, { member }, tasks, { text }, Logger.getLogger("QuestJournalTest"),
        generation = { generation }, now = { shownAt })

    fun open() {
        controller.beginFlowAndOpen(player)
        tick()
    }

    fun last() = screens.last()
    fun ids() = last().buttons.map { it.id.value }

    fun checkJoinedRows() {
        val buttons = last().buttons
        buttons.forEachIndexed { index, b ->
            val id = b.id.value
            val right = when {
                id == "story_first_home" -> "home_status"
                id.startsWith("section_") && !id.endsWith("_right") -> "${id}_right"
                id.startsWith("fill_") -> {
                    index % 2 shouldBe 1
                    val prefix = when (id) {
                        "fill_refresh" -> "refresh"
                        "fill_clan" -> "clan_goal_"
                        else -> "goal_"
                    }
                    buttons[index - 1].id.value.startsWith(prefix) shouldBe true
                    b shouldBe PaperDialogButton.decoration(b.id, b.label, 143)
                    plain(b.label) shouldBe ""
                    b.label shouldBe QuestJournalLayout.filler(QuestJournalLayout.Section.DAILY).label
                    return@forEachIndexed
                }
                else -> return@forEachIndexed
            }
            index % 2 shouldBe 0
            buttons[index + 1].id.value shouldBe right
            buttons[index + 1].tooltip shouldBe b.tooltip
            buttons[index + 1].onClick shouldBe b.onClick
        }
    }

    fun click(id: String) {
        val key = registration.javaClass.declaredMethods.first { it.name.startsWith("key") }
            .apply { isAccessible = true }.invoke(registration, id) as String
        val connection = mockk<PlayerGameConnection> { every { this@mockk.player } returns this@JournalFixture.player }
        runtime.onCustomClick(mockk {
            every { commonConnection } returns connection
            every { identifier } returns Key.key(key)
            every { dialogResponseView } returns null
        })
    }
    fun dismiss() = click(screens.last().exitButton!!.id.value)
    override fun close() { runtime.close() }
    fun plain(value: Component): String = PlainTextComponentSerializer.plainText().serialize(value.atlasVariant(false))
}
