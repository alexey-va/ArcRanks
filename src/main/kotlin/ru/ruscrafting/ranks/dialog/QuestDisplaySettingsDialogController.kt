package ru.ruscrafting.ranks.dialog

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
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
import ru.arc.text.TextAlignment
import ru.ruscrafting.ranks.quest.QuestDisplayMode
import ru.ruscrafting.ranks.text.RankLocale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Explicit display preferences, entered from the shared settings flow. */
class QuestDisplaySettingsDialogController(
    private val runtime: PaperDialogRuntime,
    private val mode: (UUID) -> QuestDisplayMode,
    private val available: (UUID) -> Boolean,
    private val select: (Player, QuestDisplayMode) -> CompletableFuture<Unit>,
    private val tasks: LifecycleTaskScope,
    private val locale: () -> RankLocale,
    private val closeOnEscape: (Player) -> Boolean = { false },
    private val generation: () -> Long = { 0L },
) : Listener {
    private val serial = AtomicLong()
    private val visits = ConcurrentHashMap<UUID, Visit>()

    fun beginFlowAndOpen(player: Player) {
        runtime.beginFlow(player)
        open(player)
    }

    fun open(player: Player) {
        show(player)
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        visits.remove(event.player.uniqueId)
    }

    private fun show(player: Player, notice: String? = null, saving: Boolean = false): Visit {
        val visit = Visit(serial.incrementAndGet(), generation())
        visits[player.uniqueId] = visit
        val ready = available(player.uniqueId)
        val selected = mode(player.uniqueId)
        val screen = PaperDialogScreen(
            id = "ranks.quest-display",
            title = tr("quest-display.title", player),
            body = listOf(RankAtlas.panel {
                val state = when {
                    saving -> "quest-display.saving"
                    notice != null -> notice
                    !ready -> "quest-display.unavailable"
                    else -> null
                }
                if (state != null) line(tr(state, player))
                if (ready) {
                    line(tr("daily.display.${selected.name.lowercase()}", player))
                    line(tr("quest-display.${selected.name.lowercase()}", player), TextAlignment.LEFT)
                }
                line(tr("quest-display.hint", player), TextAlignment.LEFT)
            }),
            buttons = when {
                saving -> emptyList()
                !ready -> listOf(RankAtlas.control(PaperDialogButton(
                    id = PaperDialogActionId.of("retry"), label = tr("daily-dialog.retry", player), width = RankAtlas.WIDE,
                    onClick = { if (current(player, visit)) open(player) },
                ), RankAtlas.Control.GREEN, RankAtlas.Icon.HOURGLASS))
                else -> QuestDisplayMode.entries.map { choice ->
                    val action = PaperDialogButton(
                        id = PaperDialogActionId.of("mode_${choice.name.lowercase()}"),
                        label = locale().render(if (choice == selected) "quest-display.selected" else "quest-display.choice", player,
                            mapOf("mode" to Component.text(PlainTextComponentSerializer.plainText().serialize(
                                tr("daily.display.${choice.name.lowercase()}", player),
                            )))),
                        tooltip = tr("quest-display.${choice.name.lowercase()}", player),
                        width = RankAtlas.WIDE,
                        onClick = { if (current(player, visit)) choose(player, choice) },
                    )
                    val icon = when (choice) {
                        QuestDisplayMode.SCOREBOARD -> RankAtlas.Icon.BOOK
                        QuestDisplayMode.ACTIONBAR -> RankAtlas.Icon.COMPASS
                        QuestDisplayMode.OFF -> RankAtlas.Icon.GEARS
                    }
                    RankAtlas.control(action, if (choice == selected) RankAtlas.Control.GREEN else RankAtlas.Control.BLUE, icon)
                }
            },
            columns = 1,
        )
        val close = closeOnEscape(player)
        val view = RankAtlas.decorate(player, runtime, locale(), screen, close)
        runtime.openInFlow(player, view, { open(player) }, { visits.remove(player.uniqueId, visit) }, close)
        return visit
    }

    private fun choose(player: Player, choice: QuestDisplayMode) {
        if (!available(player.uniqueId)) {
            show(player, "quest-display.unavailable")
            return
        }
        if (mode(player.uniqueId) == choice) {
            open(player)
            return
        }
        val visit = show(player, saving = true)
        runCatching { select(player, choice) }.getOrElse { CompletableFuture.failedFuture(it) }
            .whenCompleteSync(tasks) { _, failure ->
                if (!current(player, visit)) return@whenCompleteSync
                show(player, if (failure != null) "quest-display.failed" else null)
            }
    }

    private fun current(player: Player, visit: Visit): Boolean =
        player.isOnline && generation() == visit.generation && visits[player.uniqueId] == visit

    private fun tr(key: String, player: Player): Component = locale().render(key, player)

    private data class Visit(val token: Long, val generation: Long)

}
