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
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.onboarding.api.StoryQuestService
import ru.ruscrafting.ranks.quest.QuestTrackingView
import ru.ruscrafting.ranks.text.RankLocale
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.logging.Logger

class QuestJournalDialogControllerTest : FunSpec({
    test("first home is an offer before any daily goal and only opens its own details on click") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("QuestJournalStart")
            val player = paper.addPlayer("JournalStart")
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            try {
                for (language in listOf("ru", "en")) JournalFixture(plugin, player, tasks, language).use { fixture ->
                    val home = StoryQuestService.Quest("first_home", "Первый дом", "Постройте дом.", "", 0, 4,
                        StoryQuestService.Status.AVAILABLE, false)
                    val adventure = StoryQuestService.Quest("adventure", "Первое приключение", "Осмотрите остров.",
                        "Найдите капитана", 0, 3, StoryQuestService.Status.AVAILABLE, false)
                    val casino = StoryQuestService.Quest("casino", "Знакомство с казино", "Осмотрите три этажа казино.",
                        "", 0, 6, StoryQuestService.Status.AVAILABLE, false)
                    val farm = StoryQuestService.Quest("farm", "Первая смена", "Помогите выполнить заказ на общей ферме.",
                        "", 0, 2, StoryQuestService.Status.AVAILABLE, false)
                    every { fixture.provider.quests(player.uniqueId) } returns listOf(adventure, casino, farm, home)
                    fixture.controller.beginFlowAndOpen(player)
                    val screen = fixture.screens.single()
                    fixture.plain(screen.buttons.first().label) shouldBe "Первый дом ›"
                    fixture.text().contains(if (language == "ru") "С чего начать Первый дом" else "Start here Первый дом") shouldBe true
                    fixture.text().contains(if (language == "ru") "для старта в Выживании" else "get started in Survival") shouldBe true
                    screen.buttons.none { it.id.value == "stop_tracking" } shouldBe true
                    verify(exactly = 0) { fixture.provider.open(any(), any()) }
                    exportDialogPreview(screen, "journal-start-$language")
                    fixture.daily = QuestTrackingView("play_active", 0, 30, objective = "active")
                    fixture.click("refresh")
                    fixture.text().contains("0/30") shouldBe false
                    fixture.text().contains("Первый дом") shouldBe true
                    fixture.click("story_0")
                    verify(exactly = 1) { fixture.provider.open(player.uniqueId, "first_home") }
                    verify(exactly = 0) { fixture.provider.track(any(), any()) }
                }
            } finally { tasks.close() }
        }
    }

    test("personal progress names the counted unit once and stays accessible without the story service") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("QuestJournalPersonal")
            val player = paper.addPlayer("JournalPersonal")
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            try {
                for (language in listOf("ru", "en")) JournalFixture(plugin, player, tasks, language).use { fixture ->
                    val home = StoryQuestService.Quest("first_home", "Первый дом", "Дом построен.", "", 4, 4,
                        StoryQuestService.Status.COMPLETED, false)
                    every { fixture.provider.quests(player.uniqueId) } returns listOf(home)
                    fixture.daily = QuestTrackingView("play_active", 0, 30, objective = "active")
                    fixture.controller.beginFlowAndOpen(player)
                    val name = if (language == "ru") "Играть без AFK" else "Play without going AFK"
                    val units = if (language == "ru") "Минуты активной игры" else "Minutes of active play"
                    fixture.text().split(name).size shouldBe 2
                    fixture.text().contains("$units · 0/30") shouldBe true
                    fixture.text().contains("Первый дом") shouldBe false
                    exportDialogPreview(fixture.screens.last(), "journal-personal-$language")

                    fixture.available = false
                    fixture.daily = QuestTrackingView("weekly_trail", 12, 180, "play_active", "active", 2)
                    fixture.click("refresh")
                    fixture.text().contains(if (language == "ru") "Играть без AFK, мин · 12/180" else "Stay active (minutes) · 12/180") shouldBe true
                    fixture.text().contains(if (language == "ru") "недоступны" else "unavailable") shouldBe true
                    fixture.click("daily")
                    fixture.dailyOpens shouldBe 1
                }
            } finally { tasks.close() }
        }
    }

    test("journal highlights the tracked story and opens owner details without accepting or tracking") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("QuestJournal")
            val player = paper.addPlayer("JournalReader")
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            try {
                listOf("ru", "en").forEach { language ->
                    val fixture = JournalFixture(plugin, player, tasks, language)
                    fixture.daily = QuestTrackingView("play_active", 0, 30, objective = "active")
                    fixture.controller.beginFlowAndOpen(player)
                    val screen = fixture.screens.last()
                    screen.id shouldBe "ranks.journal"
                    screen.columns shouldBe 2
                    fixture.plain(screen.buttons.first().label).contains("Первое приключение") shouldBe true
                    fixture.text().contains("Найдите капитана") shouldBe true
                    fixture.text().contains(if (language == "ru") "Пройдено шагов · 2 из 3" else "Steps done · 2 of 3") shouldBe true
                    fixture.text().contains("0/30") shouldBe false
                    exportDialogPreview(screen, "quest-journal-$language")
                    fixture.click("story_0")
                    verify(exactly = 1) { fixture.provider.open(player.uniqueId, "adventure") }
                    verify(exactly = 0) { fixture.provider.track(any(), any()) }
                    fixture.controller.open(player)
                    fixture.click("daily")
                    fixture.dailyOpens shouldBe 1
                    fixture.ready = false
                    fixture.controller.open(player)
                    fixture.screens.last().buttons.map { it.id.value } shouldBe listOf("daily", "clan", "refresh")
                    fixture.text().contains(if (language == "ru") "загружаются" else "loading") shouldBe true
                    fixture.available = false
                    fixture.controller.open(player)
                    fixture.text().contains(if (language == "ru") "недоступны" else "unavailable") shouldBe true
                    fixture.click("clan")
                    fixture.clanOpens shouldBe 1
                    fixture.close()
                }
            } finally { tasks.close() }
        }
    }

    test("story pagination dispatches the selected quest by id and never changes tracking") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("QuestPages")
            val player = paper.addPlayer("JournalPages")
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            try {
                JournalFixture(plugin, player, tasks).use { fixture ->
                    val stories = (1..9).map { index ->
                        StoryQuestService.Quest("quest_$index", "Путешествие $index", "Исследуйте маяк.", "Найдите маяк",
                            1, 3, StoryQuestService.Status.ACTIVE, index == 9)
                    }
                    every { fixture.provider.quests(player.uniqueId) } returns stories
                    fixture.controller.beginFlowAndOpen(player)
                    fun entries() = fixture.screens.last().buttons.filter { it.id.value.startsWith("story_") }
                    entries().size shouldBe 4
                    fixture.plain(entries().first().label).contains("Путешествие 9") shouldBe true
                    exportDialogPreview(fixture.screens.last(), "journal-first-ru")
                    fixture.click("previous")
                    entries().size shouldBe 1
                    fixture.plain(entries().first().label).contains("Путешествие 8") shouldBe true
                    exportDialogPreview(fixture.screens.last(), "journal-last-ru")
                    fixture.click("next")
                    fixture.click("next")
                    fixture.plain(entries().first().label).contains("Путешествие 4") shouldBe true
                    fixture.click("story_0")
                    verify(exactly = 1) { fixture.provider.open(player.uniqueId, "quest_4") }
                    verify(exactly = 0) { fixture.provider.track(any(), any()) }
                }
            } finally { tasks.close() }
        }
    }

    test("failed tracking keeps the previous selection and a dismissed save does not reopen the journal") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("QuestJournalSave")
            val player = paper.addPlayer("JournalSaver")
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            try {
                val fixture = JournalFixture(plugin, player, tasks)
                fixture.pending = CompletableFuture()
                fixture.controller.beginFlowAndOpen(player)
                fixture.click("stop_tracking")
                fixture.text().contains("Сохраняю") shouldBe true
                fixture.pending.completeExceptionally(IllegalStateException("fixture storage failure"))
                paper.performTicks(2)
                fixture.text().contains("Не удалось сохранить") shouldBe true
                fixture.screens.last().buttons.any { it.id.value == "stop_tracking" } shouldBe true
                fixture.refreshes shouldBe 0
                fixture.pending = CompletableFuture()
                fixture.click("stop_tracking")
                val afterPending = fixture.screens.size
                fixture.dismiss()
                fixture.pending.complete(null)
                paper.performTicks(2)
                fixture.screens.size shouldBe afterPending
                fixture.refreshes shouldBe 1
                fixture.close()
            } finally { tasks.close() }
        }
    }
})

