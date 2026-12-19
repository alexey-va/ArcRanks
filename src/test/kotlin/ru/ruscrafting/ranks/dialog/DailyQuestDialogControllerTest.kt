package ru.ruscrafting.ranks.dialog

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.key.Key
import io.papermc.paper.connection.PlayerGameConnection
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.command.CommandSender
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.ranks.quest.DailyQuest
import ru.ruscrafting.ranks.quest.DailyQuestBoard
import ru.ruscrafting.ranks.quest.DailyQuestProgress
import ru.ruscrafting.ranks.quest.DailyRewardState
import ru.ruscrafting.ranks.quest.QuestMode
import ru.ruscrafting.ranks.quest.QuestPeriod
import ru.ruscrafting.ranks.quest.QuestPlan
import ru.ruscrafting.ranks.quest.QuestReplaceResult
import ru.ruscrafting.ranks.quest.QuestStep
import ru.ruscrafting.ranks.text.RankLocale
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.CompletableFuture

class DailyQuestDialogControllerTest : FunSpec({
    test("clan section remains separate and a failed clan lookup does not hide personal quests") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyClanSection")
            val player = paper.addPlayer("DailyClanViewer")
            val capture = PresenterCapture(export = false)
            val state = ActionState()
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val actualLocale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
            try {
                controller(plugin, CompletableFuture.completedFuture(board(13)), capture, tasks, state, actualLocale,
                    clanFailure = true).beginFlowAndOpen(player)
                paper.performTicks(2)
                val catalog = capture.screens.last()
                catalog.buttons.count { it.id.value.startsWith("goal_") } shouldBe 12
                val body = catalog.body.joinToString("\n") { PlainTextComponentSerializer.plainText().serialize(it.text) }
                body.contains("Клановые · неделя") shouldBe true
                body.contains("Состояние клана сейчас недоступно") shouldBe true
                body.contains("Ваши цели и сроки") shouldBe true
                catalog.buttons.take(2).map { it.id.value } shouldBe listOf("rank", "clan")
                catalog.buttons.any { it.id.value == "clan" } shouldBe true
                click(capture, player, "clan")
                state.clanOpens shouldBe 1
                capture.screens.last().id shouldBe "ranks.clan"
                click(capture, player, capture.screens.last().exitButton!!.id.value)
                paper.performTicks(2)
                capture.screens.last().id shouldBe "ranks.daily"
            } finally { tasks.close() }
        }
    }

    test("catalog is paginated into twelve goal cards and keeps the utility row") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyQuestDialogCatalogTest")
            val player = paper.addPlayer("DailyDialogCatalog")
            val board = board(13)
            val pending = CompletableFuture<DailyQuestBoard>()
            val capture = PresenterCapture()
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            try {
                val controller = controller(plugin, pending, capture, tasks)
                controller.beginFlowAndOpen(player)
                capture.screens.last().id shouldBe "ranks.daily"
                // A command opens a new flow: Core owns the truthful closing footer.
                capture.screens.last().exitButton!!.label shouldBe
                    Component.translatable("mco.notification.dismiss", "Закрыть", NamedTextColor.WHITE)
                pending.complete(board)
                paper.performTicks(2)
                val catalog = capture.screens.last()
                catalog.id shouldBe "ranks.daily"
                catalog.columns shouldBe 2
                catalog.buttons.any { it.id.value == "chest" } shouldBe false
                catalog.buttons.count { it.id.value.startsWith("goal_") } shouldBe 12
                catalog.buttons.any { it.id.value == "next" } shouldBe true
                catalog.buttons.any { it.id.value == "rank" } shouldBe true
            } finally {
                tasks.close()
            }
        }
    }

    test("daily summary keeps two columns and separates quest progress from its reward") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyQuestHierarchy")
            val player = paper.addPlayer("DailyHierarchy")
            val plain = PlainTextComponentSerializer.plainText()
            listOf("no-focus", "long", "en").forEach { sample ->
                val quest = DailyQuest.ALL.first().copy(id = "hierarchy", textId = "harvest", objective = "harvest",
                    target = if (sample == "long") 99999999 else 37,
                    money = if (sample == "long") 1000000 else 125)
                val daily = if (sample == "no-focus") board(8).copy(quests = listOf(DailyQuestProgress(quest, 9)) + board(7).quests)
                    else DailyQuestBoard(LocalDate.of(2026, 10, 23), listOf(DailyQuestProgress(quest, 9)),
                        replacementsLeft = 2, selectedFocus = ru.ruscrafting.ranks.domain.SpecializationPath.FARMING)
                val capture = PresenterCapture(export = false)
                val state = ActionState()
                val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
                try {
                    val actualLocale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { if (sample == "en") "en" else "ru" }, { false })
                    controller(plugin, CompletableFuture.completedFuture(daily), capture, tasks, state, actualLocale).beginFlowAndOpen(player)
                    paper.performTicks(2)
                    val catalog = capture.screens.last()
                    catalog.body[1].width shouldBe 468
                    val text = catalog.body.joinToString(" ") { plain.serialize(it.text) }.replace(Regex("\\p{Co}"), "").replace(Regex("\\s+"), " ")
                    text.contains(if (sample == "en") "Optional for promotion" else "Для ранга необязательны") shouldBe false
                    text.contains(if (sample == "en") "Hover over a quest" else "Наведите на задание") shouldBe false
                    text.contains(if (sample == "en") "Selected path" else "Выбранный путь") shouldBe false
                    catalog.buttons.take(3).map { it.id.value } shouldBe listOf("rank", "clan", "goal_hierarchy")
                    exportDialogPreview(catalog, "daily-$sample")
                    click(capture, player, "goal_hierarchy")
                    val detail = capture.screens.last()
                    val bodies = detail.body.map { plain.serialize(it.text).replace(Regex("\\p{Co}"), "").replace(Regex("\\s+"), " ") }
                    val rewardHeading = bodies.indexOfFirst { it.contains(if (sample == "en") "Quest reward" else "Награда за задание") }
                    (rewardHeading > 0) shouldBe true
                    bodies[rewardHeading - 1].contains(if (sample == "en") "Progress" else "Прогресс") shouldBe true
                    bodies[rewardHeading - 1].contains("💰") shouldBe false
                    bodies[rewardHeading + 1].contains("💰") shouldBe true
                    bodies[rewardHeading + 1].contains(if (sample == "en") "Path progress" else "Развитие пути") shouldBe false
                    detail.buttons.first().id.value shouldBe "track"
                    exportDialogPreview(detail, "daily-detail-$sample")
                    click(capture, player, "track")
                    paper.performTicks(2)
                    state.tracks shouldBe 1
                    state.selected shouldBe "hierarchy"
                } finally { tasks.close() }
            }
        }
    }

    test("rank shortcut keeps the visited daily page in native history") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyQuestRankNavigation")
            val player = paper.addPlayer("DailyRankNavigation")
            val capture = PresenterCapture()
            val state = ActionState()
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            try {
                controller(plugin, CompletableFuture.completedFuture(board(13)), capture, tasks, state).beginFlowAndOpen(player)
                paper.performTicks(2)
                click(capture, player, "next")
                paper.performTicks(2)
                click(capture, player, "rank")
                state.rankOpens shouldBe 1
                capture.screens.last().id shouldBe "ranks.root"
                click(capture, player, capture.screens.last().exitButton!!.id.value)
                paper.performTicks(2)
                capture.screens.last().id shouldBe "ranks.daily"
                capture.screens.last().buttons.first { it.id.value.startsWith("goal_") }.id.value shouldBe "goal_quest_12"
                capture.screens.last().buttons.any { it.id.value == "rank" } shouldBe true
            } finally {
                tasks.close()
            }
        }
    }

    test("detail actions preserve the page and stale config buttons cannot mutate") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyDialogActions")
            val player = paper.addPlayer("DailyActions")
            val capture = PresenterCapture()
            val state = ActionState()
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            try {
                val controller = controller(plugin, CompletableFuture.completedFuture(board(13)), capture, tasks, state)
                controller.beginFlowAndOpen(player)
                paper.performTicks(2)
                click(capture, player, "next")
                paper.performTicks(2)
                click(capture, player, "goal_quest_12")
                capture.screens.last().id shouldBe "ranks.daily.detail"
                capture.screens.last().buttons.any { it.id.value == "chest" } shouldBe false
                click(capture, player, "track")
                paper.performTicks(2)
                state.tracks shouldBe 1
                state.selected shouldBe "quest_12"
                click(capture, player, "replace")
                paper.performTicks(2)
                state.replacements shouldBe 1
                click(capture, player, "daily_footer")
                paper.performTicks(2)
                capture.screens.last().buttons.first { it.id.value.startsWith("goal_") }.id.value shouldBe "goal_quest_12"
                click(capture, player, "goal_quest_12")
                state.generation++
                click(capture, player, "replace")
                state.replacements shouldBe 1
            } finally {
                tasks.close()
            }
        }
    }

    test("quest hover explains the action and monetary reward without opening details") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyQuestTooltipTest")
            val player = paper.addPlayer("DailyTooltip")
            val capture = PresenterCapture(export = false)
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val quest = DailyQuest.ALL.first().copy(textId = "harvest", objective = "harvest", target = 37, money = 125)
            val board = DailyQuestBoard(LocalDate.parse("2026-09-08"), listOf(DailyQuestProgress(quest, 9)))
            try {
                val actualLocale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
                controller(plugin, CompletableFuture.completedFuture(board), capture, tasks, actualLocale = actualLocale).beginFlowAndOpen(player)
                paper.performTicks(2)
                val tooltipComponent = capture.screens.last().buttons.first { it.id.value.startsWith("goal_") }.tooltip
                val tooltip = PlainTextComponentSerializer.plainText().serialize(tooltipComponent)
                tooltip.contains("37") shouldBe true
                tooltip.contains("Соберите зрелый урожай: 37 растений.") shouldBe true
                tooltip.contains("125") shouldBe true
                tooltip.contains("💰") shouldBe true
                tooltip.contains("Открыть подробности") shouldBe false
                tooltip.contains("<target>") shouldBe false
                tooltip.contains("Путь:") shouldBe false
                tooltip.contains("<bonus>") shouldBe false
                tooltip.startsWith("\n") shouldBe true
                tooltip.endsWith("\n") shouldBe true
                tooltip.contains("\n\n") shouldBe true
                tooltip.lines().filter { it.isNotBlank() }.all { it == it.trimStart() } shouldBe true
                val colors = buildList {
                    fun collect(component: Component) {
                        component.color()?.value()?.let(::add)
                        component.children().forEach(::collect)
                    }
                    collect(tooltipComponent)
                }
                (0xb8b8b8 !in colors) shouldBe true
                (0x22d3ee in colors) shouldBe true
                (0xffffff in colors) shouldBe true
                val body = capture.screens.last().body.joinToString { net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(it.text) }
                body.contains("Монеты и прогресс — автоматически") shouldBe false
            } finally {
                tasks.close()
            }
        }
    }

    test("daily and weekly goals share the catalog with truthful deadlines and a key-only weekly reward") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("MixedQuestPeriods")
            val player = paper.addPlayer("MixedQuestViewer")
            val plain = PlainTextComponentSerializer.plainText()
            val daily = DailyQuest.ALL.first().copy(id = "daily_crop", textId = "harvest", objective = "harvest")
            val plan = QuestPlan(QuestMode.ALL, listOf(
                QuestStep("fish:cod", 64, "fish_cod"), QuestStep("fish:salmon", 32, "fish_salmon"),
            ))
            val weekly = daily.copy(id = "weekly_angler", textId = "weekly_angler", objective = "quest.weekly_angler",
                period = QuestPeriod.WEEKLY, target = plan.target, plan = plan, money = 0,
                crateKey = "case_weekly", crateKeyAmount = 1)
            val mixed = DailyQuestBoard(LocalDate.parse("2026-10-28"), listOf(
                DailyQuestProgress(daily, 5), DailyQuestProgress(weekly, 0, stepValues = listOf(12, 3)),
                DailyQuestProgress(daily.copy(id = "tokens_only", money = 0, tokens = 3), 0),
                DailyQuestProgress(daily.copy(id = "no_payout", money = 0), 0),
            ), replacementsLeft = 2)
            for (language in listOf("ru", "en")) {
                val capture = PresenterCapture(export = false)
                val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
                val actualLocale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { language }, { false })
                try {
                    controller(plugin, CompletableFuture.completedFuture(mixed), capture, tasks, actualLocale = actualLocale)
                        .beginFlowAndOpen(player)
                    paper.performTicks(2)
                    val catalog = capture.screens.last()
                    catalog.buttons.take(2).map { it.id.value } shouldBe listOf("rank", "clan")
                    catalog.buttons.any { it.id.value == "tracker" } shouldBe false
                    val catalogText = catalog.body.joinToString(" ") { plain.serialize(it.text) }
                    catalogText.contains(if (language == "ru") "На сегодня" else "For today") shouldBe true
                    catalogText.contains(if (language == "ru") "На неделю" else "For the week") shouldBe true
                    catalogText.contains(if (language == "ru") "11 ч." else "11h") shouldBe true
                    catalogText.contains(if (language == "ru") "4 дн. 11 ч." else "4d 11h") shouldBe true
                    catalogText.contains("2026") shouldBe false
                    val dailyCard = catalog.buttons.single { it.id.value == "goal_daily_crop" }
                    val weeklyCard = catalog.buttons.single { it.id.value == "goal_weekly_angler" }
                    val tokenTooltip = plain.serialize(catalog.buttons.single { it.id.value == "goal_tokens_only" }.tooltip)
                    tokenTooltip.contains("3") shouldBe true
                    tokenTooltip.contains("💰") shouldBe false
                    plain.serialize(dailyCard.label).startsWith(if (language == "ru") "[День]" else "[Daily]") shouldBe true
                    plain.serialize(weeklyCard.label).startsWith(if (language == "ru") "[Неделя]" else "[Weekly]") shouldBe true
                    plain.serialize(dailyCard.tooltip).contains(if (language == "ru") "11 ч." else "11h") shouldBe true
                    val hover = plain.serialize(weeklyCard.tooltip)
                    hover.contains(if (language == "ru") "4 дн. 11 ч." else "4d 11h") shouldBe true
                    hover.contains(if (language == "ru") "продолжить завтра" else "continue tomorrow") shouldBe true
                    hover.contains(if (language == "ru") "1 × ключ «Недельная реликвия»" else "1 × Weekly Relic key") shouldBe true
                    hover.contains("💰") shouldBe false
                    hover.contains(if (language == "ru") "Бонус пути" else "Path bonus") shouldBe false
                    hover.contains("2026") shouldBe false
                    hover.contains(if (language == "ru") "Осталось:" else "Remaining:") shouldBe true
                    exportDialogPreview(catalog, "mixed-periods-$language")

                    click(capture, player, "goal_weekly_angler")
                    val detail = capture.screens.last()
                    detail.buttons.any { it.id.value == "replace" } shouldBe false
                    val body = detail.body.joinToString("\n") { plain.serialize(it.text) }
                    body.contains(if (language == "ru") "при входе в хаб" else "enter the hub") shouldBe true
                    body.contains(if (language == "ru") "Недельная реликвия" else "Weekly Relic") shouldBe true
                    body.contains("💰") shouldBe false
                    body.contains(if (language == "ru") "4 дн. 11 ч." else "4d 11h") shouldBe true
                    body.contains("2026") shouldBe false
                    exportDialogPreview(detail, "mixed-periods-detail-$language")
                    click(capture, player, "daily_footer")
                    paper.performTicks(2)
                    click(capture, player, "goal_no_payout")
                    val noPayout = capture.screens.last().body.joinToString { plain.serialize(it.text) }
                    noPayout.contains(if (language == "ru") "Награда за задание" else "Quest reward") shouldBe false
                    click(capture, player, "daily_footer")
                    paper.performTicks(2)
                    click(capture, player, "goal_daily_crop")
                    capture.screens.last().buttons.any { it.id.value == "replace" } shouldBe true
                } finally { tasks.close() }
            }
        }
    }

    test("detail shows the description and dispatches the current chain step destination") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyMechanicTravel")
            val player = paper.addPlayer("MechanicTraveler")
            val capture = PresenterCapture(export = false)
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val actions = ActionState()
            val plan = ru.ruscrafting.ranks.quest.QuestPlan(ru.ruscrafting.ranks.quest.QuestMode.CHAIN, listOf(
                ru.ruscrafting.ranks.quest.QuestStep("craft", 1, "craft"),
                ru.ruscrafting.ranks.quest.QuestStep("furniture.craft", 1, "furniture_craft"),
            ))
            val quest = DailyQuest.ALL.first().copy(id = "workshop_chain", textId = "furniture_craft", plan = plan, target = 2)
            val board = DailyQuestBoard(LocalDate.parse("2026-10-20"), listOf(DailyQuestProgress(quest, 1, stepValues = listOf(1, 0))))
            try {
                val actualLocale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
                controller(plugin, CompletableFuture.completedFuture(board), capture, tasks, actions, actualLocale).beginFlowAndOpen(player)
                paper.performTicks(2)
                click(capture, player, "goal_workshop_chain")
                val screen = capture.screens.last()
                screen.buttons.single { it.id.value == "travel_workshop" }.closeDialogBeforeAction shouldBe true
                val body = screen.body.joinToString(" ") { PlainTextComponentSerializer.plainText().serialize(it.text) }
                body.contains("мастерской") shouldBe true
                body.contains("Эвана") shouldBe true
                body.contains("daily.furniture_craft.description") shouldBe false
                click(capture, player, "travel_workshop")
                actions.travel shouldBe ("furniture.craft" to "workshop")
            } finally {
                tasks.close()
            }
        }
    }

    test("rare quest is starred in the catalog and detail title") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyQuestRareMarkerTest")
            val player = paper.addPlayer("DailyRareMarker")
            val capture = PresenterCapture(export = false)
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val quest = DailyQuest.ALL.first().copy(
                textId = "harvest",
                objective = "harvest",
                money = 450,
                tokens = 2,
            )
            val board = DailyQuestBoard(LocalDate.parse("2026-09-13"), listOf(DailyQuestProgress(quest, 9)))
            try {
                val actualLocale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
                controller(plugin, CompletableFuture.completedFuture(board), capture, tasks, actualLocale = actualLocale).beginFlowAndOpen(player)
                paper.performTicks(2)

                val card = capture.screens.last().buttons.first { it.id.value.startsWith("goal_") }
                PlainTextComponentSerializer.plainText().serialize(card.label).startsWith("★ ") shouldBe true
                PlainTextComponentSerializer.plainText().serialize(card.tooltip).contains("Редкое задание") shouldBe true

                click(capture, player, "goal_${quest.id}")
                PlainTextComponentSerializer.plainText().serialize(capture.screens.last().title).startsWith("★ ") shouldBe true
            } finally {
                tasks.close()
            }
        }
    }

    test("a generic dungeon step explains the start, entrance and win on the first panel") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DungeonGoalDetails")
            val player = paper.addPlayer("DungeonVisitor")
            val capture = PresenterCapture(export = false)
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val plan = QuestPlan(QuestMode.CHAIN, listOf(QuestStep("craft:torch", 2, "craft_torch"),
                QuestStep("dungeon.complete", 1, "dungeon")))
            val quest = DailyQuest.ALL.first().copy(id = "expedition_supply", textId = "expedition_supply",
                plan = plan, target = 2)
            val board = DailyQuestBoard(LocalDate.parse("2026-10-20"),
                listOf(DailyQuestProgress(quest, 1, stepValues = listOf(2, 0))))
            try {
                for (language in listOf("ru", "en")) {
                    val text = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { language }, { false })
                    controller(plugin, CompletableFuture.completedFuture(board), capture, tasks, ActionState(), text)
                        .beginFlowAndOpen(player)
                    paper.performTicks(2)
                    click(capture, player, "goal_expedition_supply")
                    val detail = capture.screens.last()
                    val first = PlainTextComponentSerializer.plainText().serialize(detail.body.first().text)
                        .replace(Regex("\\p{Co}"), "").replace(Regex("\\s+"), " ")
                    first.contains(if (language == "ru") "любое подземелье" else "any EliteMobs dungeon") shouldBe true
                    first.contains(if (language == "ru") "К подземельям" else "To the dungeons") shouldBe true
                    first.contains("0/1") shouldBe true
                    first.contains("daily.") shouldBe false
                    detail.buttons.any { it.id.value == "dungeon_travel" } shouldBe true
                    exportDialogPreview(detail, "expedition-supply-$language")
                }
            } finally { tasks.close() }
        }
    }

    test("a concrete dungeon goal offers entrance travel and closes the dialog before dispatch") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyQuestDungeonTravelTest")
            val player = paper.addPlayer("DailyDungeonTravel")
            val capture = PresenterCapture(export = false)
            val state = ActionState()
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val quest = DailyQuest.ALL.first().copy(
                id = "dungeon_mines", textId = "dungeon_mines", objective = "dungeon.complete:em_id_the_mines", target = 1,
            )
            try {
                val actualLocale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
                controller(
                    plugin,
                    CompletableFuture.completedFuture(DailyQuestBoard(LocalDate.parse("2026-09-08"), listOf(DailyQuestProgress(quest, 0)))),
                    capture,
                    tasks,
                    state,
                    actualLocale,
                ).beginFlowAndOpen(player)
                paper.performTicks(2)
                click(capture, player, "goal_dungeon_mines")
                val travel = capture.screens.last().buttons.single { it.id.value == "dungeon_travel" }
                travel.closeDialogBeforeAction shouldBe true
                val plain = PlainTextComponentSerializer.plainText()
                plain.serialize(travel.label).contains("Ко входу в подземелье") shouldBe true
                val tooltip = plain.serialize(requireNotNull(travel.tooltip))
                tooltip.contains("ко входу этого подземелья на Спавне") shouldBe true
                tooltip.contains("Для начала прохождения обратитесь к NPC") shouldBe true
                click(capture, player, "dungeon_travel")
                state.dungeonTravels shouldBe 1
                state.dungeonObjective shouldBe "dungeon.complete:em_id_the_mines"
            } finally {
                tasks.close()
            }
        }
    }

    test("a dismissed loading visit cannot reopen from a late board result") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyQuestDialogDismissTest")
            val player = paper.addPlayer("DailyDialogDismiss")
            val pending = CompletableFuture<DailyQuestBoard>()
            val capture = PresenterCapture()
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            try {
                val controller = controller(plugin, pending, capture, tasks)
                controller.beginFlowAndOpen(player)
                val beforeClose = capture.screens.size
                capture.runtime.close(player)
                pending.complete(board(1))
                paper.performTicks(2)
                capture.screens.size shouldBe beforeClose
            } finally {
                tasks.close()
            }
        }
    }

    test("completed distinct fishing collection does not request its unused alternatives") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyQuestDistinctChoice")
            val player = paper.addPlayer("DailyDistinctChoice")
            val capture = PresenterCapture()
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val actualLocale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
            val plan = QuestPlan(QuestMode.DISTINCT, listOf(
                QuestStep("fish:cod", 2, "fish_cod"),
                QuestStep("fish:salmon", 2, "fish_salmon"),
                QuestStep("fish:pufferfish", 1, "fish_pufferfish"),
                QuestStep("fish:tropical_fish", 1, "fish_tropical_fish"),
            ), requiredDistinct = 2)
            val quest = DailyQuest.ALL.first().copy(
                id = "angler_collection", textId = "angler_collection", objective = "quest.angler_collection",
                target = plan.target, plan = plan,
            )
            val plain = PlainTextComponentSerializer.plainText()
            try {
                for (completed in listOf(false, true)) {
                    val state = DailyQuestProgress(quest, if (completed) 2 else 1,
                        rewardState = if (completed) DailyRewardState.GRANTED else null,
                        stepValues = listOf(2, if (completed) 2 else 0, 0, 0))
                    val board = DailyQuestBoard(LocalDate.parse("2026-10-23"), listOf(state))
                    controller(plugin, CompletableFuture.completedFuture(board), capture, tasks, actualLocale = actualLocale)
                        .beginFlowAndOpen(player)
                    paper.performTicks(2)
                    val card = capture.screens.last().buttons.first { it.id.value.startsWith("goal_") }
                    val tooltip = plain.serialize(card.tooltip)
                    tooltip.contains("Достаточно любых 2 из 4 вариантов.") shouldBe true
                    tooltip.contains("Условия выполнены.") shouldBe completed
                    if (completed) {
                        plain.serialize(card.label).contains("2/2") shouldBe true
                        plain.serialize(card.label).contains("0/1") shouldBe false
                        tooltip.contains("Поймайте иглобрюха — не требуется") shouldBe true
                    }
                    click(capture, player, "goal_angler_collection")
                    val body = capture.screens.last().body.joinToString("\n") { plain.serialize(it.text) }
                    body.contains("Достаточно любых 2 из 4 вариантов.") shouldBe true
                    body.contains("Условия выполнены.") shouldBe completed
                    if (completed) {
                        body.contains("Текущий этап:") shouldBe false
                        body.contains("✔ Поймайте треску — 2/2") shouldBe true
                        body.contains("✔ Поймайте лосося — 2/2") shouldBe true
                        body.contains("Поймайте иглобрюха — не требуется") shouldBe true
                        body.contains("Поймайте тропическую рыбу — не требуется") shouldBe true
                        body.contains("0/1") shouldBe false
                    }
                }
            } finally {
                tasks.close()
            }
        }
    }
})

