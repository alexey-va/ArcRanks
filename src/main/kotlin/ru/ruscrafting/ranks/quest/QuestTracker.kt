package ru.ruscrafting.ranks.quest

import net.kyori.adventure.bossbar.BossBar
import net.kyori.adventure.text.Component
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.Plugin
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.ruscrafting.ranks.text.RankLocale
import ru.ruscrafting.ranks.analytics.ExternalArcProductTelemetryBridge
import java.time.Clock
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException

/** One daily HUD per online player; scoreboard mode chooses an unfinished quest when no pin exists.
 * SQL owns the selection, lifecycle-scoped main-thread sessions own throttling and stale callbacks.
 */
class QuestTracker(
    private val plugin: Plugin,
    private val tasks: LifecycleTaskScope,
    private val catalog: () -> DailyQuestCatalog,
    private val locale: () -> RankLocale,
    private val repository: QuestTrackingRepository,
    private val loadBoard: (UUID) -> CompletableFuture<DailyQuestBoard>,
    private val clock: Clock = Clock.systemUTC(),
    private val storyTracked: (UUID) -> Boolean = { false },
    private val serverId: String,
    private val loadBoards: (List<UUID>) -> Map<UUID, CompletableFuture<DailyQuestBoard>> = { it.associateWith(loadBoard) },
) : Listener, AutoCloseable {
    private val sessions = mutableMapOf<UUID, Session>()
    private val hud = java.util.concurrent.ConcurrentHashMap<UUID, QuestHudSnapshot>()
    private val pendingWrites = java.util.concurrent.ConcurrentHashMap.newKeySet<CompletableFuture<Unit>>()

    fun install() {
        plugin.server.pluginManager.registerEvents(this, plugin)
        plugin.server.onlinePlayers.forEach(::join)
        tasks.runTimer(20, 20) {
            sessions.values.toList().forEach { session ->
                val activeStory = storyTracked(session.player.uniqueId)
                if (activeStory) clearHud(session)
                else if (session.player.isDead) clearBar(session)
                if (session.storyOverride && !activeStory) refresh(session.player.uniqueId, forceBoardLoad = false)
                session.storyOverride = activeStory
            }
        }
        tasks.runTimer(100, 100) {
            val pending = mutableListOf<Session>()
            sessions.values.toList().forEach { session ->
                if (!session.loaded) loadSelection(session) else refresh(session.player.uniqueId, forceBoardLoad = false, pending)
            }
            pending.chunked(32).forEach { group ->
                val ids = group.map { it.player.uniqueId }
                val loads = try {
                    loadBoards(ids)
                } catch (rejected: RejectedExecutionException) {
                    // SQL admission may reject synchronously. Release every pending HUD for the next refresh.
                    ids.associateWith { CompletableFuture.failedFuture<DailyQuestBoard>(rejected) }
                }
                group.forEach { session -> awaitBoard(session, loads.getValue(session.player.uniqueId)) }
            }
        }
    }

    @EventHandler fun onJoin(event: PlayerJoinEvent) = join(event.player)
    @EventHandler fun onQuit(event: PlayerQuitEvent) { sessions.remove(event.player.uniqueId)?.let(::clearHud) }
    @EventHandler fun onWorldChange(event: PlayerChangedWorldEvent) {
        val playerId = event.player.uniqueId
        val session = sessions[playerId] ?: return
        val board = session.board?.takeIf { it.day == DailyQuest.day(clock.instant()) }
        val selectedId = board?.let { selected(playerId, it) }
        publishBossBar(session, board?.quests?.firstOrNull { it.quest.id == selectedId && !it.completed })
    }

    override fun close() {
        sessions.values.forEach(::clearHud)
        sessions.clear()
        hud.clear()
        pendingWrites.forEach { it.cancel(false) }
        pendingWrites.clear()
    }

    private fun join(player: Player) {
        val session = Session(player)
        sessions[player.uniqueId] = session
        loadSelection(session)
    }

    private fun loadSelection(session: Session) {
        if (session.refreshing || !current(session)) return
        session.refreshing = true
        repository.load(session.player.uniqueId).thenCombine(repository.loadMode(session.player.uniqueId)) { selection, mode -> selection to mode }
            .whenCompleteSync(tasks) { loaded, failure ->
            if (!current(session)) return@whenCompleteSync
            session.refreshing = false
            session.loaded = failure == null
            session.selection = loaded?.first
            session.mode = loaded?.second ?: QuestDisplayMode.SCOREBOARD
            session.autoSelect = session.selection != null || session.mode == QuestDisplayMode.SCOREBOARD
            session.prewarm = failure == null
            if (failure == null) refresh(session.player.uniqueId)
        }
    }

    fun selected(playerId: UUID, board: DailyQuestBoard): String? =
        sessions[playerId]?.selection?.takeIf { selection -> !storyTracked(playerId) && catalog().trackingEnabled && selection.day == board.day &&
            board.quests.any { it.quest.id == selection.questId && !it.completed } }?.questId

    fun displayMode(playerId: UUID): QuestDisplayMode = sessions[playerId]?.mode ?: QuestDisplayMode.SCOREBOARD

    /** Main-thread journal projection; opening the journal never assigns another daily board. */
    fun summary(player: Player): Pair<Component, Component>? {
        if (storyTracked(player.uniqueId)) return null
        val session = sessions[player.uniqueId] ?: return null
        val board = session.board?.takeIf { it.day == DailyQuest.day(clock.instant()) } ?: return null
        val state = board.quests.firstOrNull { it.quest.id == session.selection?.questId && !it.completed } ?: return null
        val view = QuestTrackingView.of(state)
        return locale().render("daily.${state.quest.textId}.name", player) to locale().render(
            "daily.tracking.bossbar", player, mapOf(
                "goal" to locale().render("daily.${view.stepTextId ?: view.textId}.name", player),
                "value" to locale().text(view.value), "target" to locale().text(view.target),
            ),
        )
    }

    fun displaySettingsAvailable(playerId: UUID): Boolean = sessions[playerId]?.let {
        current(it) && it.loaded && !it.busy && catalog().trackingEnabled
    } ?: false

    fun placeholder(playerId: UUID, key: String): String? =
        hud[playerId]?.takeIf { catalog().trackingEnabled && it.day == DailyQuest.day(clock.instant()) }?.placeholder(key) ?: QuestHudSnapshot.emptyPlaceholder(key)

    fun cycleDisplay(player: Player): CompletableFuture<Unit> =
        selectDisplay(player, displayMode(player.uniqueId).next())

    fun selectDisplay(player: Player, next: QuestDisplayMode): CompletableFuture<Unit> {
        val session = sessions[player.uniqueId] ?: return unavailable(player)
        if (!displaySettingsAvailable(player.uniqueId)) return unavailable(player)
        if (session.mode == next) return CompletableFuture.completedFuture(Unit)
        session.busy = true
        val result = CompletableFuture<Unit>()
        pendingWrites.add(result)
        result.whenComplete { _, _ -> pendingWrites.remove(result) }
        repository.saveMode(player.uniqueId, next).whenComplete { _, error ->
            val scheduled = tasks.runSync {
                if (current(session)) {
                    session.busy = false
                    if (error == null) {
                        session.mode = next
                        session.lastView = null
                        session.lastSentAt = null
                        clearHud(session)
                        if (next == QuestDisplayMode.SCOREBOARD && session.selection == null) {
                            session.autoSelect = session.manualUnpinDay != DailyQuest.day(clock.instant())
                            session.prewarm = true
                        }
                        refresh(player.uniqueId)
                    }
                }
                if (error == null) result.complete(Unit) else result.completeExceptionally(error)
            }
            if (scheduled == null) result.cancel(false)
        }
        return result
    }

    fun toggle(player: Player, board: DailyQuestBoard, questId: String, forceSelect: Boolean = false): CompletableFuture<Unit> {
        val session = sessions[player.uniqueId] ?: return unavailable(player)
        val state = board.quests.firstOrNull { it.quest.id == questId && !it.completed }
            ?: board.quests.firstOrNull { it.quest.id == questId }
        if (!current(session) || session.player !== player || !catalog().trackingEnabled || !session.loaded || session.busy || state == null || state.completed ||
            board.day != DailyQuest.day(clock.instant())) return unavailable(player)
        session.busy = true
        val next = TrackedQuest(board.day, questId)
        val stopping = session.selection == next && !forceSelect
        val result = CompletableFuture<Unit>()
        pendingWrites.add(result)
        result.whenComplete { _, _ -> pendingWrites.remove(result) }
        val write = if (stopping) repository.clear(player.uniqueId, next) else repository.save(player.uniqueId, next)
        write.whenComplete { _, failure ->
            val scheduled = tasks.runSync {
                if (current(session)) {
                    session.busy = false
                    if (failure == null) {
                        ExternalArcProductTelemetryBridge.dailyQuestTrackingChanged(
                            player.uniqueId, board.day.toString(), questId, selected = !stopping,
                        )
                        session.selection = if (stopping) null else next
                        session.autoSelect = !stopping
                        session.manualUnpinDay = if (stopping) next.day else null
                        clearHud(session)
                        session.lastView = null
                        session.lastSentAt = null
                        player.sendMessage(locale().chat("daily.tracking.${if (stopping) "stopped" else "started"}", player,
                            mapOf("quest-name" to locale().render("daily.${state.quest.textId}.name", player))))
                        refresh(player.uniqueId)
                    }
                }
                if (failure == null) result.complete(Unit) else result.completeExceptionally(failure)
            }
            if (scheduled == null) result.cancel(false)
        }
        return result
    }

    /** Called after a successful local flush/external event; periodic refresh also catches rollover. */
    fun refresh(playerId: UUID) {
        refresh(playerId, forceBoardLoad = true)
    }

    private fun refresh(playerId: UUID, forceBoardLoad: Boolean, pending: MutableList<Session>? = null) {
        val session = sessions[playerId] ?: return
        if (!catalog().trackingEnabled || storyTracked(playerId)) { clearHud(session); return }
        if (!current(session)) return
        if (session.busy || session.refreshing) {
            if (forceBoardLoad) session.prewarm = true
            return
        }
        val selection = session.selection
        val today = DailyQuest.day(clock.instant())
        if (selection == null && session.manualUnpinDay != null && session.manualUnpinDay != today) {
            session.manualUnpinDay = null
            session.autoSelect = session.mode == QuestDisplayMode.SCOREBOARD
        }
        val boardIsCurrent = session.boardDay == today && session.board != null
        val needsBoardLoad = selection != null || forceBoardLoad || session.prewarm || !boardIsCurrent
        if (!needsBoardLoad) {
            if (session.mode == QuestDisplayMode.SCOREBOARD) {
                session.board?.let { publish(session, it, null) }
            } else {
                hud.remove(playerId)
            }
            return
        }
        session.refreshing = true
        session.prewarm = false
        if (pending != null) {
            pending += session
            return
        }
        val load = try {
            loadBoard(playerId)
        } catch (rejected: RejectedExecutionException) {
            CompletableFuture.failedFuture(rejected)
        }
        awaitBoard(session, load)
    }

    private fun awaitBoard(session: Session, load: CompletableFuture<DailyQuestBoard>) {
        val playerId = session.player.uniqueId
        val selection = session.selection
        load.whenCompleteSync(tasks) { board, failure ->
            if (!current(session) || session.busy || session.selection != selection) {
                session.refreshing = false
                return@whenCompleteSync
            }
            if (failure != null || board == null) {
                session.refreshing = false
                if (selection == null) session.prewarm = true
                return@whenCompleteSync
            }
            if (board.day != DailyQuest.day(clock.instant())) {
                session.refreshing = false
                session.prewarm = true
                hud.remove(playerId)
                return@whenCompleteSync
            }
            session.board = board
            session.boardDay = board.day
            if (selection == null) {
                session.refreshing = false
                val fallback = if (session.autoSelect && session.mode == QuestDisplayMode.SCOREBOARD) {
                    board.quests.firstOrNull { !it.completed }
                } else null
                if (fallback != null) {
                    saveDefault(session, board, fallback)
                } else {
                    publish(session, board, null)
                }
                return@whenCompleteSync
            }
            val state = board.quests.firstOrNull { it.quest.id == selection.questId && !it.completed }
                ?: board.quests.firstOrNull { it.quest.id == selection.questId }
            if (board.day != selection.day || state == null || state.completed) {
                session.selection = null
                hud.remove(playerId)
                if (session.mode != QuestDisplayMode.OFF && board.day == selection.day && state?.completed == true) {
                    session.player.sendActionBar(locale().render("daily.tracking.completed", session.player,
                        mapOf("quest-name" to locale().render("daily.${state.quest.textId}.name", session.player))))
                }
                val fallback = if (session.autoSelect && session.mode == QuestDisplayMode.SCOREBOARD) {
                    board.quests.firstOrNull { !it.completed }
                } else null
                if (fallback != null) {
                    saveDefault(session, board, fallback)
                } else {
                    session.refreshing = false
                    publish(session, board, null)
                    repository.clear(playerId, selection).exceptionally {
                        plugin.logger.warning("Could not clear expired quest tracking: ${it.javaClass.simpleName}"); null
                    }
                }
                return@whenCompleteSync
            }
            session.refreshing = false
            publish(session, board, state)
        }
    }

    private fun saveDefault(session: Session, board: DailyQuestBoard, state: DailyQuestProgress) {
        val selection = TrackedQuest(board.day, state.quest.id)
        session.busy = true
        repository.save(session.player.uniqueId, selection).whenCompleteSync(tasks) { _, failure ->
            session.busy = false
            session.refreshing = false
            if (!current(session) || session.selection != null) return@whenCompleteSync
            if (failure != null) {
                session.prewarm = true
                plugin.logger.warning("Could not save default quest tracking: ${failure.javaClass.simpleName}")
                return@whenCompleteSync
            }
            session.selection = selection
            publish(session, board, state)
        }
    }

    private fun publish(session: Session, board: DailyQuestBoard, state: DailyQuestProgress?) {
        val playerId = session.player.uniqueId
        if (storyTracked(playerId)) { clearHud(session); return }
        if (session.mode == QuestDisplayMode.SCOREBOARD) {
            hud[playerId] = QuestHudSnapshot.render(board, session.selection?.questId, session.player, locale())
        }
        else hud.remove(playerId)
        publishBossBar(session, state)
        if (state == null) {
            session.lastView = null
            session.lastSentAt = null
            return
        }
        val view = QuestTrackingView.of(state)
        val changedStep = session.lastView?.let { it.stepIndex != view.stepIndex } == true
        if (session.mode == QuestDisplayMode.OFF || (session.mode == QuestDisplayMode.SCOREBOARD && !changedStep)) {
            session.lastView = view
            return
        }
        val now = clock.millis()
        if (view == session.lastView || session.lastSentAt?.let { now - it < catalog().trackingIntervalSeconds * 1000L } == true) return
        val text = locale()
        val values = mutableMapOf("quest-name" to text.render("daily.${view.textId}.name", session.player),
            "value" to text.text(view.value), "target" to text.text(view.target))
        view.stepTextId?.let { values["step-name"] = text.render("daily.$it.name", session.player) }
        session.player.sendActionBar(text.render("daily.tracking.${if (view.stepTextId != null) "step" else "counter"}", session.player, values))
        session.lastView = view
        session.lastSentAt = now
    }

    private fun publishBossBar(session: Session, state: DailyQuestProgress?) {
        if (state == null || session.mode != QuestDisplayMode.SCOREBOARD || session.player.isDead) {
            clearBar(session)
            return
        }
        val inSurvivalOverworld = serverId == "survival" && session.player.world.name in SURVIVAL_OVERWORLDS
        val view = QuestTrackingView.of(state) { inSurvivalOverworld || !DailyQuestHints.requiresSurvivalOverworld(it) }
        if (view == null) {
            clearBar(session)
            return
        }
        val title = questBossBarTitle(state, view, session.player, locale())
        val progress = (view.value.toDouble() / view.target.coerceAtLeast(1)).coerceIn(0.0, 1.0).toFloat()
        val bar = session.bossBar ?: BossBar.bossBar(title, progress, BossBar.Color.PURPLE, BossBar.Overlay.PROGRESS)
            .also { session.bossBar = it; session.player.showBossBar(it) }
        bar.name(title).progress(progress)
    }

    private fun unavailable(player: Player): CompletableFuture<Unit> {
        player.sendMessage(locale().chat("daily.tracking.unavailable", player))
        return CompletableFuture.completedFuture(Unit)
    }

    private fun current(session: Session): Boolean = session.player.isOnline && sessions[session.player.uniqueId] === session

    private fun clearHud(session: Session) {
        hud.remove(session.player.uniqueId)
        clearBar(session)
    }

    private fun clearBar(session: Session) {
        session.bossBar?.let(session.player::hideBossBar)
        session.bossBar = null
    }

    private class Session(val player: Player) {
        var bossBar: BossBar? = null
        var storyOverride = false
        var mode = QuestDisplayMode.SCOREBOARD
        var loaded = false
        var busy = false
        var refreshing = false
        var selection: TrackedQuest? = null
        var autoSelect = false
        var prewarm = false
        var manualUnpinDay: java.time.LocalDate? = null
        var board: DailyQuestBoard? = null
        var boardDay: java.time.LocalDate? = null
        var lastView: QuestTrackingView? = null
        var lastSentAt: Long? = null
    }

    private companion object {
        val SURVIVAL_OVERWORLDS = setOf("survival", "vanilla")
    }
}