private class JournalFixture(plugin: Plugin, private val player: Player, tasks: LifecycleTaskScope, language: String = "ru") : AutoCloseable {
    val screens = mutableListOf<PaperDialogScreen>()
    private lateinit var registration: Any
    var ready = true
    var available = true
    var dailyOpens = 0
    var clanOpens = 0
    var refreshes = 0
    var daily: QuestTrackingView? = null
    var pending = CompletableFuture.completedFuture<Void?>(null)
    val provider = mockk<StoryQuestService> {
        every { ready(any()) } answers { this@JournalFixture.ready }
        every { quests(any()) } returns listOf(
            StoryQuestService.Quest("first_home", "Первый дом", "Постройте свой дом.", "", 0, 4, StoryQuestService.Status.AVAILABLE, false),
            StoryQuestService.Quest("adventure", "Первое приключение", "Познакомьтесь с гильдией и островом Примис.", "Найдите капитана", 2, 3, StoryQuestService.Status.ACTIVE, true),
            StoryQuestService.Quest("casino", "Знакомство с казино", "Узнайте правила игр.", "", 0, 6, StoryQuestService.Status.AVAILABLE, false),
            StoryQuestService.Quest("farm", "Первая смена", "Работа на ферме завершена.", "", 2, 2, StoryQuestService.Status.COMPLETED, false),
        )
        every { open(any(), any()) } returns true
        every { track(any(), null) } answers { this@JournalFixture.pending }
    }
    private val presenter: (Player, PaperDialogScreen, Any) -> Unit = { _, screen, session ->
        screens += screen
        registration = session
    }
    private val runtime = PaperDialogRuntime::class.java.declaredConstructors.first { it.parameterCount == 2 }
        .apply { isAccessible = true }.newInstance(plugin, presenter) as PaperDialogRuntime
    private val text = RankLocale.fresh(Path.of("src/main/resources"), { language }, { false })
    private val personal = DailyQuestDialogController(runtime, load = { error("Journal must use cached progress") },
        tasks = tasks, locale = { text }, openRank = {}, openDungeon = { _, _ -> false })
    val controller = QuestJournalDialogController(runtime, { provider.takeIf { available } },
        { dailyOpens++ }, { clanOpens++ }, { daily?.let { personal.journalSummary(player, it) } },
        { refreshes++ }, tasks, { text }, Logger.getLogger("QuestJournalTest"))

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
    fun text(): String = screens.last().body.joinToString("\n") { plain(it.text) }
}