private class PresenterCapture(private val export: Boolean = true) {
    val screens = mutableListOf<PaperDialogScreen>()
    lateinit var runtime: PaperDialogRuntime
    lateinit var registration: Any
    fun present(screen: PaperDialogScreen, registration: Any) {
        if (export) exportDialogPreview(screen)
        screens += screen
        this.registration = registration
    }
}

private fun controller(
    plugin: org.bukkit.plugin.Plugin,
    board: CompletableFuture<DailyQuestBoard>,
    capture: PresenterCapture,
    tasks: LifecycleTaskScope,
    state: ActionState = ActionState(),
    actualLocale: RankLocale? = null,
    clanFailure: Boolean = false,
): DailyQuestDialogController {
    val runtimeCtor = PaperDialogRuntime::class.java.declaredConstructors.first { it.parameterCount == 2 }.apply { isAccessible = true }
    val presenter: (Player, PaperDialogScreen, Any) -> Unit = { _, screen, registration -> capture.present(screen, registration) }
    capture.runtime = runtimeCtor.newInstance(plugin, presenter) as PaperDialogRuntime
    val locale = mockk<RankLocale>()
    every { locale.render(any<String>(), any<CommandSender>(), any<Map<String, Component>>()) } answers { Component.text(firstArg<String>()) }
    every { locale.chat(any<String>(), any<CommandSender>(), any<Map<String, Component>>()) } answers { Component.text(firstArg<String>()) }
    every { locale.renderLines(any(), any(), any()) } returns emptyList()
    every { locale.text(any()) } answers { Component.text(firstArg<Any>().toString()) }
    every { locale.renderQuestTimeRemaining(any(), any(), any()) } returns Component.text("remaining")
    every { locale.renderQuestPeriodHint(any(), any(), any()) } returns Component.text("period hint")
    return DailyQuestDialogController(
        runtime = capture.runtime,
        load = { board },
        now = { (board.getNow(null)?.day ?: LocalDate.parse("2026-10-28")).atTime(13, 0).toInstant(ZoneOffset.UTC) },
        selected = { _, _ -> state.selected },
        track = { _, _, id -> state.tracks++; state.selected = id; CompletableFuture.completedFuture(Unit) },
        diagnose = { _, _ -> null },
        trackingEnabled = { true },
        replace = { _, _, _ -> state.replacements++; CompletableFuture.completedFuture(QuestReplaceResult.UNAVAILABLE) },
        generation = { state.generation },
        tasks = tasks,
        locale = { actualLocale ?: previewLocale() ?: locale },
        openRank = { player ->
            state.rankOpens++
            capture.runtime.openInFlow(player, PaperDialogScreen(title = Component.text("Rank"), buttons = emptyList(), id = "ranks.root"))
        },
        openDungeon = { _, objective -> state.dungeonTravels++; state.dungeonObjective = objective; true },
        travelLocations = { if (it == "furniture.craft") listOf("workshop") else emptyList() },
        travel = { _, objective, location -> state.travel = objective to location; true },
        loadClanQuests = { if (clanFailure) CompletableFuture.failedFuture(IllegalStateException("unavailable")) else CompletableFuture.completedFuture(null) },
        openClanQuests = { player ->
            state.clanOpens++
            capture.runtime.openInFlow(player, PaperDialogScreen(title = Component.text("Clan quests"), buttons = emptyList(), id = "ranks.clan"))
        },
    )
}

private fun board(count: Int): DailyQuestBoard = DailyQuestBoard(
    LocalDate.parse("2026-09-08"),
    (0 until count).map { index ->
        (previewQuests() ?: DailyQuest.ALL).let { pool ->
            val quest = pool[index % pool.size].copy(id = "quest_$index")
            DailyQuestProgress(quest, minOf(index.toLong(), quest.target - 1))
        }
    },
    replacementsLeft = 2,
)

private class ActionState {
    var generation = 1L
    var selected: String? = null
    var tracks = 0
    var replacements = 0
    var dungeonTravels = 0
    var dungeonObjective: String? = null
    var travel: Pair<String, String>? = null
    var rankOpens = 0
    var clanOpens = 0
}

private fun click(capture: PresenterCapture, player: Player, id: String) {
    val keyMethod = capture.registration.javaClass.declaredMethods.first { it.name.startsWith("key") }.apply { isAccessible = true }
    val key = keyMethod.invoke(capture.registration, id) as String
    val connection = mockk<PlayerGameConnection> { every { this@mockk.player } returns player }
    capture.runtime.onCustomClick(mockk {
        every { commonConnection } returns connection
        every { identifier } returns Key.key(key)
        every { dialogResponseView } returns null
    })
}
