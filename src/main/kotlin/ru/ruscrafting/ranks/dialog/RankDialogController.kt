package ru.ruscrafting.ranks.dialog

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.arc.observability.StructuredDebugLine
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.text.TextAlignment
import ru.ruscrafting.ranks.admin.AdminProgressAdvanceResult
import ru.ruscrafting.ranks.admin.AdminProgressService
import ru.ruscrafting.ranks.analytics.AnalyticsService
import ru.ruscrafting.ranks.analytics.TelemetryHealthSnapshot
import ru.ruscrafting.ranks.config.ArcRanksSettings
import ru.ruscrafting.ranks.config.PromotionMode
import ru.ruscrafting.ranks.domain.ProgressMetric
import ru.ruscrafting.ranks.domain.RankCatalog
import ru.ruscrafting.ranks.domain.RankDefinition
import ru.ruscrafting.ranks.domain.SpecializationPath
import ru.ruscrafting.ranks.gui.RankPassportMenu
import ru.ruscrafting.ranks.gui.RankPurchaseData
import ru.ruscrafting.ranks.gui.loadPurchase
import ru.ruscrafting.ranks.gui.RankPurchaseView
import ru.ruscrafting.ranks.perk.PerkCatalog
import ru.ruscrafting.ranks.perk.PerkDefinition
import ru.ruscrafting.ranks.perk.PerkId
import ru.ruscrafting.ranks.perk.PerkPreset
import ru.ruscrafting.ranks.perk.PerkPresetApplyResult
import ru.ruscrafting.ranks.perk.PerkSelection
import ru.ruscrafting.ranks.perk.PerkSelectionResult
import ru.ruscrafting.ranks.perk.PerkSelectionService
import ru.ruscrafting.ranks.promotion.PromotionResult
import ru.ruscrafting.ranks.promotion.PromotionService
import ru.ruscrafting.ranks.rankstate.RankState
import ru.ruscrafting.ranks.service.RankPlayerService
import ru.ruscrafting.ranks.service.RankPlayerSnapshot
import ru.ruscrafting.ranks.text.RankLocale
import ru.ruscrafting.ranks.quest.DailyQuestBoard
import ru.ruscrafting.ranks.text.TooltipLayout
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Native-dialog presentation of the same rank domain used by the inventory menus. */
class RankDialogController(
    private val runtime: PaperDialogRuntime,
    private val settings: () -> ArcRanksSettings,
    private val catalog: () -> RankCatalog,
    private val locale: () -> RankLocale,
    private val players: RankPlayerService,
    private val promotions: PromotionService,
    private val adminProgress: AdminProgressService,
    private val perksCatalog: () -> PerkCatalog,
    private val perks: PerkSelectionService,
    private val analytics: AnalyticsService,
    private val analyticsHealth: () -> TelemetryHealthSnapshot,
    private val tasks: LifecycleTaskScope,
    private val openHelp: (Player) -> Unit,
    private val openDailyQuests: (Player) -> Unit = {},
    private val closeOnEscape: (Player) -> Boolean = { false },
    private val loadQuestSummary: (java.util.UUID) -> CompletableFuture<DailyQuestBoard?> = { CompletableFuture.completedFuture(null) },
    private val diagnostic: (String) -> Unit = {},
) : Listener {
    private val serial = AtomicLong()
    private val navigation = ConcurrentHashMap<java.util.UUID, Long>()

    fun open(player: Player) = openOverview(player, null)

    private fun openOverview(player: Player, feedback: Component?) {
        val token = showLoading(player, "dialogs.common.loading", "ranks.root", openHelp)
        val summary = loadQuestSummary(player.uniqueId).exceptionally { null }
        promotions.loadPurchase(players, player.uniqueId).thenCombine(summary) { data, board -> data to board }
            .whenCompleteSync(tasks) { result, failure ->
                if (!current(player, token)) return@whenCompleteSync
                if (failure != null || result == null) showError(player, ::open)
                else showRoot(player, result.first, result.second, feedback)
            }
    }

    /** Command/hotkey entry: discard an older dialog flow before loading the root. */
    fun beginFlowAndOpen(player: Player) {
        runtime.beginFlow(player)
        open(player)
    }

    fun beginFlowAndOpenPerks(player: Player) {
        runtime.beginFlow(player)
        if (!settings().features.perks) return featureDisabled(player, "features.perks")
        openPerks(player)
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        navigation.remove(event.player.uniqueId)
    }

    private fun showRoot(player: Player, data: RankPurchaseData, quests: DailyQuestBoard?, feedback: Component?) {
        val snapshot = data.snapshot
        val evaluation = snapshot.evaluation ?: return showRankStateError(player, snapshot.rankState, ::open)
        val offer = RankPurchaseView(locale(), player, evaluation, data.balance, data.status, settings().promotionMode)
        diagnostic(StructuredDebugLine("ARCRANKS_RANK_VIEW").line(
            "player" to player.uniqueId,
            "rank_state" to snapshot.rankState,
            "eligibility" to evaluation.eligibility,
            "rankup_permission" to player.hasPermission("arcranks.rankup"),
            "promote_visible" to (offer.blocked == null),
            "minutes" to evaluation.activeMinutesCurrent,
            "minutes_required" to evaluation.activeMinutesRequired,
        ))
        val earlyHeading = offer.earlyHeading()
        val earlyGoals = if (earlyHeading == null) emptyList() else offer.earlyGoals()
        val rankQuestGoals = evaluation.earlyGoals.zip(earlyGoals).mapNotNull { (goal, fact) ->
            when (goal.metric) {
                ProgressMetric.QUEST_COUNT, ProgressMetric.WEEKLY_QUEST_COUNT -> fact.first.append(Component.space()).append(fact.second)
                else -> null
            }
        }
        val summaries = quests?.quests.orEmpty().groupBy { it.quest.period }.toSortedMap().map { (period, entries) ->
            val key = "dialogs.atlas.journal-${period.name.lowercase()}"
            val counts = mapOf(
                "done" to locale().text(entries.count { it.completed }),
                "total" to locale().text(entries.size),
            )
            tr(key, player, counts) to tr("$key-tip", player, counts)
        }
        val journal = summaries.firstOrNull()?.first ?: tr("dialogs.atlas.journal", player)
        val journalTip = buildList {
            add(tr("dialogs.atlas.journal-tip", player))
            add(Component.empty())
            if (summaries.isEmpty()) add(tr("dialogs.overview.quests-unloaded", player))
            else summaries.forEach { add(it.second) }
            if (rankQuestGoals.isNotEmpty()) {
                add(Component.empty())
                add(tr("dialogs.atlas.journal-rank-tip", player))
                addAll(rankQuestGoals)
            }
        }
        val buttons = buildList {
            if (offer.blocked == null) add(button("promote", if (offer.authorized) "dialogs.atlas.collect" else "dialogs.purchase.open", player, "dialogs.purchase.review") { openPurchase(player) })
            add(button("benefits", "dialogs.atlas.benefits", player) { showBenefitCatalog(player, snapshot) })
            add(button("daily_quests", journal, TooltipLayout.dialog(journalTip)) { openDailyQuests(player) })
            if (settings().features.perks) add(button("perks", "dialogs.overview.perks", player) { openPerks(player) })
            if (player.hasPermission(RankPassportMenu.ADMIN_GRANT_PERMISSION)) {
                add(button("admin_advance", "dialogs.atlas.admin-advance", player, "dialogs.admin.advance-tooltip") { adminAdvance(player) })
            }
            if (player.hasPermission(RankPassportMenu.ADMIN_ANALYTICS_PERMISSION)) {
                add(button("admin_analytics", "dialogs.atlas.admin-analytics", player, "dialogs.admin.analytics-tooltip") { openAnalytics(player) })
            }
        }
        val current = offer.label("current") to tr(evaluation.currentRank.displayNameKey, player)
        val next = if (offer.target == null) {
            offer.label("played") to locale().renderPlaytime(evaluation.activeMinutesCurrent, null, player)
        } else offer.label("next") to offer.rankName
        val compact = buttons.size > 3
        present(player, PaperDialogScreen(
            id = "ranks.root",
            title = offer.label("title"),
            body = listOf(
                RankAtlas.header(current, next, evaluation.currentRank.id),
                RankAtlas.panel(wide = true) {
                    feedback?.let { line(it) }
                    if (offer.target != null) {
                        fact(offer.fullTime())
                        metrics(offer.funds())
                    }
                    earlyHeading?.let { heading ->
                        line(heading)
                        metrics(earlyGoals)
                    }
                    if (offer.blocked != "incomplete" && offer.blocked != "insufficient") {
                        line(offer.label(offer.blocked ?: if (offer.authorized) "finish-note" else "ready"))
                    }
                },
            ),
            buttons = buttons.map { action ->
                val id = action.id.value
                val size = if (compact) RankAtlas.HALF else RankAtlas.WIDE
                val tone = when (id) {
                    "promote" -> RankAtlas.Control.GREEN
                    "daily_quests" -> if (offer.blocked == null) RankAtlas.Control.BLUE else RankAtlas.Control.GREEN
                    "admin_advance", "admin_analytics" -> RankAtlas.Control.WOOD
                    else -> RankAtlas.Control.BLUE
                }
                val icon = when (id) {
                    "promote" -> RankAtlas.Icon.SHIELD
                    "benefits" -> RankAtlas.Icon.MAP
                    "daily_quests" -> RankAtlas.Icon.BOOK
                    "perks" -> RankAtlas.Icon.POTION
                    "admin_advance" -> RankAtlas.Icon.HOURGLASS
                    else -> RankAtlas.Icon.GEARS
                }
                RankAtlas.control(action, tone, icon, size)
            },
            columns = if (compact) 2 else 1,
        ))
    }

    private fun showBenefitCatalog(player: Player, snapshot: RankPlayerSnapshot) {
        val evaluation = snapshot.evaluation
        val currentOrder = evaluation?.currentRank?.order ?: 0
        val overview = if (evaluation == null) RankAtlas.panel { line(tr("dialogs.benefits.intro", player)) }
        else RankAtlas.header(
            tr("dialogs.purchase.current", player) to tr(evaluation.currentRank.displayNameKey, player),
            evaluation.nextRank?.let { tr("dialogs.purchase.next", player) to tr(it.displayNameKey, player) }
                ?: (tr("dialogs.purchase.played", player) to locale().renderPlaytime(evaluation.activeMinutesCurrent, null, player)),
            evaluation.currentRank.id,
        )
        present(player, PaperDialogScreen(
            id = "ranks.benefits",
            title = tr("dialogs.benefits.title", player),
            body = listOf(overview),
            buttons = catalog().ranks.map { rank ->
                val (state, style) = when {
                    rank.order < currentOrder -> "completed" to RankAtlas.State.COMPLETED
                    rank.order == currentOrder -> "current" to RankAtlas.State.SELECTED
                    rank.order == currentOrder + 1 -> "next" to RankAtlas.State.NORMAL
                    else -> "locked" to RankAtlas.State.LOCKED
                }
                val name = tr(rank.displayNameKey, player)
                val label = singleLineLabel(tr("dialogs.benefits.$state", player), name.append(Component.text(" ›")))
                val tooltip = TooltipLayout.dialog(listOf(
                    label, tr("dialogs.benefits.open-tooltip", player), Component.empty(), tr("dialogs.benefits.intro", player),
                ))
                val action = button("rank_${rank.id.value}", label, tooltip) { showBenefits(player, snapshot, rank) }
                val face = tr("dialogs.atlas.rank-$state", player, mapOf("rank" to name))
                RankAtlas.entry(action, style, rank = rank.id, caption = face)
            },
            exitButton = back("root", player) { open(player) },
            columns = 2,
        ))
    }

    private fun showBenefits(player: Player, snapshot: RankPlayerSnapshot, rank: RankDefinition, page: Int = 0) {
        val sections = rank.benefitSections.associateBy { it.startIndex }
        val groups = mutableListOf<Pair<String, MutableList<String>>>()
        rank.benefitKeys.forEachIndexed { index, key ->
            val section = sections[index]
            if (groups.isEmpty() || section != null || groups.last().second.size >= 7) {
                groups += (section?.titleKey ?: if (groups.isEmpty()) "gui.rank.sections.limits" else "gui.rank.sections.features") to mutableListOf<String>()
            }
            groups.last().second += key
        }
        val selected = page.coerceIn(0, (groups.size - 1).coerceAtLeast(0))
        val content = buildList {
            val group = groups.getOrNull(selected) ?: return@buildList
            val heading = tr("dialogs.atlas.section", player, mapOf(
                "page" to locale().text(selected + 1), "pages" to locale().text(groups.size),
            ))
            val current = snapshot.evaluation?.currentRank ?: rank
            val section = PlainTextComponentSerializer.plainText().serialize(tr(group.first, player))
            add(RankAtlas.header(
                tr("dialogs.purchase.current", player) to tr(current.displayNameKey, player),
                heading to locale().text(section),
                rank.id,
            ))
            add(RankAtlas.panel(wide = true) {
                group.second.forEach { key ->
                    val text = RankBenefitLayout.forDialog(TooltipLayout.adaptNativeColors(tr(key, player)))
                    val pair = RankBenefitLayout.row(text)
                    if (pair == null || (DialogTextLayout.naturalWidth(text) ?: Int.MAX_VALUE) > 268) {
                        line(text, TextAlignment.LEFT)
                    } else fact(pair)
                }
            })
        }
        present(
            player,
            PaperDialogScreen(
                id = "ranks.benefits.detail",
                title = tr(rank.displayNameKey, player),
                body = content,
                buttons = if (groups.size <= 1) emptyList() else groups.mapIndexed { index, group ->
                    val title = tr(group.first, player)
                    val active = index == selected
                    val caption = Component.text(
                        (if (active) "✔ " else "○ ") +
                            PlainTextComponentSerializer.plainText().serialize(title),
                        TextColor.color(if (active) 0x9bd48d else 0xffffff),
                    )
                    val action = button("section_$index", caption, title) { showBenefits(player, snapshot, rank, index) }
                    RankAtlas.entry(action, if (active) RankAtlas.State.SELECTED else RankAtlas.State.NORMAL)
                },
                exitButton = back("benefits", player) { showBenefitCatalog(player, snapshot) },
                columns = 2,
            ),
            reopen = {
                loadSnapshot(player, { p, fresh ->
                    catalog().ranks.firstOrNull { it.id == rank.id }?.let { showBenefits(p, fresh, it, selected) }
                }, "ranks.benefits.detail")
            },
        )
    }

    private fun openPerks(player: Player, targetId: String = "ranks.perks") = loadSnapshot(player, { loadedPlayer, snapshot -> showPerks(loadedPlayer, snapshot) }, targetId)

    private fun showPerks(player: Player, snapshot: RankPlayerSnapshot) {
        if (!settings().features.perks) return featureDisabled(player, "features.perks")
        val currentCatalog = perksCatalog()
        val slots = (1..2).map { slot -> snapshot.perkSlots[slot]?.let(currentCatalog::require) }
        fun slotLabel(slot: Int) = tr("dialogs.purchase.slot-label", player, mapOf("slot" to locale().text(slot)))
        fun slotPreview(slot: Int) = slotLabel(slot) to tr(slots[slot - 1]?.nameKey ?: "dialogs.common.none", player)
        present(player, PaperDialogScreen(
            id = "ranks.perks",
            title = tr("dialogs.perks.title", player),
            body = listOf(
                RankAtlas.header(slotPreview(1), slotPreview(2), snapshot.evaluation?.currentRank?.id),
                RankAtlas.panel(wide = true) {
                    if (slots.all { it == null }) line(tr("dialogs.perks.intro", player))
                    else slots.filterNotNull().forEach { perk ->
                        line(tr(perk.nameKey, player))
                        line(tr(perk.descriptionKey, player), TextAlignment.LEFT)
                    }
                },
            ),
            buttons = (1..2).map { slot ->
                val tip = tr("dialogs.perks.choose-slot", player, mapOf("slot" to locale().text(slot)))
                val action = button("slot_$slot", slotLabel(slot), tip) { showPerkCategories(player, snapshot, slot) }
                RankAtlas.control(action, RankAtlas.Control.BLUE, RankAtlas.Icon.POTION, RankAtlas.HALF)
            } + RankAtlas.control(button("presets", "dialogs.perks.presets.open", player, "dialogs.perks.presets.intro") {
                showPerkPresets(player, snapshot)
            }, RankAtlas.Control.WOOD, RankAtlas.Icon.BOOK, RankAtlas.HALF),
            exitButton = back("root", player) { open(player) },
            columns = 2,
        ))
    }

    private fun openPerkPresets(player: Player) = loadSnapshot(
        player,
        { loadedPlayer, snapshot -> showPerkPresets(loadedPlayer, snapshot) },
        "ranks.perks.presets",
    )

    private fun showPerkPresets(player: Player, snapshot: RankPlayerSnapshot) {
        val token = showLoading(player, "dialogs.common.loading", "ranks.perks.presets", ::openPerkPresets)
        perks.loadPresets(player.uniqueId).whenCompleteSync(tasks) { presets, failure ->
            if (!current(player, token)) return@whenCompleteSync
            if (failure != null || presets == null) {
                player.sendMessage(locale().chat("commands.perks.preset-storage-unavailable", player))
                showError(player, ::openPerkPresets)
                return@whenCompleteSync
            }
            renderPerkPresets(player, snapshot, presets)
        }
    }

    private fun renderPerkPresets(
        player: Player,
        snapshot: RankPlayerSnapshot,
        presets: Map<PerkPreset, PerkSelection>,
    ) {
        val perkCatalog = perksCatalog()
        val presetsByName = PerkPreset.entries.associateWith { tr("dialogs.perks.presets.${it.storageId}", player) }
        val slots = (1..2).map { tr("dialogs.purchase.slot-label", player, mapOf("slot" to locale().text(it))) }
        fun selection(preset: PerkPreset) = presets[preset] ?: PerkSelection.EMPTY
        fun preview(preset: PerkPreset, slot: Int): Component {
            val id = selection(preset).slots[slot] ?: return tr("dialogs.common.none", player)
            val perk = perkCatalog.perks.firstOrNull { it.id == id } ?: return tr("dialogs.atlas.missing", player)
            val name = Component.text(PlainTextComponentSerializer.plainText().serialize(tr(perk.nameKey, player)))
            return if (perk.isUnlocked(snapshot.mastery)) name
            else tr("dialogs.atlas.goal-locked", player, mapOf("goal" to name))
        }
        val buttons = presetsByName.flatMap { (preset, label) ->
            val saved = selection(preset)
            val unavailable = saved.slots.values.any { id ->
                perkCatalog.perks.firstOrNull { it.id == id }?.isUnlocked(snapshot.mastery) != true
            }
            val hint = when {
                saved.slots.isEmpty() -> "dialogs.perks.presets.empty"
                unavailable -> "dialogs.perks.presets.unavailable"
                else -> "dialogs.perks.presets.intro"
            }
            val apply = button("apply_${preset.storageId}",
                tr("dialogs.perks.presets.apply", player, mapOf("preset" to label)), tr(hint, player)) {
                applyPerkPreset(player, preset)
            }
            val save = button("save_${preset.storageId}",
                tr("dialogs.perks.presets.save", player, mapOf("preset" to label)), tr("dialogs.perks.presets.intro", player)) {
                savePerkPreset(player, preset)
            }
            listOf(
                RankAtlas.control(apply, RankAtlas.Control.BLUE, RankAtlas.Icon.POTION, RankAtlas.HALF),
                RankAtlas.control(save, RankAtlas.Control.WOOD, RankAtlas.Icon.BOOK, RankAtlas.HALF),
            )
        }
        present(player, PaperDialogScreen(
            id = "ranks.perks.presets",
            title = tr("dialogs.perks.presets.title", player),
            body = listOf(RankAtlas.panel(wide = true) {
                line(tr("dialogs.perks.presets.intro", player))
                table(listOf(tr("dialogs.atlas.set", player)) + slots, presetsByName.map { (preset, label) ->
                    listOf(label, preview(preset, 1), preview(preset, 2))
                })
            }),
            buttons = buttons,
            exitButton = back("perks", player) { openPerks(player) },
            columns = 2,
        ), reopen = { openPerkPresets(player) })
    }

    private fun savePerkPreset(player: Player, preset: PerkPreset) {
        val presetLabel = tr("dialogs.perks.presets.${preset.storageId}", player)
        val token = showLoading(player, "dialogs.perks.saving", "ranks.perks.presets", ::openPerkPresets)
        perks.savePreset(player.uniqueId, preset).whenCompleteSync(tasks) { selection, failure ->
            if (!current(player, token)) return@whenCompleteSync
            if (failure != null || selection == null) {
                player.sendMessage(locale().chat("commands.perks.preset-storage-unavailable", player))
            } else {
                val key = if (selection.slots.isEmpty()) "commands.perks.preset-cleared" else "commands.perks.preset-saved"
                player.sendMessage(locale().chat(key, player, mapOf("preset" to presetLabel)))
            }
            if (player.isOnline) openPerkPresets(player)
        }
    }

    private fun applyPerkPreset(player: Player, preset: PerkPreset) {
        val presetLabel = tr("dialogs.perks.presets.${preset.storageId}", player)
        val token = showLoading(player, "dialogs.perks.saving", "ranks.perks.presets", ::openPerkPresets)
        players.load(player.uniqueId).thenCompose { fresh ->
            if (!current(player, token)) {
                CompletableFuture.failedFuture<PerkPresetApplyResult>(CancellationException("Perk preset action was superseded"))
            } else {
                perks.applyPreset(player.uniqueId, preset, fresh.mastery)
            }
        }.whenCompleteSync(tasks) { result, failure ->
            if (!current(player, token)) return@whenCompleteSync
            val key = when {
                failure != null || result == null -> "commands.perks.preset-storage-unavailable"
                result is PerkPresetApplyResult.Applied -> "commands.perks.preset-applied"
                result is PerkPresetApplyResult.Empty -> "commands.perks.preset-empty"
                result is PerkPresetApplyResult.Unavailable -> "commands.perks.preset-unavailable"
                else -> "commands.perks.preset-storage-unavailable"
            }
            player.sendMessage(locale().chat(key, player, mapOf("preset" to presetLabel)))
            if (player.isOnline) openPerkPresets(player)
        }
    }

    private fun showPerkCategories(player: Player, snapshot: RankPlayerSnapshot, slot: Int) {
        present(
            player,
            PaperDialogScreen(
                id = "ranks.perks.slot",
                title = tr("dialogs.perks.slot-title", player, mapOf("slot" to locale().text(slot))),
                body = listOf(body("dialogs.atlas.choose-category", player)),
                buttons = SpecializationPath.entries.map { path ->
                    val action = button(
                        "category_${path.name.lowercase()}",
                        label = tr("dialogs.perks.path", player, mapOf("path" to tr(path.categoryKey(), player))),
                    ) { showPerkCategory(player, snapshot, slot, path) }
                    RankAtlas.entry(action, RankAtlas.State.NORMAL, path.icon())
                },
                exitButton = back("perks", player) { showPerks(player, snapshot) },
                columns = 2,
            ),
            reopen = { loadSnapshot(player, { p, fresh -> showPerkCategories(p, fresh, slot) }, "ranks.perks.slot") },
        )
    }

    private fun showPerkCategory(player: Player, snapshot: RankPlayerSnapshot, slot: Int, path: SpecializationPath, page: Int = 0) {
        val pages = perksCatalog().forPath(path).chunked(3)
        val currentPage = page.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
        val definitions = pages.getOrElse(currentPage) { emptyList() }
        val cards = RankAtlas.panel(wide = true) {
            class Card(perk: PerkDefinition) {
                val name = tr(perk.nameKey, player).decoration(TextDecoration.BOLD, false)
                val effect = tr(perk.descriptionKey, player)
                val rank = requiredRank(player, perk).colorIfAbsent(TextColor.color(0xffdd8a))
                val state = tr(when {
                    perk.id in snapshot.activePerks -> "dialogs.perks.state-active"
                    !perk.isUnlocked(snapshot.mastery) -> "dialogs.perks.state-locked"
                    else -> "dialogs.perks.state-available"
                }, player)
                val status = tr("dialogs.atlas.perk-state", player, mapOf("rank" to rank, "state" to state))
            }
            val entries = definitions.map(::Card)
            // Share the same column layout across all cards on a page.
            val split = entries.any { !fits(it.name, it.status) }
            entries.forEach { card ->
                if (!split) {
                    fact(card.name to card.status)
                    line(card.effect, TextAlignment.LEFT)
                } else {
                    fact(card.name to card.rank)
                    if (fits(card.effect, card.state)) fact(card.effect to card.state)
                    else line(Component.empty().append(card.state).append(Component.text(" · ")).append(card.effect), TextAlignment.LEFT)
                }
            }
        }
        val buttons = definitions.mapIndexed { index, perk ->
            val selected = snapshot.perkSlots[slot] == perk.id
            val locked = !selected && !perk.isUnlocked(snapshot.mastery)
            val name = Component.text(PlainTextComponentSerializer.plainText().serialize(tr(perk.nameKey, player)))
            val style = when {
                locked -> RankAtlas.State.LOCKED
                selected -> RankAtlas.State.SELECTED
                else -> RankAtlas.State.NORMAL
            }
            val label = if (locked) tr("dialogs.atlas.goal-locked", player, mapOf("goal" to name))
            else tr(if (selected) "dialogs.perks.disable" else "dialogs.perks.select", player, mapOf("perk" to name))
            val tooltip = TooltipLayout.dialog(buildList {
                add(tr(perk.nameKey, player))
                add(tr(perk.descriptionKey, player))
                if (locked) add(tr("dialogs.perks.unavailable-tooltip", player, mapOf("rank" to requiredRank(player, perk))))
            })
            val action = button("perk_${index + 1}", label, tooltip) {
                if (locked) showPerkCategory(player, snapshot, slot, path, currentPage)
                else changePerk(player, slot, perk.id, selected)
            }
            RankAtlas.entry(action, style, path.icon())
        }
        val navigation = buildList {
            fun turn(to: Int) {
                val previous = to < currentPage
                val caption = tr("dialogs.atlas.turn", player, mapOf("page" to locale().text(to + 1)))
                val action = button(if (previous) "previous_page" else "next_page", caption) {
                    showPerkCategory(player, snapshot, slot, path, to)
                }
                add(RankAtlas.turn(action, previous))
            }
            if (currentPage > 0) turn(currentPage - 1)
            if (currentPage + 1 < pages.size) turn(currentPage + 1)
        }
        present(player, PaperDialogScreen(
            id = "ranks.perks.category",
            title = tr("dialogs.atlas.perk-title", player, mapOf(
                "category" to tr(path.categoryKey(), player), "slot" to locale().text(slot),
            )),
            body = listOf(cards),
            buttons = buttons + navigation,
            exitButton = back("categories", player) { showPerkCategories(player, snapshot, slot) },
            columns = 2,
        ))
    }

    private fun requiredRank(player: Player, perk: PerkDefinition): Component {
        val rank = catalog().ranks.getOrNull(perk.requiredMastery.requiredRankOrder - 1)
        return tr(rank?.displayNameKey ?: "dialogs.purchase.rank-unlisted", player)
    }

    private fun changePerk(player: Player, slot: Int, perkId: PerkId, remove: Boolean) {
        val token = showLoading(player, "dialogs.perks.saving", "ranks.perks", ::openPerks)
        val operation = if (remove) {
            perks.remove(player.uniqueId, perkId)
        } else {
            players.load(player.uniqueId).thenCompose { current ->
                perks.selectIntoSlot(player.uniqueId, slot, perkId, current.mastery)
            }
        }
        operation.whenCompleteSync(tasks) { result, failure ->
            if (!current(player, token)) return@whenCompleteSync
            val key = when {
                failure != null || result == null -> "commands.perks.storage-unavailable"
                result is PerkSelectionResult.Selected -> "commands.perks.selected"
                result is PerkSelectionResult.AlreadySelected -> "commands.perks.already-selected"
                result is PerkSelectionResult.Removed -> "commands.perks.removed"
                result is PerkSelectionResult.NotSelected -> "commands.perks.not-selected"
                result is PerkSelectionResult.Locked -> "commands.perks.locked"
                result is PerkSelectionResult.Full -> "commands.perks.full"
                else -> "commands.perks.storage-unavailable"
            }
            val definition = when (result) {
                is PerkSelectionResult.Selected -> result.perk
                is PerkSelectionResult.AlreadySelected -> result.perk
                is PerkSelectionResult.Removed -> result.perk
                is PerkSelectionResult.NotSelected -> result.perk
                is PerkSelectionResult.Locked -> result.perk
                is PerkSelectionResult.Full -> result.perk
                else -> null
            }
            player.sendMessage(locale().chat(key, player, definition?.let { mapOf("perk" to tr(it.nameKey, player)) }.orEmpty()))
            if (player.isOnline) openPerks(player)
        }
    }

    private fun openWeeklyKit(player: Player) {
        player.sendMessage(locale().chat("commands.weekly-kit.retired", player))
        open(player)
    }

    fun beginPromotion(player: Player) {
        runtime.beginFlow(player)
        openPurchase(player)
    }

    private fun openPurchase(player: Player) {
        val token = showLoading(player, "dialogs.common.loading", "ranks.purchase", ::open)
        promotions.loadPurchase(players, player.uniqueId).whenCompleteSync(tasks) { data, failure ->
            if (!current(player, token)) return@whenCompleteSync
            if (failure != null || data == null) return@whenCompleteSync showError(player, ::openPurchase)
            val snapshot = data.snapshot
            val evaluation = snapshot.evaluation ?: return@whenCompleteSync showRankStateError(player, snapshot.rankState, ::openPurchase)
            val offer = RankPurchaseView(locale(), player, evaluation, data.balance, data.status, settings().promotionMode)
            val target = offer.target
            val blocked = offer.blocked
            val bodies = buildList {
                if (target != null) add(RankAtlas.header(
                    offer.label("current") to tr(evaluation.currentRank.displayNameKey, player),
                    offer.label("next") to offer.rankName, target.id,
                ))
                add(RankAtlas.panel(wide = true) {
                    if (target != null) metrics(offer.funds())
                    if (blocked == "incomplete") {
                        fact(offer.fullTime())
                        offer.earlyHeading()?.let { heading ->
                            line(heading)
                            metrics(offer.earlyGoals())
                        }
                    }
                    line(offer.label(blocked ?: if (offer.authorized) "finish-note" else "confirm-note"))
                })
            }
            present(player, PaperDialogScreen(
                id = "ranks.purchase",
                title = offer.label("confirm-title"),
                body = bodies,
                buttons = if (blocked == null && target != null) listOf(RankAtlas.control(button(
                    "confirm", offer.label(if (offer.authorized) "finish" else "confirm", mapOf("price" to offer.price))
                ) { confirmPurchase(player, target, offer) }, RankAtlas.Control.GREEN, RankAtlas.Icon.SHIELD)) else emptyList(),
                exitButton = button("cancel", "dialogs.purchase.cancel", player) { open(player) }.copy(width = 200),
                columns = 1,
            ))
        }
    }

    private fun confirmPurchase(player: Player, target: RankDefinition, offer: RankPurchaseView) {
        if (!player.hasPermission("arcranks.rankup") || settings().promotionMode != PromotionMode.ACTIVE) return openPurchase(player)
        val token = showLoading(player, "dialogs.purchase.working", "ranks.purchase", ::open)
        promotions.promote(player.uniqueId, target.id, target.priceCoins, allowDebit = !offer.authorized).whenCompleteSync(tasks) { result, failure ->
            if (!player.isOnline) return@whenCompleteSync
            val key = when {
                failure != null || result == null -> "commands.storage-unavailable"
                result is PromotionResult.Promoted -> if (offer.authorized) "commands.promotion.success" else "dialogs.purchase.paid"
                result is PromotionResult.Recovered -> "commands.promotion.success"
                result is PromotionResult.NotEligible -> "dialogs.purchase.incomplete"
                result is PromotionResult.RankStateProblem -> "commands.promotion.retryable"
                result == PromotionResult.TopRank -> "dialogs.purchase.top"
                result == PromotionResult.Busy -> "commands.promotion.busy"
                result == PromotionResult.InsufficientFunds -> "dialogs.purchase.insufficient"
                result == PromotionResult.PaymentUnavailable -> "dialogs.purchase.unavailable"
                result == PromotionResult.PaymentUncertain -> "dialogs.purchase.uncertain"
                result == PromotionResult.StaleConfirmation -> "dialogs.purchase.stale"
                else -> "commands.promotion.retryable"
            }
            val rankId = when (result) {
                is PromotionResult.Promoted -> result.rankId
                is PromotionResult.Recovered -> result.rankId
                else -> target.id
            }
            val rankName = catalog().ranks.find { it.id == rankId }?.displayNameKey ?: target.displayNameKey
            val values = mapOf("price" to offer.price, "rank" to tr(rankName, player))
            val message = if (key.startsWith("dialogs.")) locale().notice(player, tr(key, player, values)) else locale().chat(key, player, values)
            player.sendMessage(message)
            if (current(player, token)) openOverview(player, if (key.startsWith("dialogs.")) tr(key, player, values) else null)
        }
    }

    private fun adminAdvance(player: Player) {
        if (!player.hasPermission(RankPassportMenu.ADMIN_GRANT_PERMISSION)) return open(player)
        val token = showLoading(player, "dialogs.admin.working", "ranks.root", ::open)
        players.load(player.uniqueId).thenCompose { snapshot ->
            snapshot.evaluation?.let { adminProgress.advance(player.uniqueId, it) }
                ?: CompletableFuture.failedFuture(IllegalStateException("Player has no rank evaluation"))
        }.whenCompleteSync(tasks) { result, failure ->
            if (!current(player, token)) return@whenCompleteSync
            val key = when {
                failure != null || result == null -> "commands.storage-unavailable"
                result is AdminProgressAdvanceResult.Applied -> "commands.admin.advance-applied"
                result == AdminProgressAdvanceResult.Duplicate -> "commands.admin.advance-duplicate"
                result == AdminProgressAdvanceResult.TopRank -> "commands.admin.advance-top"
                else -> "commands.admin.advance-ready"
            }
            val values = buildMap {
                put("player", locale().text(player.name))
                if (result is AdminProgressAdvanceResult.Applied) put("amount", locale().text(result.amount))
            }
            player.sendMessage(locale().chat(key, player, values))
            if (player.isOnline) open(player)
        }
    }

    private fun openAnalytics(player: Player, days: Int = settings().analytics.defaultWindow) {
        if (!player.hasPermission(RankPassportMenu.ADMIN_ANALYTICS_PERMISSION)) return open(player)
        val token = showLoading(player, "dialogs.admin.analytics-loading", "ranks.admin.analytics", ::open)
        analytics.summary(days).whenCompleteSync(tasks) { summary, failure ->
            if (!current(player, token)) return@whenCompleteSync
            if (failure != null || summary == null) return@whenCompleteSync showError(player, ::openAnalytics)
            val health = analyticsHealth()
            val values = mapOf(
                "days" to locale().text(days),
                "players" to locale().text(summary.uniqueSeenPlayers),
                "passport" to locale().text(summary.passportPlayers),
                "accepted" to locale().text(summary.contractAcceptedPlayers),
                "completed" to locale().text(summary.contractCompletedPlayers),
                "perks" to locale().text(summary.perkSelectedPlayers),
                "promotions" to locale().text(summary.promotionSuccesses),
                "dropped" to locale().text(health.droppedMetricKeys + health.droppedPlayers),
            )
            present(
                player,
                PaperDialogScreen(
                    id = "ranks.admin.analytics",
                    title = tr("dialogs.admin.analytics-title", player),
                    body = listOf(RankAtlas.panel(wide = true) {
                        values.forEach { (key, value) -> fact(tr("dialog-table.analytics-$key", player) to value) }
                    }),
                    buttons = settings().analytics.windows.map { window ->
                        val label = tr("dialogs.admin.analytics-window", player, mapOf("days" to locale().text(window)))
                        val action = button("window_$window", label) { openAnalytics(player, window) }
                        val state = if (days == window) RankAtlas.State.SELECTED else RankAtlas.State.NORMAL
                        RankAtlas.entry(action, state, RankAtlas.Icon.HOURGLASS)
                    },
                    exitButton = back("root", player) { open(player) },
                    columns = 2,
                ),
            )
        }
    }

    private fun loadSnapshot(
        player: Player,
        action: (Player, RankPlayerSnapshot) -> Unit,
        targetId: String = "ranks.root",
    ) {
        val token = showLoading(player, "dialogs.common.loading", targetId, openHelp)
        players.load(player.uniqueId).whenCompleteSync(tasks) { snapshot, failure ->
            if (!current(player, token)) return@whenCompleteSync
            if (failure != null || snapshot == null) showError(player, ::open)
            else action(player, snapshot)
        }
    }

    private fun showLoading(player: Player, bodyKey: String, targetId: String, backAction: (Player) -> Unit): Long {
        val token = markNavigation(player)
        present(
            player,
            PaperDialogScreen(
                id = targetId,
                title = tr("dialogs.common.loading-title", player),
                body = listOf(body(bodyKey, player)),
                buttons = emptyList(),
                exitButton = button("loading_back", "dialogs.common.back", player) { backAction(player) }
                    .copy(width = 200)
            ),
        )
        return token
    }

    private fun showError(player: Player, retry: (Player) -> Unit) {
        present(
            player,
            PaperDialogScreen(
                id = "ranks.error",
                title = tr("dialogs.common.error-title", player),
                body = listOf(body("dialogs.common.error", player)),
                buttons = errorActions(player, retry),
            ),
        )
    }

    private fun showRankStateError(player: Player, state: RankState, retry: (Player) -> Unit) {
        val key = when (state) {
            RankState.Missing -> "commands.rank-state.missing"
            is RankState.Conflict -> "commands.rank-state.conflict"
            else -> "commands.rank-state.unknown"
        }
        present(
            player,
            PaperDialogScreen(
                id = "ranks.rank-state-error",
                title = tr("dialogs.common.error-title", player),
                body = listOf(body(key, player)),
                buttons = errorActions(player, retry),
            ),
        )
    }

    private fun errorActions(player: Player, retry: (Player) -> Unit) = listOf(
        RankAtlas.control(button("retry", "dialogs.common.retry", player) { retry(player) },
            RankAtlas.Control.GREEN, RankAtlas.Icon.HOURGLASS),
        RankAtlas.control(button("help", "dialogs.common.help", player) { openHelp(player) },
            RankAtlas.Control.BLUE, RankAtlas.Icon.MAP),
    )

    private fun featureDisabled(player: Player, feature: String) {
        player.sendMessage(locale().chat("commands.feature-disabled", player, mapOf("feature" to tr(feature, player))))
        open(player)
    }

    /** One presenter boundary keeps every visit cancellable and Escape policy explicit. */
    private fun present(
        player: Player,
        screen: PaperDialogScreen,
        reopen: (() -> Unit)? = null,
        onDismiss: () -> Unit = { markNavigation(player) },
    ) {
        val footer = if (screen.id == "ranks.purchase") screen.exitButton else screen.exitButton.takeUnless { screen.id == "ranks.root" }?.copy(
            label = tr("dialogs.common.back", player), width = 200,
        )
        val prepared = screen.copy(exitButton = footer)
        val close = closeOnEscape(player) && footer?.closeDialogBeforeAction != false
        val view = RankAtlas.decorate(player, runtime, locale(), prepared, close)
        runtime.openInFlow(player, view, reopen ?: reopenFor(player, screen.id), onDismiss, close)
    }

    private fun reopenFor(player: Player, id: String): (() -> Unit)? = when (id) {
        "ranks.root" -> { { open(player) } }
        "ranks.benefits" -> { { loadSnapshot(player, { p, snapshot -> showBenefitCatalog(p, snapshot) }, "ranks.benefits") } }
        "ranks.perks" -> { { openPerks(player, "ranks.perks") } }
        "ranks.perks.presets" -> { { openPerkPresets(player) } }
        "ranks.weekly-kit" -> { { openWeeklyKit(player) } }
        "ranks.admin.analytics" -> { { openAnalytics(player) } }
        else -> null
    }

    private fun body(key: String, player: Player, values: Map<String, Component> = emptyMap()): PaperDialogBody =
        RankAtlas.panel { line(tr(key, player, values)) }

    private fun back(id: String, player: Player, action: () -> Unit): PaperDialogButton =
        button("back_$id", "dialogs.common.back", player, onClick = action)
            .copy(width = 200)

    private fun button(
        id: String,
        key: String,
        player: Player,
        tooltipKey: String? = null,
        close: Boolean = false,
        onClick: () -> Unit,
    ): PaperDialogButton = button(
        id,
        tr(key, player),
        tooltipKey?.let { tr(it, player) } ?: Component.empty(),
        close,
        onClick,
    )

    private fun button(
        id: String,
        label: Component,
        tooltip: Component = Component.empty(),
        close: Boolean = false,
        onClick: () -> Unit,
    ): PaperDialogButton = PaperDialogButton(
        id = PaperDialogActionId.of(id),
        label = label,
        tooltip = tooltip,
        width = 230,
        closeDialogBeforeAction = close,
        onClick = {
            markNavigation(it.player)
            onClick()
        },
    )

    private fun tr(key: String, player: Player, values: Map<String, Component> = emptyMap()): Component =
        locale().render(key, player, values)

    private fun markNavigation(player: Player): Long = serial.incrementAndGet().also { navigation[player.uniqueId] = it }

    private fun current(player: Player, token: Long): Boolean =
        player.isOnline && navigation[player.uniqueId] == token

    private fun SpecializationPath.icon() = when (this) {
        SpecializationPath.FARMING -> RankAtlas.Icon.WHEAT
        SpecializationPath.INDUSTRY -> RankAtlas.Icon.PICK
        SpecializationPath.TRADE -> RankAtlas.Icon.AUCTION
        SpecializationPath.EXPLORATION -> RankAtlas.Icon.COMPASS
        SpecializationPath.BUILDING -> RankAtlas.Icon.HOUSE
        SpecializationPath.COMMUNITY -> RankAtlas.Icon.SHIELD
    }

    private fun SpecializationPath.categoryKey() = "dialogs.perk-categories.${name.lowercase()}"

}


internal fun singleLineLabel(prefix: Component, name: Component): Component =
    prefix.append(Component.space()).append(name)

internal fun progressPercent(current: Long, required: Long): Int = when {
    required <= 0L -> 100
    else -> ((current.coerceIn(0L, required).toDouble() / required.toDouble()) * 100.0).toInt()
}

/** Retains the legacy <bar> substitution for operator locales, now rendered as a percentage. */
internal fun progressBar(current: Long, required: Long): Component =
    Component.text("${progressPercent(current, required)}%").color(TextColor.color(34, 211, 238))
