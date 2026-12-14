package ru.ruscrafting.ranks.dialog

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import io.mockk.just
import io.mockk.Runs
import net.kyori.adventure.text.Component
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.ShadowColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.entity.Player
import io.papermc.paper.connection.PlayerGameConnection
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.ranks.admin.AdminProgressService
import ru.ruscrafting.ranks.analytics.AnalyticsService
import ru.ruscrafting.ranks.analytics.TelemetryHealthSnapshot
import ru.ruscrafting.ranks.config.ArcRanksSettings
import ru.ruscrafting.ranks.domain.*
import ru.ruscrafting.ranks.perk.*
import ru.ruscrafting.ranks.promotion.PromotionPaymentStatus
import ru.ruscrafting.ranks.promotion.PromotionResult
import ru.ruscrafting.ranks.promotion.PromotionService
import ru.ruscrafting.ranks.rankstate.RankState
import ru.ruscrafting.ranks.service.RankPlayerService
import ru.ruscrafting.ranks.service.RankPlayerSnapshot
import ru.ruscrafting.ranks.text.RankLocale
import java.util.concurrent.CompletableFuture

class RankDialogControllerLifecycleTest : FunSpec({
    test("rank overview and direct purchase use the same progress quote and payment gates in both locales") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("RankQuote")
            val player = paper.addPlayer("RankQuote")
            val permit = player.addAttachment(plugin, "arcranks.rankup", true)
            val catalog = rankCatalog()
            val target = catalog.require(RankId("prince"))
            val current = catalog.require(RankId("count"))
            val goal = target.earlyGoals.entries.first()
            val players = mockk<RankPlayerService>()
            for (lang in listOf("ru", "en")) {
                val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { lang }, { false })
                for (state in listOf("full", "early", "time", "partial", "short", "unavailable", "denied", "authorized", "checking", "top")) {
                    permit.setPermission("arcranks.rankup", state != "denied")
                    val minutes = when (state) {
                        "time" -> target.earlyMinutes - 1
                        "partial", "early" -> target.earlyMinutes
                        else -> target.activeMinutesRequired + 14 * 60
                    }
                    val progress = ProgressSnapshot(mapOf(
                        ProgressMetric.ACTIVE_MINUTES to minutes,
                        goal.key to when (state) {
                            "early", "time" -> goal.value
                            "partial" -> goal.value - 1
                            else -> 0L
                        },
                    ))
                    val rankId = if (state == "top") catalog.ranks.last().id else current.id
                    val snapshot = snapshot().copy(
                        rankState = RankState.Exact(rankId),
                        evaluation = RankEvaluator(catalog).evaluate(rankId, progress),
                        profile = PlayerProgressProfile(progress, SpecializationPath.FARMING),
                    )
                    every { players.load(player.uniqueId) } returns CompletableFuture.completedFuture(snapshot)
                    val capture = RankPresenterCapture()
                    val money = when (state) {
                        "short", "authorized", "checking" -> 0.25
                        "unavailable" -> null
                        else -> target.priceCoins.toDouble()
                    }
                    val status = when (state) {
                        "authorized" -> PromotionPaymentStatus.AUTHORIZED
                        "checking" -> PromotionPaymentStatus.CHECKING
                        else -> PromotionPaymentStatus.DUE
                    }
                    val harness = controller(plugin, players, capture, actualLocale = locale, balance = money, status = status)
                    harness.controller.beginFlowAndOpen(player)
                    paper.performTicks(2)
                    val root = capture.screens.last()
                    val text = root.words()
                    root.id shouldBe "ranks.root"
                    root.emblems() shouldBe listOf(if (state == "top") 0x10B008 else 0x10B006)
                    text.contains(plainText(locale.render(catalog.require(rankId).displayNameKey))) shouldBe true
                    root.buttons.map { it.id.value }.containsAll(listOf("benefits", "perks", "daily_quests")) shouldBe true
                    root.buttons.any { it.id.value == "paths" } shouldBe false
                    val ready = state in setOf("full", "early", "authorized")
                    root.buttons.any { it.id.value == "promote" } shouldBe ready
                    val early = minutes < target.activeMinutesRequired && state != "top"
                    target.earlyGoals.keys.forEach { metric ->
                        val label = plainText(locale.render("rank-trials.${metric.name.lowercase()}"))
                        text.contains(label) shouldBe early
                    }
                    if (state == "short") {
                        text.contains("74 999.75💰") shouldBe true
                        text.contains("0.25💰") shouldBe true
                    }
                    if (state == "partial") {
                        val lines = plainText(root.body.single { plainText(it.text).contains("49 / 50") }.text).lines()
                        lines[1] shouldBe ""
                        lines.size shouldBe target.earlyGoals.size + 4 // heading, blank line and two borders
                        val counterRow = lines.single { it.contains("49 / 50") }
                        val width = requireNotNull(DialogTextLayout.naturalWidth(Component.text(counterRow)))
                        (width < 200 && width < root.body.first().width) shouldBe true
                    }
                    if (state == "full") {
                        text.contains("274") shouldBe true
                        text.contains("260") shouldBe true
                    }
                    if (state == "checking") text.contains(plainText(locale.render("dialogs.purchase.uncertain"))) shouldBe true
                    exportDialogPreview(root, "rank-$state-$lang")
                    harness.controller.beginPromotion(player)
                    paper.performTicks(2)
                    val confirm = capture.screens.last()
                    confirm.id shouldBe "ranks.purchase"
                    confirm.emblems() shouldBe if (state == "top") emptyList() else listOf(0x10B007)
                    confirm.buttons.any { it.id.value == "confirm" } shouldBe ready
                    if (state == "full") {
                        confirm.words().contains(plainText(locale.render(target.displayNameKey))) shouldBe true
                        plainText(confirm.buttons.single().label).contains("75 000💰") shouldBe true
                        exportDialogPreview(confirm, "rank-confirm-$lang")
                    }
                    if (state == "authorized") {
                        plainText(confirm.buttons.single().label).contains(plainText(locale.render("dialogs.purchase.finish"))) shouldBe true
                        confirm.words().contains("75 000💰") shouldBe false
                    }
                    if (state == "partial") confirm.words().contains("${goal.value - 1} / ${goal.value}") shouldBe true
                    verify(exactly = 0) { harness.promotions.promote(any(), any(), any(), any()) }
                }
            }
        }
    }

    test("every rank has its own centred emblem and a readable name, including the final rank") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("RankEmblems")
            val player = paper.addPlayer("RankEmblems")
            player.addAttachment(plugin, "arcranks.rankup", true)
            val players = mockk<RankPlayerService>()
            val catalog = rankCatalog()
            val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
            val capture = RankPresenterCapture()
            val harness = controller(plugin, players, capture, actualLocale = locale, balance = 201.0)
            val ids = listOf("settler", "peasant", "citizen", "artisan", "knight", "baron", "count", "prince", "caesar")
            ids.forEachIndexed { index, key ->
                val rank = catalog.require(RankId(key))
                val progress = ProgressSnapshot(mapOf(ProgressMetric.ACTIVE_MINUTES to 1369L))
                val current = snapshot().copy(
                    rankState = RankState.Exact(rank.id),
                    evaluation = RankEvaluator(catalog).evaluate(rank.id, progress),
                )
                every { players.load(player.uniqueId) } returns CompletableFuture.completedFuture(current)
                harness.controller.beginFlowAndOpen(player)
                paper.performTicks(2)
                val root = capture.screens.last()
                root.emblems() shouldBe listOf(0x10B000 + index)
                val header = root.body.first().text
                val art = header.children().first()
                art.font() shouldBe Key.key("arc:rank_emblems")
                art.shadowColor() shouldBe net.kyori.adventure.text.format.ShadowColor.none()
                val lines = plainText(header).lines()
                lines.indexOfFirst { it.contains(plainText(locale.render(rank.displayNameKey))) } shouldBe 8
                lines[9] shouldBe ""
                // The first row of the panel must stay in this message to avoid a second widget gap.
                lines[10].isNotEmpty() shouldBe true
                exportDialogPreview(root, "overview-$key")
            }
            val fallback = RankEmblems.heading(RankId("custom"), Component.text("Custom"), PaperDialogBody(Component.text("Next")))
            val fallbackLines = plainText(fallback.text).lines()
            fallbackLines.first().contains("Custom") shouldBe true
            fallbackLines.drop(1) shouldBe listOf("", "Next")
            verify(exactly = 0) { harness.promotions.promote(any(), any(), any(), any()) }
        }
    }

    test("rank catalog labels keep their states and open the correct details with small emblems") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("RankButtonEmblems")
            val player = paper.addPlayer("RankButtonEmblems")
            val catalog = rankCatalog()
            val ids = listOf("settler", "peasant", "citizen", "artisan", "knight", "baron", "count", "prince", "caesar")
            val players = mockk<RankPlayerService>()
            val snapshot = snapshot()
            for ((currentIndex, language) in listOf(0 to "ru", 3 to "ru", 8 to "ru", 3 to "en")) {
                val current = RankId(ids[currentIndex])
                every { players.load(player.uniqueId) } returns CompletableFuture.completedFuture(snapshot.copy(
                    rankState = RankState.Exact(current),
                    evaluation = RankEvaluator(catalog).evaluate(current, snapshot.profile.progress),
                ))
                val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { language }, { false })
                val capture = RankPresenterCapture()
                val harness = controller(plugin, players, capture, actualLocale = locale)
                harness.controller.beginFlowAndOpen(player)
                paper.performTicks(2)
                click(harness, player, "benefits")

                val menu = capture.screens.last()
                menu.id shouldBe "ranks.benefits"
                menu.columns shouldBe 3
                menu.body.single().width shouldBe 460
                menu.buttons.chunked(menu.columns).forEach { row ->
                    (row.sumOf { it.width } + (row.size - 1) * 2 + 20 <= 480) shouldBe true
                }
                menu.buttons.map { it.id.value } shouldBe ids.map { "rank_$it" }
                menu.buttons.forEachIndexed { index, button ->
                    val state = when {
                        index < currentIndex -> "completed"
                        index == currentIndex -> "current"
                        index == currentIndex + 1 -> "next"
                        else -> "locked"
                    }
                    val status = plainText(locale.render("dialogs.benefits.$state"))
                    val name = plainText(locale.render(catalog.ranks[index].displayNameKey))
                    val codePoint = 0x10B010 + index
                    val glyph = String(Character.toChars(codePoint))
                    val icon = button.label.children().first()
                    plainText(icon) shouldBe glyph
                    icon.font() shouldBe Key.key("arc:rank_buttons")
                    icon.color() shouldBe NamedTextColor.WHITE
                    icon.shadowColor() shouldBe ShadowColor.none()
                    icon.decoration(TextDecoration.ITALIC) shouldBe TextDecoration.State.FALSE
                    icon.decoration(TextDecoration.BOLD) shouldBe TextDecoration.State.FALSE
                    button.label.font() shouldBe null
                    button.width shouldBe 152
                    plainText(button.label) shouldBe "$glyph $status $name ›"
                    button.tooltip shouldBe locale.render("dialogs.benefits.open-tooltip")
                }
                exportDialogPreview(menu, "catalog-${current.value}-$language")

                click(harness, player, "rank_knight")
                val details = capture.screens.last()
                details.id shouldBe "ranks.benefits.detail"
                plainText(details.title) shouldBe plainText(locale.render(catalog.ranks[4].displayNameKey))
                details.emblems() shouldBe listOf(0x10B004)
                click(harness, player, "back_benefits")
                paper.performTicks(2)
                capture.screens.last().id shouldBe menu.id
                capture.screens.last().buttons.map { it.label } shouldBe menu.buttons.map { it.label }
                verify(exactly = 0) { harness.promotions.promote(any(), any(), any(), any()) }
            }
        }
    }

    test("a shorter catalog keeps its button layout and a custom rank has a plain label") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("CustomRankButtons")
            val player = paper.addPlayer("CustomRankButtons")
            val custom = rankCatalog().ranks.first().copy(id = RankId("custom"))
            val catalog = RankCatalog(listOf(custom))
            val players = mockk<RankPlayerService>()
            val snapshot = snapshot()
            every { players.load(player.uniqueId) } returns CompletableFuture.completedFuture(snapshot.copy(
                rankState = RankState.Exact(custom.id),
                evaluation = RankEvaluator(catalog).evaluate(custom.id, snapshot.profile.progress),
            ))
            val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
            val capture = RankPresenterCapture()
            val harness = controller(plugin, players, capture, actualLocale = locale, catalog = catalog)
            harness.controller.beginFlowAndOpen(player)
            paper.performTicks(2)
            click(harness, player, "benefits")

            val menu = capture.screens.last()
            menu.columns shouldBe 2
            val button = menu.buttons.single()
            button.id.value shouldBe "rank_custom"
            button.width shouldBe 230
            val state = plainText(locale.render("dialogs.benefits.current"))
            val name = plainText(locale.render(custom.displayNameKey))
            plainText(button.label) shouldBe "$state $name ›"
        }
    }

    test("rank balance is compact without rounding up to the exact purchase price") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("RankBalance")
            val player = paper.addPlayer("RankBalance")
            player.addAttachment(plugin, "arcranks.rankup", true)
            val id = RankId("citizen")
            val progress = ProgressSnapshot(mapOf(ProgressMetric.ACTIVE_MINUTES to 144 * 60L + 58))
            val citizen = snapshot().copy(
                rankState = RankState.Exact(id),
                evaluation = RankEvaluator(rankCatalog()).evaluate(id, progress),
                profile = PlayerProgressProfile(progress, SpecializationPath.FARMING),
            )
            val players = mockk<RankPlayerService>()
            every { players.load(player.uniqueId) } returns CompletableFuture.completedFuture(citizen)
            val capture = RankPresenterCapture()
            val harness = controller(plugin, players, capture)
            fun overview(balance: Double): PaperDialogScreen {
                every { harness.promotions.balance(player.uniqueId) } returns CompletableFuture.completedFuture(balance)
                harness.controller.beginFlowAndOpen(player)
                paper.performTicks(2)
                return capture.screens.last()
            }
            val rich = overview(70_815_703.3691198)
            exportDialogPreview(rich, "rank-citizen-ru")
            rich.words().contains("5 000💰") shouldBe true
            rich.words().contains("70M💰") shouldBe true
            overview(1_000_000.0).words().contains("1M💰") shouldBe true
            overview(999_999.999).words().contains("999 999.99💰") shouldBe true
            overview(0.001).words().contains("<0.01💰") shouldBe true
            val almost = overview(4_999.9999)
            almost.words().contains("4 999.99💰") shouldBe true
            almost.words().contains("0.0001💰") shouldBe true
            almost.buttons.any { it.id.value == "promote" } shouldBe false
            overview(5_000.0).buttons.any { it.id.value == "promote" } shouldBe true
        }
    }

    test("cancel keeps the balance untouched and confirmation sends only the displayed rank and price once") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("RankConfirmation")
            val player = paper.addPlayer("RankConfirmation")
            player.addAttachment(plugin, "arcranks.rankup", true)
            val catalog = rankCatalog()
            val id = catalog.ranks.first().id
            val target = catalog.next(id)!!
            val ready = snapshot().copy(evaluation = RankEvaluator(catalog).evaluate(id,
                ProgressSnapshot(mapOf(ProgressMetric.ACTIVE_MINUTES to target.activeMinutesRequired))))
            val players = mockk<RankPlayerService>()
            every { players.load(player.uniqueId) } returns CompletableFuture.completedFuture(ready)
            val capture = RankPresenterCapture()
            val harness = controller(plugin, players, capture)
            every { harness.promotions.promote(player.uniqueId, target.id, target.priceCoins, true) } returns
                CompletableFuture.completedFuture(PromotionResult.StaleConfirmation)
            harness.controller.beginFlowAndOpen(player)
            paper.performTicks(2)
            repeat(3) {
                click(harness, player, "promote")
                paper.performTicks(2)
                capture.screens.last().id shouldBe "ranks.purchase"
                click(harness, player, "cancel")
                paper.performTicks(2)
                capture.screens.last().id shouldBe "ranks.root"
            }
            verify(exactly = 0) { harness.promotions.promote(any(), any(), any(), any()) }
            click(harness, player, "promote")
            paper.performTicks(2)
            val old = capture.registrations.last()
            click(harness, player, "confirm", old)
            click(harness, player, "confirm", old)
            paper.performTicks(4)
            verify(exactly = 1) { harness.promotions.promote(player.uniqueId, target.id, target.priceCoins, true) }
            capture.screens.last().id shouldBe "ranks.root"
            capture.screens.last().words().contains("Ранг или цена изменились") shouldBe true
        }
    }

    test("all rank sections and perk categories keep useful data in aligned bodies") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("RankCards")
            val player = paper.addPlayer("RankCards")
            val players = mockk<RankPlayerService>()
            every { players.load(player.uniqueId) } returns CompletableFuture.completedFuture(snapshot())
            val capture = RankPresenterCapture()
            val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
            val harness = controller(plugin, players, capture, actualLocale = locale)
            val catalog = ru.ruscrafting.ranks.config.RankCatalogLoader(ru.arc.config.Config(java.nio.file.Path.of("src/main/resources"), "ranks.yml")).load()
            val plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
            harness.controller.beginFlowAndOpen(player)
            paper.performTicks(2)
            click(harness, player, "benefits")
            catalog.ranks.forEachIndexed { index, rank ->
                click(harness, player, "rank_${rank.id.value}")
                val ids = capture.screens.last().buttons.map { it.id.value }
                val sections = mutableListOf(capture.screens.last())
                ids.drop(1).forEach { id -> click(harness, player, id); sections += capture.screens.last() }
                val output = sections.flatMap { it.body }.joinToString(" ") { plain.serialize(it.text) }
                output.contains("Ваш ранг") shouldBe false
                output.contains("Состояние") shouldBe false
                sections.forEach { section ->
                    section.emblems() shouldBe listOf(0x10B000 + index)
                    check(section.body.isNotEmpty() && section.body.all { body -> body.width == 468 }) {
                        "${section.id} body widths: ${section.body.map { it.width }}"
                    }
                }
                rank.benefitKeys.forEach { key ->
                    val words = plain.serialize(locale.render(key)).replace("•", "").split(Regex("\\s+")).filter { it.length > 2 }
                    words.forEach { word -> check(output.contains(word.trimEnd(':'))) { "Missing $word from $key" } }
                }
                click(harness, player, capture.screens.last().exitButton!!.id.value)
                paper.performTicks(2)
            }
            click(harness, player, capture.screens.last().exitButton!!.id.value)
            paper.performTicks(2)
            click(harness, player, "perks")
            paper.performTicks(2)
            click(harness, player, "slot_1")
            SpecializationPath.entries.forEach { path ->
                click(harness, player, "category_${path.name.lowercase()}")
                capture.screens.last().body.size shouldBe 4
                capture.screens.last().body.drop(1).all { it.width == 468 } shouldBe true
                if (System.getProperty("arcranks.dialogPreview") != null) {
                    capture.screens.last().body.drop(1).zip(listOf('\uE540', '\uE560', '\uE580')).forEach { (card, frameStart) ->
                        plain.serialize(card.text).contains(frameStart) shouldBe true
                    }
                }
                capture.screens.last().buttons.count { it.id.value.startsWith("perk_") } shouldBe 3
                click(harness, player, capture.screens.last().exitButton!!.id.value)
                paper.performTicks(2)
            }
        }
    }

    test("a fresh perks entry opens the overview with a single notice when disabled and the perks screen when enabled") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("PerksEntry")
            val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
            for (enabled in listOf(false, true)) {
                val player = paper.addPlayer(if (enabled) "PerksOn" else "PerksOff")
                val players = mockk<RankPlayerService>()
                every { players.load(player.uniqueId) } returns CompletableFuture.completedFuture(snapshot())
                val capture = RankPresenterCapture()
                val harness = controller(plugin, players, capture, actualLocale = locale, perksEnabled = enabled)

                harness.controller.beginFlowAndOpenPerks(player)
                paper.performTicks(2)

                if (enabled) {
                    capture.screens.last().id shouldBe "ranks.perks"
                } else {
                    val notice = locale.chat("commands.feature-disabled", player,
                        mapOf("feature" to locale.render("features.perks", player)))
                    plainText(requireNotNull(player.nextComponentMessage())) shouldBe plainText(notice)
                    capture.screens.lastOrNull()?.id shouldBe "ranks.root"
                    val buttons = capture.screens.last().buttons.map { it.id.value }
                    buttons.containsAll(listOf("benefits", "daily_quests")) shouldBe true
                    buttons.contains("perks") shouldBe false
                }
                player.nextComponentMessage() shouldBe null
            }
        }
    }

    test("locked cards name the required rank and previous unlocks stay selectable") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("RankPerkUnlock")
            val player = paper.addPlayer("RankPerkUnlock")
            val unlocked = snapshot().copy(mastery = SpecializationPath.entries.associateWith { MasteryLevel.III })
            val players = mockk<RankPlayerService>()
            every { players.load(player.uniqueId) } returns CompletableFuture.completedFuture(unlocked)
            val capture = RankPresenterCapture()
            val harness = controller(plugin, players, capture)
            harness.controller.beginFlowAndOpenPerks(player)
            paper.performTicks(2)
            click(harness, player, "slot_1")
            click(harness, player, "category_farming")
            val first = capture.screens.last()
            plainText(first.buttons.first().label).contains("[Недоступно]") shouldBe false
            click(harness, player, "next_page")
            val second = capture.screens.last()
            plainText(second.buttons.first().tooltip).contains("Рыцарь") shouldBe true
            second.words().contains("мастерство", ignoreCase = true) shouldBe false
            click(harness, player, "previous_page")
            plainText(capture.screens.last().buttons.first().label) shouldBe plainText(first.buttons.first().label)
        }
    }

    test("locked perk clicks retain pagination and the exit action for both Escape preferences") {
        for (close in listOf(false, true)) {
            MockBukkitTestRuntime.open().use { paper ->
                val plugin = paper.createSimplePlugin("LockedPerkNavigation")
                val player = spyk(paper.addPlayer("LockedPerkNavigation"))
                every { player.isOnline } returns true
                every { player.closeDialog() } just Runs
                val players = mockk<RankPlayerService>()
                every { players.load(player.uniqueId) } returns CompletableFuture.completedFuture(snapshot())
                val capture = RankPresenterCapture()
                val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
                val harness = controller(plugin, players, capture, close = close, actualLocale = locale)

                harness.controller.beginFlowAndOpenPerks(player)
                paper.performTicks(2)
                click(harness, player, "slot_2")
                click(harness, player, "category_farming")
                repeat(3) {
                    val presented = capture.screens.size
                    click(harness, player, "perk_1")
                    capture.screens.size shouldBe presented + 1
                    capture.screens.last().id shouldBe "ranks.perks.category"
                    capture.screens.last().canCloseWithEscape shouldBe true
                }
                click(harness, player, "next_page")
                capture.screens.last().buttons.any { it.id.value == "previous_page" } shouldBe true
                repeat(3) { click(harness, player, "perk_1") }
                click(harness, player, "previous_page")
                capture.screens.last().buttons.any { it.id.value == "next_page" } shouldBe true

                click(harness, player, capture.screens.last().exitButton!!.id.value)
                paper.performTicks(2)
                capture.screens.last().id shouldBe "ranks.perks.slot"
                click(harness, player, capture.screens.last().exitButton!!.id.value)
                paper.performTicks(2)
                capture.screens.last().id shouldBe "ranks.perks"
                verify(exactly = 0) { player.closeDialog() }
                click(harness, player, capture.screens.last().exitButton!!.id.value)
                verify(exactly = 1) { player.closeDialog() }
                verify(exactly = 0) {
                    harness.perks.selectIntoSlot(any(), any(), any(), any())
                    harness.perks.remove(any(), any())
                }
            }
        }
    }

    test("native perk presets preview fixed sets and apply against a fresh mastery snapshot") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("RankPerkPresets")
            val player = paper.addPlayer("RankPerkPresets")
            val initial = snapshot()
            val fresh = initial.copy(mastery = SpecializationPath.entries.associateWith { MasteryLevel.VI })
            val players = mockk<RankPlayerService>()
            every { players.load(player.uniqueId) } returnsMany listOf(
                CompletableFuture.completedFuture(initial),
                CompletableFuture.completedFuture(fresh),
                CompletableFuture.completedFuture(fresh),
            )
            val capture = RankPresenterCapture()
            val locale = RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
            val harness = controller(plugin, players, capture, actualLocale = locale)
            val saved = PerkSelection(mapOf(
                1 to PerkId("farming_momentum"),
                2 to PerkId("industry_momentum"),
            ))
            every { harness.perks.loadPresets(player.uniqueId) } returns CompletableFuture.completedFuture(
                PerkPreset.entries.associateWith { if (it == PerkPreset.MINE) saved else PerkSelection.EMPTY },
            )
            every { harness.perks.applyPreset(player.uniqueId, PerkPreset.MINE, fresh.mastery) } returns
                CompletableFuture.completedFuture(PerkPresetApplyResult.Applied(saved))
            every { harness.perks.savePreset(player.uniqueId, PerkPreset.BUILD) } returns
                CompletableFuture.completedFuture(PerkSelection.EMPTY)
            val plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()

            harness.controller.beginFlowAndOpenPerks(player)
            paper.performTicks(2)
            capture.screens.last().id shouldBe "ranks.perks"
            click(harness, player, "presets")
            paper.performTicks(2)
            val screen = capture.screens.last()
            screen.id shouldBe "ranks.perks.presets"
            screen.buttons.map { it.id.value }.toSet().containsAll(setOf(
                "apply_mine", "save_mine", "apply_build", "save_build", "apply_trail", "save_trail",
            )) shouldBe true
            screen.body.joinToString(" ") { plain.serialize(it.text) }.contains("Шахта") shouldBe true

            click(harness, player, "apply_mine")
            paper.performTicks(4)
            verify(exactly = 1) { harness.perks.applyPreset(player.uniqueId, PerkPreset.MINE, fresh.mastery) }
            capture.screens.last().id shouldBe "ranks.perks.presets"
            capture.screens.last().buttons.any { it.id.value == "save_build" } shouldBe true

            click(harness, player, "save_build")
            paper.performTicks(2)
            verify(exactly = 1) { harness.perks.savePreset(player.uniqueId, PerkPreset.BUILD) }
        }
    }

    test("Back restores a fresh root snapshot after a real child visit") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("RankDialogLifecycleTest")
            val player = paper.addPlayer("RankDialogLifecycle")
            val first = CompletableFuture.completedFuture(snapshot())
            val second = CompletableFuture<RankPlayerSnapshot>()
            val players = mockk<RankPlayerService>()
            every { players.load(player.uniqueId) } returnsMany listOf(first, second)
            val capture = RankPresenterCapture()
            val harness = controller(plugin, players, capture)
            val controller = harness.controller

            controller.beginFlowAndOpen(player)
            paper.performTicks(1)
            click(harness, player, "benefits")
            capture.screens.last().id shouldBe "ranks.benefits"
            click(harness, player, capture.screens.last().exitButton!!.id.value)
            capture.screens.last().id shouldBe "ranks.root"
            capture.screens.last().buttons.any { it.id.value == "chest" } shouldBe false
            second.complete(snapshot())
            paper.performTicks(1)
            capture.screens.last().id shouldBe "ranks.root"
            capture.screens.last().buttons.any { it.id.value == "chest" } shouldBe false
            verify(exactly = 2) { players.load(player.uniqueId) }
        }
    }

    test("dismissed loading future cannot publish a late screen") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("RankDialogDismissTest")
            val player = paper.addPlayer("RankDialogDismiss")
            val pending = CompletableFuture<RankPlayerSnapshot>()
            val players = mockk<RankPlayerService>()
            every { players.load(player.uniqueId) } returns pending
            val capture = RankPresenterCapture()
            val harness = controller(plugin, players, capture)
            val controller = harness.controller

            controller.beginFlowAndOpen(player)
            capture.screens.last().id shouldBe "ranks.root"
            capture.screens.last().buttons.any { it.id.value == "chest" } shouldBe false
            val count = capture.screens.size
            click(harness, player, capture.screens.last().exitButton!!.id.value)
            val afterDismiss = capture.screens.size
            pending.complete(snapshot())
            paper.performTicks(1)
            capture.screens.size shouldBe afterDismiss
        }
    }

    test("explicit close preference closes the root while declared child Back preserves history") {
        MockBukkitTestRuntime.open().use { paper ->
            val plugin = paper.createSimplePlugin("RankDialogCloseTest")
            val player = paper.addPlayer("RankDialogClose")
            val players = mockk<RankPlayerService>()
            every { players.load(player.uniqueId) } returns CompletableFuture.completedFuture(snapshot())
            val capture = RankPresenterCapture()
            val harness = controller(plugin, players, capture, close = true)
            val controller = harness.controller

            controller.beginFlowAndOpen(player)
            paper.performTicks(1)
            capture.screens.last().exitButton!!.closeDialogBeforeAction shouldBe true
            click(harness, player, "benefits")
            val child = capture.screens.last()
            child.exitButton!!.closeDialogBeforeAction shouldBe false
            click(harness, player, child.exitButton!!.id.value)
            paper.performTicks(1)
            capture.screens.last().id shouldBe "ranks.root"
            capture.screens.last().exitButton!!.closeDialogBeforeAction shouldBe true
        }
    }


})

