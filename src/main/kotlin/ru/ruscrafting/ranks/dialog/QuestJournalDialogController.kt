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
import ru.ruscrafting.ranks.clan.ClanQuestBoard
import ru.ruscrafting.ranks.dialog.QuestJournalLayout.Section
import ru.ruscrafting.ranks.quest.DailyQuestBoard
import ru.ruscrafting.ranks.quest.QuestPeriod
import ru.ruscrafting.ranks.text.RankLocale
import ru.ruscrafting.ranks.text.TooltipLayout
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.logging.Level
import java.util.logging.Logger

/** One scrolling journal. Opening a row delegates to the original owner of that quest. */
class QuestJournalDialogController(
    private val runtime: PaperDialogRuntime,
    private val stories: () -> StoryQuestService?,
    private val personal: DailyQuestDialogController,
    private val clan: ClanQuestDialogController,
    private val clanId: (UUID) -> String?,
    private val tasks: LifecycleTaskScope,
    private val locale: () -> RankLocale,
    private val logger: Logger,
    private val closeOnEscape: (Player) -> Boolean = { false },
    private val generation: () -> Long = { 0L },
    private val now: () -> Instant = Instant::now,
) : Listener {
    private val visits = mutableMapOf<UUID, Visit>()

    /** Per opening, never shared across players. A fold reuses the loaded boards, Back refreshes them. */
    private class Visit(val generation: Long, val memberOf: String?, var folded: Set<Section>) {
        var personal: DailyQuestBoard? = null
        var waitingForPersonal = true
        var clan: ClanQuestBoard? = null
        var waitingForClan = memberOf != null
        var clanFailed = false
    }

    fun beginFlowAndOpen(player: Player) {
        runtime.beginFlow(player)
        open(player)
    }

    fun open(player: Player) = open(player, emptySet())

    @EventHandler fun onQuit(event: PlayerQuitEvent) { visits.remove(event.player.uniqueId) }

    private fun open(player: Player, folded: Set<Section>) {
        val id = player.uniqueId
        val visit = Visit(generation(), clanId(id), folded)
        visits[id] = visit
        // Establish the history entry during the caller's click, before either asynchronous lookup.
        render(player, visit)
        val personalBoard = runCatching { personal.load(id) }.getOrElse { CompletableFuture.failedFuture(it) }
        personalBoard.whenCompleteSync(tasks) { board, failure ->
            if (!current(player, visit)) return@whenCompleteSync
            if (failure != null) logger.log(Level.WARNING, "Could not read personal quests for $id", failure)
            visit.waitingForPersonal = false
            visit.personal = board
            render(player, visit)
        }
        if (visit.memberOf == null) return
        val clanBoard = runCatching { clan.load(id) }.getOrElse { CompletableFuture.failedFuture(it) }
        clanBoard.whenCompleteSync(tasks) { board, failure ->
            if (!current(player, visit)) return@whenCompleteSync
            if (failure != null) logger.log(Level.WARNING, "Could not read clan quests for $id", failure)
            visit.waitingForClan = false
            visit.clanFailed = failure != null
            visit.clan = board?.takeIf { it.clanId == visit.memberOf }
            if (!visit.waitingForPersonal) render(player, visit)
        }
    }

    private fun render(player: Player, visit: Visit, notice: String? = null) {
        val id = player.uniqueId
        val hasClan = visit.memberOf != null && visit.memberOf == clanId(id)
        val team = visit.clan.takeIf { hasClan }
        val personal = visit.personal
        val provider = stories()
        var homeUnavailable = false
        // Optional introductions, including future ones, are discovered at their NPCs.
        val home = if (provider == null) null else runCatching {
            homeUnavailable = !provider.ready(id)
            if (homeUnavailable) null else provider.quests(id).firstOrNull { it.id() == FIRST_HOME }
        }.onFailure {
            homeUnavailable = true
            logger.log(Level.WARNING, "Could not read First Home for $id", it)
        }.getOrNull()
        val waiting = visit.waitingForPersonal || hasClan && visit.waitingForClan
        val warning = when {
            notice != null -> notice
            !visit.waitingForPersonal && personal == null -> "quest-journal.personal-error"
            hasClan && visit.clanFailed -> "quest-journal.clan-error"
            homeUnavailable -> "quest-journal.unavailable"
            else -> null
        }
        val shownAt = now()
        val actions = buildList {
            if (home != null) addAll(homeRow(player, visit, home))
            val clanSection = team?.takeIf { it.quests.isNotEmpty() }
            if (personal != null) addPersonal(player, visit, personal, shownAt)
            if (clanSection != null) addClan(player, visit, clanSection, shownAt)
            if (warning != null) {
                add(RankAtlas.control(button("refresh", tr("quest-journal.refresh", player)) {
                    if (current(player, visit)) open(player, visit.folded)
                }, RankAtlas.Control.BLUE, RankAtlas.Icon.HOURGLASS, size = RankAtlas.HALF))
                add(QuestJournalLayout.filler("refresh"))
            }
        }
        val message = when {
            warning != null -> warning
            waiting -> "daily-dialog.loading"
            actions.isEmpty() -> "daily-dialog.empty"
            else -> null
        }
        val screen = PaperDialogScreen(
            id = "ranks.journal", title = tr("quest-journal.title", player),
            body = if (message == null) emptyList() else listOf(RankAtlas.panel { line(tr(message, player)) }),
            buttons = actions, columns = 2,
        )
        val close = closeOnEscape(player)
        val view = RankAtlas.decorate(player, runtime, locale(), screen, close)
        runtime.openInFlow(player, view, { open(player, visit.folded) }, { visits.remove(id, visit) }, close)
    }

    private fun MutableList<PaperDialogButton>.addPersonal(
        player: Player, visit: Visit, board: DailyQuestBoard, shownAt: Instant,
    ) {
        val groups = board.quests.groupBy { it.quest.period }
        for (period in QuestPeriod.entries) {
            val quests = groups[period] ?: continue
            val section = when (period) {
                QuestPeriod.DAILY -> Section.DAILY
                QuestPeriod.WEEKLY -> Section.WEEKLY
            }
            addAll(heading(player, visit, section, quests.count { it.completed }, quests.size,
                board.expiresAt(quests.first().quest), shownAt))
            if (section in visit.folded) continue
            addAll(personal.rows(player, board, quests, shownAt, DailyQuestDialogController.Rows.GRID) { state ->
                if (leave(player, visit)) personal.showDetail(player, board, state)
            })
            if (quests.size % 2 != 0) add(QuestJournalLayout.filler(section))
        }
    }

    private fun MutableList<PaperDialogButton>.addClan(
        player: Player, visit: Visit, board: ClanQuestBoard, shownAt: Instant,
    ) {
        val deadline = QuestPeriod.WEEKLY.endExclusive(board.week).atStartOfDay(ZoneOffset.UTC).toInstant()
        addAll(heading(player, visit, Section.CLAN, board.completedCount, board.quests.size, deadline, shownAt))
        if (Section.CLAN in visit.folded) return
        board.quests.forEach { state ->
            add(clan.row(player, board, state, compact = true) {
                if (leave(player, visit)) {
                    if (board.clanId == clanId(player.uniqueId)) clan.detail(player, board, state)
                    else open(player, visit.folded)
                }
            })
        }
        if (board.quests.size % 2 != 0) add(QuestJournalLayout.filler(Section.CLAN))
    }

    private fun heading(
        player: Player, visit: Visit, section: Section, done: Int, total: Int, deadline: Instant, shownAt: Instant,
    ): List<PaperDialogButton> {
        val expanded = section !in visit.folded
        val name = section.name.lowercase()
        val values = mapOf(
            "done" to locale().text(done), "total" to locale().text(total),
            "time" to locale().renderQuestTimeRemaining(deadline, player, shownAt),
        )
        val caption = locale().render("quest-journal.tab-$name", player, values)
        val toggle = tr(if (expanded) "quest-journal.collapse" else "quest-journal.expand", player)
        val tip = TooltipLayout.dialog(listOf(locale().render("quest-journal.section-$name", player, values), toggle))
        val action = button("section_$name", caption, tip) {
            if (current(player, visit)) {
                visit.folded = if (expanded) visit.folded + section else visit.folded - section
                render(player, visit)
            }
        }
        return QuestJournalLayout.heading(action, section, expanded, toggle)
    }

    private fun homeRow(player: Player, visit: Visit, home: StoryQuestService.Quest): List<PaperDialogButton> {
        val state = when {
            home.status() == StoryQuestService.Status.COMPLETED -> RankAtlas.State.COMPLETED
            home.tracked() -> RankAtlas.State.SELECTED
            else -> RankAtlas.State.NORMAL
        }
        val title = tr("quest-journal.first-home-name", player)
        val caption = locale().render("dialogs.atlas.goal-${state.name.lowercase()}", player, mapOf("goal" to title))
        val progress = locale().render("dialogs.atlas.progress", player, mapOf(
            "value" to locale().text(home.completedSteps()), "target" to locale().text(home.totalSteps()),
        ))
        val status = tr("quest-journal.status-" + home.status().name.lowercase(), player)
        val tip = TooltipLayout.dialog(buildList {
            add(title.append(Component.text(" · ")).append(status))
            if (home.status() == StoryQuestService.Status.ACTIVE && home.currentGoal().isNotBlank() &&
                locale().usesRussian(player)) {
                // ARC currently supplies its live construction instruction only in Russian.
                add(Component.text(home.currentGoal()))
            } else if (home.status() != StoryQuestService.Status.COMPLETED) {
                add(tr("quest-journal.first-home-tip", player))
            }
            add(locale().render("quest-journal.steps", player, mapOf(
                "done" to locale().text(home.completedSteps()), "total" to locale().text(home.totalSteps()),
            )))
        })
        val action = button("story_first_home", caption, tip) {
            if (leave(player, visit)) {
                val opened = runCatching {
                    val service = stories()
                    service != null && service.ready(player.uniqueId) && service.open(player.uniqueId, FIRST_HOME)
                }.onFailure { logger.log(Level.WARNING, "Could not open First Home for ${player.uniqueId}", it) }.getOrDefault(false)
                if (!opened) {
                    visits[player.uniqueId] = visit
                    render(player, visit, "quest-journal.unavailable")
                }
            }
        }
        return QuestJournalLayout.single(
            action.copy(label = caption.append(Component.space()).append(progress)),
            RankAtlas.Icon.HOUSE, "home_status", status,
        )
    }

    private fun button(id: String, label: Component, tooltip: Component = Component.empty(), action: () -> Unit) =
        PaperDialogButton(PaperDialogActionId.of(id), label, tooltip = tooltip, width = RankAtlas.HALF, onClick = { action() })

    private fun tr(key: String, player: Player) = locale().render(key, player)
    private fun current(player: Player, visit: Visit) =
        player.isOnline && generation() == visit.generation && visits[player.uniqueId] === visit

    // A slow second board must never replace a detail dialog or a newer visit.
    private fun leave(player: Player, visit: Visit) = current(player, visit) && visits.remove(player.uniqueId, visit)

    private companion object { const val FIRST_HOME = "first_home" }
}
