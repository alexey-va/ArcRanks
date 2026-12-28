package ru.ruscrafting.ranks.dialog

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.kyori.adventure.key.Key
import io.papermc.paper.connection.PlayerGameConnection
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.command.CommandSender
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.ranks.config.ArcRanksSettings
import ru.ruscrafting.ranks.config.locationsFor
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
    test("a member can use the clan shortcut but a stale action cannot open a former clan") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyClanMember")
            val player = paper.addPlayer("DailyMember")
            val capture = PresenterCapture(export = false)
            val state = ActionState().apply { clanId = "team:7" }
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
            try {
                controller(plugin, CompletableFuture.completedFuture(board(2)), capture, tasks, state, locale)
                    .beginFlowAndOpen(player)
                paper.performTicks(2)
                capture.screens.last().buttons.last().id.value shouldBe "clan"
                click(capture, player, "clan")
                state.clanOpens shouldBe 1
                capture.screens.last().id shouldBe "ranks.clan"
                click(capture, player, capture.screens.last().exitButton!!.id.value)
                paper.performTicks(2)
                state.clanId = null
                click(capture, player, "clan")
                paper.performTicks(2)
                state.clanOpens shouldBe 1
                capture.screens.last().buttons.none { it.id.value == "clan" } shouldBe true
            } finally { tasks.close() }
        }
    }

    test("a failed clan lookup keeps personal quests but hides the clan shortcut") {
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
                catalog.goals().size shouldBe 13
                catalog.buttons.map { it.id.value } shouldBe catalog.goals() + "rank"
                state.clanOpens shouldBe 0
            } finally { tasks.close() }
        }
    }

    test("a daily-only catalog keeps one full-width action per goal and no pagination") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyQuestDialogCatalogTest")
            val player = paper.addPlayer("DailyDialogCatalog")
            val board = board(13)
            val pending = CompletableFuture<DailyQuestBoard>()
            val capture = PresenterCapture()
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            try {
                val controller = controller(plugin, pending, capture, tasks, actualLocale = RankLocale.fresh(
                    java.nio.file.Path.of("src/main/resources"), { "ru" }, { false },
                ))
                controller.beginFlowAndOpen(player)
                capture.screens.last().id shouldBe "ranks.daily"
                // A command opens a new flow: Core owns the truthful closing footer.
                val loading = capture.screens.last().atlasVariant(false)
                PlainTextComponentSerializer.plainText().serialize(loading.exitButton!!.label) shouldBe "Закрыть"
                pending.complete(board)
                paper.performTicks(2)
                val catalog = capture.screens.last()
                catalog.id shouldBe "ranks.daily"
                catalog.columns shouldBe 1
                catalog.buttons.any { it.id.value == "chest" } shouldBe false
                catalog.goals().size shouldBe 13
                catalog.buttons.map { it.id.value } shouldBe catalog.goals() + listOf("rank")
                catalog.buttons.take(13).all { it.width == 290 } shouldBe true
            } finally {
                tasks.close()
            }
        }
    }

    test("one switch reaches all 21 dailies and returns directly to the week") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("WeeklyPages")
            val player = paper.addPlayer("WeeklyPages")
            val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
            val daily = DailyQuest.ALL.first().copy(textId = "harvest", objective = "harvest")
            val weeklies = listOf("weekly_angler", "weekly_miner", "weekly_builder").mapIndexed { index, id ->
                DailyQuestProgress(daily.copy(id = id, period = QuestPeriod.WEEKLY), index.toLong())
            }
            for (count in listOf(0, 6, 21)) {
                val quests = List(count) { index -> DailyQuestProgress(daily.copy(id = "daily_$index"), index.toLong()) }
                val mixed = DailyQuestBoard(LocalDate.parse("2026-10-28"), quests + weeklies)
                val capture = PresenterCapture(export = false)
                val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
                try {
                    controller(plugin, CompletableFuture.completedFuture(mixed), capture, tasks, actualLocale = locale)
                        .beginWeeklyFlowAndOpen(player)
                    paper.performTicks(2)
                    val weekly = capture.screens.last()
                    weekly.goals() shouldBe weeklies.map { "goal_${it.quest.id}" }
                    weekly.buttons.any { it.id.value == "daily" } shouldBe (count > 0)
                    weekly.buttons.any { it.id.value == "weekly" } shouldBe false
                    if (count > 0) {
                        click(capture, player, "daily")
                        paper.performTicks(2)
                        val day = capture.screens.last()
                        day.goals() shouldBe quests.map { "goal_${it.quest.id}" }
                        day.buttons.map { it.id.value } shouldBe day.goals() + listOf("weekly", "rank")
                        click(capture, player, "goal_daily_${count - 1}")
                        capture.screens.last().id shouldBe "ranks.daily.detail"
                        click(capture, player, "daily_footer")
                        paper.performTicks(2)
                        capture.screens.last().goals() shouldBe day.goals()
                        click(capture, player, "weekly")
                        paper.performTicks(2)
                        capture.screens.last().goals() shouldBe weekly.goals()
                    }
                } finally { tasks.close() }
            }
        }
    }

    test("weekly entry has a usable fallback on an empty or daily-only board") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("WeeklyFallback")
            val player = paper.addPlayer("WeeklyFallback")
            val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "en" }, { false })
            for (count in listOf(0, 1)) {
                val capture = PresenterCapture(export = false)
                val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
                try {
                    controller(plugin, CompletableFuture.completedFuture(board(count)), capture, tasks, actualLocale = locale)
                        .beginWeeklyFlowAndOpen(player)
                    paper.performTicks(2)
                    val page = capture.screens.last()
                    page.goals().size shouldBe count
                    page.buttons.filterNot { it.id.value.startsWith("goal_") }
                        .map { it.id.value } shouldBe listOf("rank")
                    page.body.isNotEmpty() shouldBe (count == 0)
                    if (count == 0) exportDialogPreview(page, "daily-empty-en")
                } finally { tasks.close() }
            }
        }
    }

    test("daily entry starts on the player's daily assignments even when the weekly rows arrive first") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("PersonalBoard")
            val player = paper.addPlayer("PersonalBoard")
            val sample = sampleQuestBoard("settler")
            val (daily, weekly) = sample.quests.partition { it.quest.period == QuestPeriod.DAILY }
            val board = sample.copy(quests = weekly + daily)
            val plain = PlainTextComponentSerializer.plainText()
            for (language in listOf("ru", "en")) {
                val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { language }, { false })
                val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
                val capture = PresenterCapture(export = false)
                val state = ActionState().apply { selected = daily.first().quest.id }
                try {
                    controller(plugin, CompletableFuture.completedFuture(board), capture, tasks, state, locale)
                        .beginFlowAndOpen(player)
                    paper.performTicks(2)
                    val first = capture.screens.last()
                    first.goals() shouldBe daily.map { "goal_${it.quest.id}" }
                    val chain = plain.serialize(first.buttons.first().tooltip.atlasVariant())
                    chain.contains(if (language == "ru") "Выполнено целей 0/2" else "Goals completed 0/2") shouldBe true
                    chain.contains("16/32") shouldBe true
                    chain.contains("0%") shouldBe false
                    for (illustrated in listOf(true, false)) {
                        val labels = first.atlasVariant(illustrated).buttons.filter { it.id.value.startsWith("goal_") }.map { plain.serialize(it.label) }
                        labels.first().contains("⚑") shouldBe true
                        labels.any { it.contains("✔") } shouldBe true
                        labels.none { it.contains('…') } shouldBe true
                        if (!illustrated) labels.none { it.contains('') } shouldBe true
                    }
                    exportDialogPreview(first, "personal-$language")
                    click(capture, player, "weekly")
                    paper.performTicks(2)
                    val last = capture.screens.last()
                    last.goals() shouldBe weekly.map { "goal_${it.quest.id}" }
                    exportDialogPreview(last, "personal-weekly-$language")
                } finally { tasks.close() }
            }
        }
    }

    test("the highest rank sees every assigned daily quest exactly once without mixing in weekly rewards") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("QuestListCapacity")
            val player = paper.addPlayer("QuestListCapacity")
            val board = sampleQuestBoard("caesar")
            val daily = board.quests.filter { it.quest.period == QuestPeriod.DAILY }
            daily.size shouldBe 21
            for (language in listOf("ru", "en")) {
                val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { language }, { false })
                val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
                val capture = PresenterCapture(export = false)
                val state = ActionState().apply { selected = daily.first().quest.id }
                try {
                    controller(plugin, CompletableFuture.completedFuture(board), capture, tasks, state, locale)
                        .beginFlowAndOpen(player)
                    paper.performTicks(2)
                    val catalog = capture.screens.last()
                    catalog.goals() shouldBe daily.map { "goal_${it.quest.id}" }
                    catalog.goals().distinct().size shouldBe 21
                    exportDialogPreview(catalog, "personal-max-$language")
                } finally { tasks.close() }
            }
        }
    }

    test("the whole configured catalog keeps each objective reachable through its unique row") {
        val templates = dialogQuestCatalog.pool
        val destinations = ArcRanksSettings.loadFresh(java.nio.file.Path.of("src/main/resources")) { "test-password" }
            .questTravelLocations
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("QuestCatalogPages")
            val player = paper.addPlayer("QuestCatalog")
            for (language in listOf("ru", "en")) {
                val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { language }, { false })
                val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
                val capture = PresenterCapture(export = false)
                val state = ActionState()
                val board = DailyQuestBoard(LocalDate.parse("2026-10-28"), templates.map { DailyQuestProgress(it, 0) },
                    replacementsLeft = 2)
                try {
                    controller(plugin, CompletableFuture.completedFuture(board), capture, tasks, state, locale,
                        travelLocations = destinations::locationsFor)
                        .beginFlowAndOpen(player)
                    paper.performTicks(2)
                    val periods = templates.groupBy { it.period }.toSortedMap().values.toList()
                    for ((index, quests) in periods.withIndex()) {
                        val catalog = capture.screens.last()
                        catalog.goals() shouldBe quests.map { "goal_${it.id}" }
                        exportDialogPreview(catalog, "list-$language-$index")
                        catalog.columns shouldBe 1
                        catalog.buttons.any { it.id.value.startsWith("facts_") } shouldBe false
                        for (quest in quests) {
                            val goal = catalog.buttons.single { it.id.value == "goal_${quest.id}" }
                            goal.width shouldBe 290
                            val plain = PlainTextComponentSerializer.plainText()
                            val label = plain.serialize(goal.label.atlasVariant(false))
                            check("daily." !in label && label.contains("0/")) { "Missing name or counter for ${quest.id}: $label" }
                            check(label.codePoints().noneMatch { Character.getType(it) == Character.PRIVATE_USE.toInt() })
                            val art = plain.serialize(goal.label.atlasVariant())
                            check('…' !in art && art.contains("0/")) { "Truncated row for ${quest.id}" }
                            click(capture, player, goal.id.value)
                            val detail = capture.screens.last()
                            detail.id shouldBe "ranks.daily.detail"
                            val body = detail.atlasVariant(false).body.map { plain.serialize(it.text) }
                            check(body.none { "dialogs.atlas." in it || "daily." in it || "<target>" in it }) {
                                "Unresolved detail for ${quest.id}: $body"
                            }
                            check(body[1].contains("0/${quest.plan?.steps?.first()?.target ?: quest.target}")) {
                                "Missing first objective for ${quest.id}: $body"
                            }
                            if (quest.plan != null) {
                                check(body.none { "Выполните все пункты" in it || "Complete all" in it }) { body }
                                quest.plan.steps.forEachIndexed { index, step ->
                                    check(body[1].lines()[index].contains("0/${step.target}")) { body }
                                }
                            }
                            if (quest.crateKey != null) {
                                check(body.last().contains(if (language == "ru") "Спавн" else "Spawn")) { body }
                            }
                            if (quest.money > 0) check(body.last().contains("+${quest.money}")) { body }
                            if (quest.itemPreset != null) check(body.last().contains("${quest.itemAmount} × ")) { body }
                            if (quest.objective.startsWith("fish") || quest.plan?.steps?.any { it.objective.startsWith("fish") } == true) {
                                check(body[1].contains("/fish off") && "/fish on" !in body[1]) { body }
                            }
                            exportDialogPreview(detail, "objective-$language-${quest.id}")
                            click(capture, player, "daily_footer")
                            paper.performTicks(2)
                            capture.screens.last().goals() shouldBe catalog.goals()
                        }
                        if (index < periods.lastIndex) {
                            click(capture, player, "weekly")
                            paper.performTicks(2)
                        }
                    }
                    state.tracks shouldBe 0
                    state.replacements shouldBe 0
                } finally { tasks.close() }
            }
        }
    }

    test("a single row exposes name, progress and reward, while details separate progress from payout") {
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
                    catalog.body.isEmpty() shouldBe true
                    val text = plain.serialize(catalog.title.atlasVariant(false))
                    text.contains(if (sample == "en") "Optional for promotion" else "Для ранга необязательны") shouldBe false
                    text.contains(if (sample == "en") "Hover over a quest" else "Наведите на задание") shouldBe false
                    text.contains(if (sample == "en") "Selected path" else "Выбранный путь") shouldBe false
                    val row = catalog.buttons.single { it.id.value == "goal_hierarchy" }
                    val facts = plain.serialize(row.label.atlasVariant(false))
                    facts.contains(if (sample == "en") "Harvest" else "Собрать") shouldBe true
                    facts.contains("9/${quest.target}") shouldBe true
                    facts.contains("💰") shouldBe true
                    exportDialogPreview(catalog, "daily-$sample")
                    click(capture, player, "goal_hierarchy")
                    val detail = capture.screens.last()
                    val bodies = detail.atlasVariant(false).body.map { plain.serialize(it.text) }
                    val heading = if (sample == "en") "Reward" else "Награда"
                    bodies.first().contains(if (sample == "en") "Progress" else "Прогресс") shouldBe true
                    bodies.first().contains("💰") shouldBe false
                    val rewards = bodies.last()
                    bodies.size shouldBe 3
                    rewards.startsWith(heading) shouldBe true
                    (rewards.indexOf("💰") > rewards.indexOf(heading)) shouldBe true
                    rewards.contains(if (sample == "en") "Path progress" else "Развитие пути") shouldBe false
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

    test("rank shortcut keeps the weekly list in native history") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("DailyQuestRankNavigation")
            val player = paper.addPlayer("DailyRankNavigation")
            val capture = PresenterCapture()
            val state = ActionState()
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            try {
                val board = sampleQuestBoard("caesar")
                controller(plugin, CompletableFuture.completedFuture(board), capture, tasks, state).beginFlowAndOpen(player)
                paper.performTicks(2)
                click(capture, player, "weekly")
                paper.performTicks(2)
                val weekly = capture.screens.last().goals()
                weekly.size shouldBe 3
                click(capture, player, "rank")
                state.rankOpens shouldBe 1
                capture.screens.last().id shouldBe "ranks.root"
                click(capture, player, capture.screens.last().exitButton!!.id.value)
                paper.performTicks(2)
                capture.screens.last().id shouldBe "ranks.daily"
                capture.screens.last().goals() shouldBe weekly
                capture.screens.last().buttons.any { it.id.value == "rank" } shouldBe true
            } finally {
                tasks.close()
            }
        }
    }

    test("detail actions preserve the full list and stale config buttons cannot mutate") {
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
                val goals = capture.screens.last().goals()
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
                capture.screens.last().goals() shouldBe goals
                click(capture, player, "goal_quest_12")
                state.generation++
                click(capture, player, "replace")
                state.replacements shouldBe 1
            } finally {
                tasks.close()
            }
        }
    }

    test("refreshing after a daily replacement cannot select a new weekly assignment") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("QuestReplacementPeriod")
            val player = paper.addPlayer("ReplacePeriod")
            val initial = board(1)
            val old = initial.quests.single().quest
            val refreshed = initial.copy(quests = listOf(
                DailyQuestProgress(old.copy(id = "new_week", period = QuestPeriod.WEEKLY), 0),
                DailyQuestProgress(old.copy(id = "new_day"), 0),
            ))
            val capture = PresenterCapture(export = false)
            val state = ActionState()
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            try {
                controller(plugin, CompletableFuture.completedFuture(initial), capture, tasks, state, replacement = refreshed)
                    .beginFlowAndOpen(player)
                paper.performTicks(2)
                click(capture, player, "goal_${old.id}")
                click(capture, player, "replace")
                paper.performTicks(2)
                click(capture, player, "track")
                paper.performTicks(2)
                state.selected shouldBe "new_day"
                click(capture, player, "daily_footer")
                paper.performTicks(2)
                capture.screens.last().goals() shouldBe listOf("goal_new_day")
            } finally { tasks.close() }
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
                val body = capture.screens.last().body.joinToString { net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(it.text.atlasVariant(false)) }
                body.contains("Монеты и прогресс — автоматически") shouldBe false
            } finally {
                tasks.close()
            }
        }
    }

    test("daily and weekly goals share the catalog as separate lists with truthful deadlines and a key-only reward") {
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
                    catalog.buttons.takeLast(2).map { it.id.value } shouldBe listOf("weekly", "rank")
                    catalog.buttons.any { it.id.value == "tracker" } shouldBe false
                    catalog.goals() shouldBe listOf("goal_daily_crop", "goal_tokens_only", "goal_no_payout")
                    val catalogText = plain.serialize(catalog.title.atlasVariant(false))
                    catalogText.contains(if (language == "ru") "На день" else "Daily") shouldBe true
                    catalogText.contains("✔ 0/3") shouldBe true
                    catalogText.contains(if (language == "ru") "11 ч." else "11h") shouldBe true
                    catalogText.contains("2026") shouldBe false
                    val dailyCard = catalog.buttons.single { it.id.value == "goal_daily_crop" }
                    val tokenTip = catalog.buttons.single { it.id.value == "goal_tokens_only" }.tooltip
                    val tokenTooltip = plain.serialize(tokenTip.atlasVariant())
                    tokenTooltip.contains("3") shouldBe true
                    tokenTooltip.contains("💰") shouldBe false
                    val fallback = plain.serialize(tokenTip.atlasVariant(false))
                    fallback.contains(if (language == "ru") "+3 жет." else "+3 tokens") shouldBe true
                    fallback.contains('') shouldBe false
                    plain.serialize(dailyCard.tooltip).contains(if (language == "ru") "11 ч." else "11h") shouldBe true
                    click(capture, player, "weekly")
                    paper.performTicks(2)
                    val weeklyPage = capture.screens.last()
                    weeklyPage.goals() shouldBe listOf("goal_weekly_angler")
                    val weekText = plain.serialize(weeklyPage.title.atlasVariant(false))
                    weekText.contains(if (language == "ru") "На неделю" else "Weekly") shouldBe true
                    weekText.contains("✔ 0/1") shouldBe true
                    weekText.contains(if (language == "ru") "4 дн. 11 ч." else "4d 11h") shouldBe true
                    val weeklyCard = weeklyPage.buttons.single { it.id.value == "goal_weekly_angler" }
                    exportDialogPreview(weeklyPage, "weekly-$language")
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
                    val body = detail.body.joinToString("\n") { plain.serialize(it.text.atlasVariant(false)) }
                    body.contains(if (language == "ru") "при входе на Спавн" else "Enter Spawn") shouldBe true
                    body.contains(if (language == "ru") "Недельная реликвия" else "Weekly Relic") shouldBe true
                    body.contains("💰") shouldBe false
                    body.contains(if (language == "ru") "4 дн. 11 ч." else "4d 11h") shouldBe true
                    body.contains("2026") shouldBe false
                    exportDialogPreview(detail, "mixed-periods-detail-$language")
                    click(capture, player, "daily_footer")
                    paper.performTicks(2)
                    capture.screens.last().goals() shouldBe weeklyPage.goals()
                    click(capture, player, "daily")
                    paper.performTicks(2)
                    capture.screens.last().goals() shouldBe catalog.goals()
                    click(capture, player, "goal_no_payout")
                    val noPayout = capture.screens.last().body.joinToString { plain.serialize(it.text.atlasVariant(false)) }
                    noPayout.contains(if (language == "ru") "Награда" else "Reward") shouldBe false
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
                val body = screen.body.joinToString(" ") { PlainTextComponentSerializer.plainText().serialize(it.text.atlasVariant(false)) }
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
                money = 1400,
                tokens = 2,
            )
            val board = DailyQuestBoard(LocalDate.parse("2026-09-13"), listOf(DailyQuestProgress(quest, 9)))
            try {
                val actualLocale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
                controller(plugin, CompletableFuture.completedFuture(board), capture, tasks, actualLocale = actualLocale).beginFlowAndOpen(player)
                paper.performTicks(2)

                val card = capture.screens.last().buttons.first { it.id.value.startsWith("goal_") }
                PlainTextComponentSerializer.plainText().serialize(card.label.atlasVariant(false)).startsWith("★ ") shouldBe true
                val tip = PlainTextComponentSerializer.plainText().serialize(card.tooltip)
                tip.contains("Редкое задание") shouldBe true
                tip.contains("+1400💰") shouldBe true
                tip.contains("Жетоны +2") shouldBe true
                tip.contains("жетон(ов)") shouldBe false

                click(capture, player, "goal_${quest.id}")
                val detail = capture.screens.last().atlasVariant(false)
                val plain = PlainTextComponentSerializer.plainText()
                plain.serialize(detail.title).startsWith("★ ") shouldBe true
                val reward = plain.serialize(detail.body.last().text)
                reward.contains("+1400💰") shouldBe true
                reward.contains("Жетоны +2") shouldBe true
                exportDialogPreview(capture.screens.last(), "rare-harvest-ru")
            } finally {
                tasks.close()
            }
        }
    }

    test("a finished challenge distinguishes its included bonus and payout status") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("QuestChallengeReceipt")
            val player = paper.addPlayer("ChallengePlayer")
            val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
            val quest = dialogQuestCatalog.pool.single { it.id == "dungeon_challenge" }
            val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
            try {
                for (payout in DailyRewardState.entries) {
                    val capture = PresenterCapture(export = false)
                    val value = if (payout == DailyRewardState.PENDING) 0L else quest.target
                    val progress = DailyQuestProgress(quest, quest.target, payout, challengeValue = value)
                    val board = DailyQuestBoard(LocalDate.parse("2026-10-28"), listOf(progress))
                    controller(plugin, CompletableFuture.completedFuture(board), capture, tasks, actualLocale = locale)
                        .beginFlowAndOpen(player)
                    paper.performTicks(2)
                    click(capture, player, "goal_${quest.id}")
                    val detail = capture.screens.last()
                    val reward = PlainTextComponentSerializer.plainText().serialize(detail.body.last().text.atlasVariant(false))
                    reward.contains("+${quest.payoutMoneyIncludingEarnedChallenge(value)}💰") shouldBe true
                    reward.contains(if (value == 0L) "Без бонуса" else "монет учтён") shouldBe true
                    reward.contains(when (payout) {
                        DailyRewardState.GRANTED -> "все награды начислены"
                        DailyRewardState.PENDING -> "награда выдаётся"
                        DailyRewardState.RECOVERY -> "Сообщите администрации"
                    }) shouldBe true
                    detail.buttons.isEmpty() shouldBe true
                    exportDialogPreview(detail, "challenge-${payout.name.lowercase()}-ru")
                }
            } finally { tasks.close() }
        }
    }

    test("a generic dungeon step explains the start, entrance and win in the objective panel") {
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
                    val first = PlainTextComponentSerializer.plainText().serialize(detail.body[1].text.atlasVariant(false))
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
                plain.serialize(travel.label.atlasVariant(false)).contains("Ко входу в подземелье") shouldBe true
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
                val controller = controller(plugin, pending, capture, tasks, actualLocale = RankLocale.fresh(
                    java.nio.file.Path.of("src/main/resources"), { "ru" }, { false },
                ))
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
                        plain.serialize(card.label.atlasVariant(false)).contains("2/2") shouldBe true
                        plain.serialize(card.label.atlasVariant(false)).contains("0/1") shouldBe false
                        tooltip.contains("Поймайте иглобрюха") shouldBe false
                    }
                    click(capture, player, "goal_angler_collection")
                    val body = capture.screens.last().body.joinToString("\n") { plain.serialize(it.text.atlasVariant(false)) }
                    body.contains("Достаточно любых 2 из 4 вариантов.") shouldBe true
                    body.contains("не требуется") shouldBe completed
                    body.contains("обычной удочкой") shouldBe true
                    if (completed) {
                        body.contains("Текущий этап:") shouldBe false
                        body.contains("✔ Треска 2/2") shouldBe true
                        body.contains("✔ Лосось 2/2") shouldBe true
                        body.contains("Иглобрюх не требуется") shouldBe true
                        body.contains("Тропическая рыба не требуется") shouldBe true
                        body.contains("0/1") shouldBe false
                    }
                }
            } finally {
                tasks.close()
            }
        }
    }
})