private fun PaperDialogScreen.emblems() = body.flatMap { item ->
    plainText(item.text).codePoints().filter { it in 0x10B000..0x10B008 }.toArray().toList()
}

private class RankPresenterCapture {
    val screens = mutableListOf<PaperDialogScreen>()
    val registrations = mutableListOf<Any>()
    fun present(screen: PaperDialogScreen, registration: Any) { exportDialogPreview(screen); screens += screen; registrations += registration }
}

private data class ControllerHarness(
    val controller: RankDialogController,
    val runtime: PaperDialogRuntime,
    val capture: RankPresenterCapture,
    val perks: PerkSelectionService,
    val promotions: PromotionService,
)

private fun controller(plugin: org.bukkit.plugin.Plugin, players: RankPlayerService, capture: RankPresenterCapture, close: Boolean = false,
    actualLocale: RankLocale? = null,
    questBoard: ru.ruscrafting.ranks.quest.DailyQuestBoard? = null,
    balance: Double? = 1_000_000.0,
    status: PromotionPaymentStatus = PromotionPaymentStatus.DUE,
    promotions: PromotionService = mockk(),
    catalog: RankCatalog = rankCatalog(),
    perksEnabled: Boolean = true,
): ControllerHarness {
    val runtimeCtor = PaperDialogRuntime::class.java.declaredConstructors.first { it.parameterCount == 2 }.apply { isAccessible = true }
    val presenter: (Player, PaperDialogScreen, Any) -> Unit = { _, screen, registration -> capture.present(screen, registration) }
    val runtime = runtimeCtor.newInstance(plugin, presenter) as PaperDialogRuntime
    val settings = mockk<ArcRanksSettings>(relaxed = true)
    every { settings.features.perks } returns perksEnabled
    every { settings.features.weeklyKits } returns true // A stale flag must never restore the retired button.
    every { settings.promotionMode } returns ru.ruscrafting.ranks.config.PromotionMode.ACTIVE
    val locale = actualLocale ?: RankLocale.fresh(java.nio.file.Path.of("src/main/resources"), { "ru" }, { false })
    every { promotions.balance(any()) } returns CompletableFuture.completedFuture(balance)
    every { promotions.paymentStatus(any(), any()) } returns CompletableFuture.completedFuture(status)
    val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
    val perks = mockk<PerkSelectionService>(relaxed = true)
    return ControllerHarness(RankDialogController(runtime, { settings }, { catalog }, { locale }, players,
        promotions, mockk<AdminProgressService>(relaxed = true),
        { PerkCatalogLoader(ru.arc.config.Config(java.nio.file.Path.of("src/main/resources"), "perks.yml")).load() }, perks,
        mockk<AnalyticsService>(relaxed = true), { mockk<TelemetryHealthSnapshot>(relaxed = true) }, tasks, {}, closeOnEscape = { close },
        loadQuestSummary = { CompletableFuture.completedFuture(questBoard) },
        ), runtime, capture, perks, promotions)
}

