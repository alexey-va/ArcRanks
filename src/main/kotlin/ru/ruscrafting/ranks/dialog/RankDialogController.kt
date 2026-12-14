package ru.ruscrafting.ranks.dialog

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.format.TextColor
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
import ru.arc.paper.menu.PaperDialogNavigation
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.menu.DialogTables
import ru.arc.paper.menu.DialogDecoration
import ru.arc.paper.menu.DialogTextLayout
import ru.ruscrafting.ranks.admin.AdminProgressAdvanceResult
import ru.ruscrafting.ranks.admin.AdminProgressService
import ru.ruscrafting.ranks.analytics.AnalyticsService
import ru.ruscrafting.ranks.analytics.TelemetryHealthSnapshot
import ru.ruscrafting.ranks.config.ArcRanksSettings
import ru.ruscrafting.ranks.config.PromotionMode
import ru.ruscrafting.ranks.domain.MasteryLevel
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
        val questSummary = if (quests == null) tr("dialogs.overview.quests-unloaded", player) else tr(
            "dialogs.overview.quests-progress", player, mapOf(
                "done" to locale().text(quests.quests.count { it.completed }),
                "total" to locale().text(quests.quests.size),
            ),
        )
        val buttons = buildList {
            if (offer.blocked == null) add(button("promote", if (offer.authorized) "dialogs.purchase.finish-open" else "dialogs.purchase.open", player, "dialogs.purchase.review") { openPurchase(player) })
            add(button("benefits", "dialogs.overview.benefits", player) { showBenefitCatalog(player, snapshot) })
            add(button("daily_quests", tr("dialogs.overview.quests", player), TooltipLayout.dialog(listOf(
                tr("dialogs.overview.quests-purpose", player), Component.empty(), questSummary,
            ))) { openDailyQuests(player) })
            if (settings().features.perks) add(button("perks", "dialogs.overview.perks", player) { openPerks(player) })
            if (player.hasPermission(RankPassportMenu.ADMIN_GRANT_PERMISSION)) {
                add(button("admin_advance", "dialogs.admin.advance", player, "dialogs.admin.advance-tooltip") { adminAdvance(player) })
            }
            if (player.hasPermission(RankPassportMenu.ADMIN_ANALYTICS_PERMISSION)) {
                add(button("admin_analytics", "dialogs.admin.analytics-button", player, "dialogs.admin.analytics-tooltip") { openAnalytics(player) })
            }
        }
        val rows = buildList {
            if (offer.target == null) {
                add(offer.label("played") to locale().renderPlaytime(evaluation.activeMinutesCurrent, null, player))
            } else {
                add(offer.label("next") to offer.rankName)
                add(offer.fullTime())
                addAll(offer.funds())
            }
        }
        present(player, PaperDialogScreen(
            id = "ranks.root",
            title = offer.label("title"),
            body = buildList {
                feedback?.let { add(PaperDialogBody(it, 365)) }
                add(RankEmblems.heading(evaluation.currentRank.id,
                    tr(evaluation.currentRank.displayNameKey, player).colorIfAbsent(TextColor.color(0xf4d87a)),
                    factTable(rows)))
                addAll(earlyRequirements(offer))
                if (offer.blocked != "incomplete" && offer.blocked != "insufficient") {
                    add(PaperDialogBody(offer.label(offer.blocked ?: if (offer.authorized) "finish-note" else "ready"), 365))
                }
            },
            buttons = buttons.map { action ->
                val compact = action.copy(width = 164)
                if (action.id.value == "promote") promotionButton(compact, confirm = false) else compact
            },
            columns = 2,
        ))
    }

    private fun factTable(rows: List<Pair<Component, Component>>): PaperDialogBody =
        DialogTables.factsBody(rows, DialogTables.FactsLayout.ROWS,
            DialogTables.PanelSpec(DialogTables.PanelSkin.ORNATE, maxWidth = 365, columns = 1, fitContent = true))

    private fun earlyRequirements(offer: RankPurchaseView): List<PaperDialogBody> {
        val heading = offer.earlyHeading() ?: return emptyList()
        val goals = factTable(offer.earlyGoals())
        return listOf(PaperDialogBody(joined(heading, Component.empty(), goals.text), 365))
    }

    private fun showBenefitCatalog(player: Player, snapshot: RankPlayerSnapshot) {
        val currentOrder = snapshot.evaluation?.currentRank?.order ?: 0
        val ranks = catalog().ranks
        val threeColumns = ranks.size == 9
        present(
            player,
            PaperDialogScreen(
                id = "ranks.benefits",
                title = tr("dialogs.benefits.title", player),
                // At 1920×1080 with GUI scale 4, the 480px viewport leaves 460px after margins.
                body = listOf(PaperDialogBody(tr("dialogs.benefits.intro", player), 460)),
                buttons = ranks.map { rank ->
                    val stateKey = when {
                        rank.order < currentOrder -> "dialogs.benefits.completed"
                        rank.order == currentOrder -> "dialogs.benefits.current"
                        rank.order == currentOrder + 1 -> "dialogs.benefits.next"
                        else -> "dialogs.benefits.locked"
                    }
                    val caption = singleLineLabel(
                        tr(stateKey, player),
                        tr(rank.displayNameKey, player)
                            .append(Component.space())
                            .append(navigationMarker()),
                    )
                    button(
                        "rank_${rank.id.value}",
                        label = RankEmblems.buttonLabel(rank.id, caption),
                        tooltip = tr("dialogs.benefits.open-tooltip", player),
                    ) { showBenefits(player, snapshot, rank) }.let {
                        if (threeColumns) it.copy(width = 152) else it
                    }
                },
                exitButton = back("root", player) { open(player) },
                columns = if (threeColumns) 3 else 2,
            ),
        )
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
        val content = buildList<PaperDialogBody> {
            val group = groups.getOrNull(selected)
            if (group != null) {
                val rows = mutableListOf<Pair<Component, Component>>()
                fun flush() {
                    if (rows.isNotEmpty()) {
                        add(DialogTables.body(rows.toList(), DialogTables.Spec(rowSeparators = true), headers = null, frame = DialogTables.Frame.COMMON, width = 468, columns = DialogTables.Columns.AUTO))
                        rows.clear()
                    }
                }
                group.second.forEach { key ->
                    val text = tr(key, player)
                    val row = RankBenefitLayout.row(text)
                    if (row != null) rows += row else {
                        flush()
                        add(DialogTextLayout.modelBody(text, width = 468))
                    }
                }
                flush()
                this[0] = RankEmblems.heading(rank.id, tr(group.first, player), first())
            }
        }
        present(
            player,
            PaperDialogScreen(
                id = "ranks.benefits.detail",
                title = tr(rank.displayNameKey, player),
                body = content,
                buttons = if (groups.size <= 1) emptyList() else groups.mapIndexed { index, group ->
                    button("section_$index", Component.text((if (index == selected) "✔ " else "○ ") +
                        net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(tr(group.first, player)),
                        TextColor.color(if (index == selected) 0x9bd48d else 0xffffff)), Component.empty()) {
                        if (index != selected) showBenefits(player, snapshot, rank, index)
                    }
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
        val rows = (1..2).map { slot ->
            val perk = snapshot.perkSlots[slot]?.let(currentCatalog::require)
            tr("dialog-table.perk-slot", player, mapOf("slot" to locale().text(slot))) to
                (perk?.let { joined(tr(it.nameKey, player), tr(it.descriptionKey, player)) }
                    ?: tr("dialogs.common.none", player))
        }
        present(
            player,
            PaperDialogScreen(
                id = "ranks.perks",
                title = tr("dialogs.perks.title", player),
                body = listOf(body("dialogs.perks.intro", player), DialogTables.body(rows, headers = null, frame = DialogTables.Frame.EPIC, width = 320, columns = DialogTables.Columns.AUTO)),
                buttons = listOf(
                    button("slot_1", label = tr("dialogs.perks.choose-slot", player, mapOf("slot" to locale().text(1)))) { showPerkCategories(player, snapshot, 1) },
                    button("slot_2", label = tr("dialogs.perks.choose-slot", player, mapOf("slot" to locale().text(2)))) { showPerkCategories(player, snapshot, 2) },
                    button("presets", "dialogs.perks.presets.open", player) { showPerkPresets(player, snapshot) },
                ),
                exitButton = back("root", player) { open(player) },
                columns = 2,
            ),
        )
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
        val rows = PerkPreset.entries.map { preset ->
            val selection = presets[preset] ?: PerkSelection.EMPTY
            val label = tr("dialogs.perks.presets.${preset.storageId}", player)
            val preview = if (selection.slots.isEmpty()) {
                tr("dialogs.perks.presets.empty", player)
            } else {
                tr("dialogs.perks.presets.preview", player, mapOf(
                    "preset" to label,
                    "slot-1" to presetSlotLabel(player, snapshot, perkCatalog, selection, 1),
                    "slot-2" to presetSlotLabel(player, snapshot, perkCatalog, selection, 2),
                ))
            }
            label to preview
        }
        val buttons = PerkPreset.entries.flatMap { preset ->
            val label = tr("dialogs.perks.presets.${preset.storageId}", player)
            listOf(
                button("apply_${preset.storageId}", label = tr("dialogs.perks.presets.apply", player, mapOf("preset" to label))) {
                    applyPerkPreset(player, preset)
                },
                button("save_${preset.storageId}", label = tr("dialogs.perks.presets.save", player, mapOf("preset" to label))) {
                    savePerkPreset(player, preset)
                },
            )
        }
        present(
            player,
            PaperDialogScreen(
                id = "ranks.perks.presets",
                title = tr("dialogs.perks.presets.title", player),
                body = listOf(body("dialogs.perks.presets.intro", player), DialogTables.body(rows, headers = null, frame = DialogTables.Frame.RARE, width = 320, columns = DialogTables.Columns.AUTO)),
                buttons = buttons,
                exitButton = back("perks", player) { openPerks(player) },
                columns = 2,
            ),
            reopen = { openPerkPresets(player) },
        )
    }

    private fun presetSlotLabel(
        player: Player,
        snapshot: RankPlayerSnapshot,
        catalog: PerkCatalog,
        selection: PerkSelection,
        slot: Int,
    ): Component {
        val perkId = selection.slots[slot] ?: return tr("dialogs.common.none", player)
        val perk = catalog.perks.firstOrNull { it.id == perkId }
            ?: return tr("dialogs.perks.presets.unavailable", player)
        return if (!perk.isUnlocked(snapshot.mastery)) {
            joined(tr(perk.nameKey, player), tr("dialogs.perks.presets.unavailable", player))
        } else {
            tr(perk.nameKey, player)
        }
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
                body = listOf(body("dialogs.perks.slot-intro", player, mapOf("slot" to locale().text(slot)))),
                buttons = SpecializationPath.entries.map { path ->
                    button(
                        "category_${path.name.lowercase()}",
                        label = tr("dialogs.perks.path", player, mapOf("path" to tr(path.categoryKey(), player))),
                    ) { showPerkCategory(player, snapshot, slot, path) }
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
        val cards = definitions.map { perk ->
            val state = when {
                perk.id in snapshot.activePerks -> "dialogs.perks.state-active"
                !perk.isUnlocked(snapshot.mastery) -> "dialogs.perks.state-locked"
                else -> "dialogs.perks.state-available"
            }
            DialogTables.body(listOf(
                tr(perk.nameKey, player) to tr(perk.descriptionKey, player),
                tr("dialogs.purchase.required-rank", player) to joined(
                    requiredRank(player, perk), tr(state, player),
                ),
            ), DialogTables.Spec(rowSeparators = true), frame = when (perk.requiredMastery) {
                MasteryLevel.NONE, MasteryLevel.I -> DialogTables.Frame.COMMON
                MasteryLevel.II -> DialogTables.Frame.RARE
                MasteryLevel.III, MasteryLevel.IV, MasteryLevel.V, MasteryLevel.VI -> DialogTables.Frame.LEGENDARY
            }, width = 468, columns = DialogTables.Columns.VALUE_WIDE)
        }
        val buttons = definitions.mapIndexed { index, perk ->
            val selected = snapshot.perkSlots[slot] == perk.id
            val locked = !selected && !perk.isUnlocked(snapshot.mastery)
            val values = mapOf("perk" to tr(perk.nameKey, player))
            if (locked) {
                button(
                    "perk_${index + 1}",
                    label = tr("dialogs.perks.unavailable", player, values),
                    tooltip = tr(
                        "dialogs.perks.unavailable-tooltip",
                        player,
                        values + mapOf("rank" to requiredRank(player, perk)),
                    ),
                ) { showPerkCategory(player, snapshot, slot, path, currentPage) }
            } else {
                button(
                    "perk_${index + 1}",
                    label = tr(if (selected) "dialogs.perks.disable" else "dialogs.perks.select", player, values),
                    tooltip = tr(perk.descriptionKey, player),
                ) { changePerk(player, slot, perk.id, selected) }
            }
        }
        val navigation = buildList {
            if (currentPage > 0) add(button("previous_page", "daily-dialog.previous", player) {
                showPerkCategory(player, snapshot, slot, path, currentPage - 1)
            })
            if (currentPage + 1 < pages.size) add(button("next_page", "daily-dialog.next", player) {
                showPerkCategory(player, snapshot, slot, path, currentPage + 1)
            })
        }
        present(
            player,
            PaperDialogScreen(
                id = "ranks.perks.category",
                title = tr(path.categoryKey(), player),
                body = listOf(body("dialogs.perks.path-intro", player, mapOf(
                    "category" to tr(path.categoryKey(), player),
                    "slot" to locale().text(slot),
                ))) + cards,
                buttons = buttons + navigation,
                exitButton = back("categories", player) { showPerkCategories(player, snapshot, slot) },
                columns = 1,
            ),
        )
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
                if (target != null) {
                    val rows = offer.funds()
                    val panel = factTable(if (blocked == "incomplete") rows + offer.fullTime() else rows)
                    add(RankEmblems.heading(target.id, offer.rankName.colorIfAbsent(TextColor.color(0xf4d87a)), panel))
                }
                if (blocked == "incomplete") addAll(earlyRequirements(offer))
                add(PaperDialogBody(offer.label(blocked ?: if (offer.authorized) "finish-note" else "confirm-note"), 365))
            }
            present(player, PaperDialogScreen(
                id = "ranks.purchase",
                title = offer.label("confirm-title"),
                body = bodies,
                buttons = if (blocked == null && target != null) listOf(promotionButton(button(
                    "confirm", offer.label(if (offer.authorized) "finish" else "confirm", mapOf("price" to offer.price))
                ) { confirmPurchase(player, target, offer) })) else emptyList(),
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
                    body = listOf(DialogTables.body(
                        listOf("days", "players", "passport", "accepted", "completed", "perks", "promotions", "dropped").map { key ->
                            tr("dialog-table.analytics-$key", player) to values.getValue(key)
                        },
                        headers = null, frame = DialogTables.Frame.COMMON, width = 320, columns = DialogTables.Columns.AUTO,
                    )),
                    buttons = settings().analytics.windows.map { window ->
                        button("window_$window", label = tr("dialogs.admin.analytics-window", player, mapOf("days" to locale().text(window)))) {
                            openAnalytics(player, window)
                        }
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
                buttons = listOf(
                    button("retry", "dialogs.common.retry", player) { retry(player) },
                    button("help", "dialogs.common.help", player) { openHelp(player) },
                ),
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
                body = listOf(PaperDialogBody(tr(key, player), 468)),
                buttons = listOf(
                    button("retry", "dialogs.common.retry", player) { retry(player) },
                    button("help", "dialogs.common.help", player) { openHelp(player) },
                ),
            ),
        )
    }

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
        val prepared = PaperDialogNavigation.bottom(
            screen.copy(exitButton = footer),
            screen.buttons.firstOrNull { it.id.value == "previous_page" }?.let {
                PaperDialogNavigation.previous(it, tr("daily-dialog.previous", player))
            },
            screen.buttons.firstOrNull { it.id.value == "next_page" }?.let {
                PaperDialogNavigation.next(it, tr("daily-dialog.next", player))
            },
        )
        runtime.openInFlow(player, prepared, reopen ?: reopenFor(player, screen.id), onDismiss,
            closeOnEscape(player) && footer?.closeDialogBeforeAction != false)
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
        PaperDialogBody(tr(key, player, values), 468)

    /** Library frame 12 opens the offer. Only the actual confirmation gets the green check (21). */
    private fun promotionButton(button: PaperDialogButton, confirm: Boolean = true): PaperDialogButton {
        val base = if (confirm) 0xF9000 else 0xF9088
        val frame = DialogDecoration.ButtonFrame(
            DialogDecoration.Glyph(base, 16), DialogDecoration.Glyph(base + 1, 17), DialogDecoration.Glyph(base + 3, 15),
        )
        return button.copy(label = DialogDecoration.library().buttonLabel(
            button.label, button.width, frame, if (confirm) DialogDecoration.Glyph(0xF9060, 11) else null,
        ))
    }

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

    private fun joined(vararg lines: Component): Component = Component.join(
        JoinConfiguration.separator(Component.newline()),
        lines.asList(),
    )

    private fun navigationMarker(): Component = Component.text("›").color(TextColor.color(0xffffff))

    private fun markNavigation(player: Player): Long = serial.incrementAndGet().also { navigation[player.uniqueId] = it }

    private fun current(player: Player, token: Long): Boolean =
        player.isOnline && navigation[player.uniqueId] == token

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