private fun PaperDialogScreen.goals() = buttons.map { it.id.value }.filter { it.startsWith("goal_") }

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
    replacement: DailyQuestBoard? = null,
    travelLocations: (String) -> List<String> = { if (it == "furniture.craft") listOf("workshop") else emptyList() },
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
        load = { if (state.replacements > 0 && replacement != null) CompletableFuture.completedFuture(replacement) else board },
        now = { (board.getNow(null)?.day ?: LocalDate.parse("2026-10-28")).atTime(13, 0).toInstant(ZoneOffset.UTC) },
        selected = { _, _ -> state.selected },
        track = { _, _, id -> state.tracks++; state.selected = id; CompletableFuture.completedFuture(Unit) },
        diagnose = { _, _ -> null },
        trackingEnabled = { true },
        replace = { _, _, _ ->
            state.replacements++
            CompletableFuture.completedFuture(if (replacement == null) QuestReplaceResult.UNAVAILABLE else QuestReplaceResult.REPLACED)
        },
        generation = { state.generation },
        tasks = tasks,
        locale = { actualLocale ?: previewLocale() ?: locale },
        openRank = { player ->
            state.rankOpens++
            capture.runtime.openInFlow(player, PaperDialogScreen(title = Component.text("Rank"), buttons = emptyList(), id = "ranks.root"))
        },
        openDungeon = { _, objective -> state.dungeonTravels++; state.dungeonObjective = objective; true },
        travelLocations = travelLocations,
        travel = { _, objective, location -> state.travel = objective to location; true },
        clanId = { if (clanFailure) "team:7" else state.clanId },
        loadClanQuests = {
            if (clanFailure) CompletableFuture.failedFuture(IllegalStateException("unavailable"))
            else CompletableFuture.completedFuture(clanBoard())
        },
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
    var clanId: String? = null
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