private fun click(harness: ControllerHarness, player: Player, id: String, registration: Any = harness.capture.registrations.last()) {
    val keyMethod = registration.javaClass.declaredMethods.first { it.name.startsWith("key") }.apply { isAccessible = true }
    val key = keyMethod.invoke(registration, id) as String
    val connection = mockk<PlayerGameConnection> { every { this@mockk.player } returns player }
    harness.runtime.onCustomClick(mockk {
        every { commonConnection } returns connection
        every { identifier } returns Key.key(key)
        every { dialogResponseView } returns null
    })
}

private fun rankCatalog() = ru.ruscrafting.ranks.config.RankCatalogLoader(
    ru.arc.config.Config(java.nio.file.Path.of("src/main/resources"), "ranks.yml"),
).load()

private fun snapshot(): RankPlayerSnapshot {
    val catalog = rankCatalog()
    val first = catalog.ranks.first().id
    val profile = PlayerProgressProfile(ProgressSnapshot.EMPTY, SpecializationPath.FARMING)
    return RankPlayerSnapshot(RankState.Exact(first), profile, RankEvaluator(catalog).evaluate(first, profile.progress),
        SpecializationPath.entries.associateWith { MasteryLevel.NONE }, emptySet())
}

private fun plainText(component: Component): String =
    net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(component)

private fun PaperDialogScreen.words(): String = body.joinToString(" ") { plainText(it.text) }
    .replace(Regex("\\p{Co}"), "").replace(Regex("\\s+"), " ").trim()
