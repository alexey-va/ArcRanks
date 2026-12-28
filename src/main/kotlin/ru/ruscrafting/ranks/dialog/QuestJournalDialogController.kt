package ru.ruscrafting.ranks.dialog

import net.kyori.adventure.text.Component
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.ruscrafting.onboarding.api.StoryQuestService
import ru.ruscrafting.ranks.text.RankLocale
import ru.ruscrafting.ranks.text.TooltipLayout
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Level
import java.util.logging.Logger

/** One journal entry point; the existing owners retain authored chains and recurring goals. */
class QuestJournalDialogController(
    private val runtime: PaperDialogRuntime,
    private val stories: () -> StoryQuestService?,
    private val openDaily: (Player) -> Unit,
    private val openClan: (Player) -> Unit,
    private val dailySummary: (Player) -> Pair<Component, Component>?,
    private val refreshTracking: (UUID) -> Unit,
    private val tasks: LifecycleTaskScope,
    private val locale: () -> RankLocale,
    private val logger: Logger,
    private val closeOnEscape: (Player) -> Boolean = { false },
    private val generation: () -> Long = { 0L },
) : Listener {
    private val visits = mutableMapOf<UUID, Visit>()
    private var serial = 0L

    fun beginFlowAndOpen(player: Player) {
        runtime.beginFlow(player)
        open(player)
    }

    fun open(player: Player) { show(player) }

    @EventHandler fun onQuit(event: PlayerQuitEvent) { visits.remove(event.player.uniqueId) }

    private fun show(player: Player, requestedPage: Int = 0, notice: String? = null, saving: Boolean = false): Visit {
        val visit = Visit(++serial, generation())
        visits[player.uniqueId] = visit
        val provider = stories()
        val snapshot = runCatching {
            if (provider?.ready(player.uniqueId) == true) provider.quests(player.uniqueId).toList() else null
        }.onFailure { logger.log(Level.WARNING, "Could not read story quest journal for ${player.uniqueId}", it) }.getOrNull()
        val tracked = snapshot?.firstOrNull { it.tracked() && it.status() == StoryQuestService.Status.ACTIVE }
        val suggestion = if (tracked == null) snapshot?.firstOrNull {
            it.id() == "first_home" && it.status() == StoryQuestService.Status.AVAILABLE
        } else null
        val featured = tracked ?: suggestion
        val ordered = snapshot.orEmpty().sortedWith(compareByDescending<StoryQuestService.Quest> { it == featured }
            .thenBy { when (it.status()) {
                StoryQuestService.Status.ACTIVE -> 0
                StoryQuestService.Status.AVAILABLE -> 1
                StoryQuestService.Status.COMPLETED -> 2
            } })
        val pages = maxOf(1, (ordered.size + PAGE_SIZE - 1) / PAGE_SIZE)
        val page = requestedPage.coerceIn(0, pages - 1)
        val daily = if (featured == null) dailySummary(player) else null
        val pageValues = mapOf("page" to locale().text(page + 1), "pages" to locale().text(pages))
        val title = if (pages == 1) tr("quest-journal.title", player)
            else tr("quest-journal.title", player).append(Component.text("  ")).append(
                locale().render("dialog-table.page-value", player, pageValues),
            )
        val screen = PaperDialogScreen(
            id = "ranks.journal",
            title = title,
            body = buildList {
                val status = when {
                    saving -> "quest-journal.saving"
                    notice != null -> notice
                    provider == null -> "quest-journal.unavailable"
                    snapshot == null -> "quest-journal.loading"
                    snapshot.isEmpty() -> "quest-journal.empty"
                    else -> null
                }
                val heading = when {
                    suggestion != null -> "quest-journal.suggested"
                    daily != null -> "quest-journal.personal"
                    else -> "dialogs.atlas.tracking"
                }
                val current = featured?.let { Component.text(it.title()) } ?: daily?.first ?: tr("dialogs.common.none", player)
                val completed = if (snapshot == null) tr("dialogs.common.none", player) else locale().render(
                    "dialogs.atlas.progress", player, mapOf(
                        "value" to locale().text(ordered.count { it.status() == StoryQuestService.Status.COMPLETED }),
                        "target" to locale().text(ordered.size),
                    ),
                )
                add(RankAtlas.header(
                    tr(heading, player) to current,
                    tr("quest-journal.stories", player) to completed,
                ))
                add(RankAtlas.panel(wide = true) {
                    when {
                        tracked != null -> fact(Component.text(tracked.currentGoal()) to progress(player, tracked))
                        suggestion != null -> line(tr("quest-journal.first-home-tip", player))
                        daily != null -> line(daily.second)
                        status == null -> line(tr("quest-journal.none", player))
                    }
                    if (status != null) line(tr(status, player))
                })
            },
            buttons = buildList {
                if (!saving) {
                    ordered.drop(page * PAGE_SIZE).take(PAGE_SIZE).forEachIndexed { index, quest ->
                        val state = when {
                            quest == tracked -> RankAtlas.State.SELECTED
                            quest.status() == StoryQuestService.Status.COMPLETED -> RankAtlas.State.COMPLETED
                            else -> RankAtlas.State.NORMAL
                        }
                        val title = Component.text(quest.title())
                        val caption = when (state) {
                            RankAtlas.State.SELECTED -> locale().render("dialogs.atlas.goal-selected", player, mapOf("goal" to title))
                            RankAtlas.State.COMPLETED -> locale().render("quest-journal.completed-entry", player, mapOf("quest" to title))
                            else -> locale().render("quest-journal.entry", player, mapOf("quest" to title))
                        }
                        val tip = TooltipLayout.dialog(listOf(
                            title, Component.text(quest.summary()),
                            tr("quest-journal.status-${quest.status().name.lowercase()}", player), progress(player, quest),
                        ))
                        val action = button("story_$index", caption, tip) {
                            if (current(player, visit)) openStory(player, quest.id(), page)
                        }
                        val icon = when (quest) {
                            tracked -> RankAtlas.Icon.COMPASS
                            suggestion -> RankAtlas.Icon.HOUSE
                            else -> RankAtlas.Icon.BOOK
                        }
                        add(RankAtlas.entry(action, state, icon))
                    }
                }
                add(RankAtlas.control(button("daily", tr("dialogs.atlas.personal", player), tr("quest-journal.daily-tip", player)) {
                    if (current(player, visit)) openDaily(player)
                }, RankAtlas.Control.GREEN, RankAtlas.Icon.MAP, RankAtlas.HALF))
                add(RankAtlas.control(button("clan", tr("dialogs.atlas.clan", player), tr("quest-journal.clan-tip", player)) {
                    if (current(player, visit)) openClan(player)
                }, RankAtlas.Control.BLUE, RankAtlas.Icon.DUEL, RankAtlas.HALF))
                if (!saving) {
                    if (tracked != null) add(RankAtlas.control(button("stop_tracking",
                        tr("dialogs.atlas.stop", player), tr("quest-journal.stop", player)) {
                        if (current(player, visit)) clearTracking(player, page)
                    }, RankAtlas.Control.WOOD, RankAtlas.Icon.COMPASS, RankAtlas.HALF))
                    add(RankAtlas.control(button("refresh", tr("quest-journal.refresh", player)) {
                        if (current(player, visit)) show(player, page)
                    }, RankAtlas.Control.BLUE, RankAtlas.Icon.HOURGLASS, RankAtlas.HALF))
                    addAll(RankAtlas.navigation(page, pages, caption = { to ->
                        locale().render("dialogs.atlas.turn", player, mapOf("page" to locale().text(to + 1)))
                    }) { id, to, label ->
                        button(id, label) { if (current(player, visit)) show(player, to) }
                    })
                }
            },
            columns = 2,
        )
        val close = closeOnEscape(player)
        val view = RankAtlas.decorate(player, runtime, locale(), screen, close)
        runtime.openInFlow(player, view, { show(player, page) }, { visits.remove(player.uniqueId, visit) }, close)
        return visit
    }

    private fun openStory(player: Player, id: String, page: Int) {
        val provider = stories()
        if (provider == null || !provider.ready(player.uniqueId) || !provider.open(player.uniqueId, id)) {
            show(player, page, "quest-journal.unavailable")
        }
    }

    private fun clearTracking(player: Player, page: Int) {
        val provider = stories() ?: run { show(player, page, "quest-journal.unavailable"); return }
        val visit = show(player, page, saving = true)
        runCatching { provider.track(player.uniqueId, null).toCompletableFuture() }
            .getOrElse { CompletableFuture.failedFuture(it) }.whenCompleteSync(tasks) { _, failure ->
                if (failure != null) logger.log(Level.WARNING, "Could not clear story quest tracking for ${player.uniqueId}", failure)
                else refreshTracking(player.uniqueId)
                if (current(player, visit)) show(player, page, if (failure == null) null else "quest-journal.failed")
            }
    }

    private fun progress(player: Player, quest: StoryQuestService.Quest) = locale().render("quest-journal.steps", player,
        mapOf("done" to locale().text(quest.completedSteps()), "total" to locale().text(quest.totalSteps())))

    private fun button(id: String, label: Component, tooltip: Component = Component.empty(), action: () -> Unit) = PaperDialogButton(
        id = PaperDialogActionId.of(id), label = label, tooltip = tooltip, width = RankAtlas.HALF, onClick = { action() },
    )

    private fun tr(key: String, player: Player) = locale().render(key, player)
    private fun current(player: Player, visit: Visit) = player.isOnline && generation() == visit.generation && visits[player.uniqueId] == visit
    private data class Visit(val token: Long, val generation: Long)

    private companion object { const val PAGE_SIZE = 4 }
}
