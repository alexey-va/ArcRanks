package ru.ruscrafting.ranks.dialog

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogButton

/** One native action per quest. Its full description and all rewards stay in the original tooltip. */
internal object QuestCompactCard {
    private const val LEFT = 6
    private const val WITH_ICON = 25
    private const val RIGHT = RankAtlas.HALF - 4 - LEFT
    private const val GAP = 4
    private val plain = PlainTextComponentSerializer.plainText()

    /** The caller supplies the localized name with its state and rarity markers. */
    fun render(
        button: PaperDialogButton,
        icon: RankAtlas.Icon,
        progress: Component,
        state: RankAtlas.State = RankAtlas.State.NORMAL,
    ): PaperDialogButton {
        fun native(name: Component) = button.copy(
            width = RankAtlas.HALF,
            label = Component.empty().decoration(TextDecoration.ITALIC, false)
                .append(name).append(Component.space()).append(progress),
        )
        val countWidth = DialogTextLayout.naturalWidth(progress) ?: return native(button.label)
        val countX = RIGHT - countWidth
        val room = countX - LEFT - GAP
        if (room < 24) return native(button.label)
        val fullWidth = DialogTextLayout.naturalWidth(button.label) ?: return native(button.label)
        val withIcon = WITH_ICON + fullWidth + GAP <= countX
        val (name, nameWidth) = if (fullWidth <= room) button.label to fullWidth
            else shorten(button.label, room) ?: return native(button.label)
        val art = RankAtlas.entryFrame(state, icon.takeIf { withIcon }) {
            at(if (withIcon) WITH_ICON else LEFT, name, nameWidth)
            at(countX, progress, countWidth)
        }
        val row = native(name)
        return row.copy(label = RankAtlas.picture(row.label, art))
    }

    /** Custom long names keep their leading flags and distinguishing suffix, including nested colours. */
    private fun shorten(name: Component, room: Int): Pair<Component, Int>? {
        val text = plain.serialize(name)
        val length = text.codePointCount(0, text.length)
        for (keep in minOf(24, length - 1) downTo 2) {
            val left = text.offsetByCodePoints(0, (keep + 1) / 2)
            val right = text.offsetByCodePoints(text.length, -keep / 2)
            var offset = 0
            fun clip(node: Component): Component {
                if (node !is TextComponent) return node
                val part = node.content()
                val start = (left - offset).coerceIn(0, part.length)
                val end = (right - offset).coerceIn(0, part.length)
                val dots = if (left in offset until offset + part.length) "…" else ""
                offset += part.length
                return node.content(part.take(start) + dots + part.drop(end)).children(node.children().map(::clip))
            }
            val candidate = clip(name)
            val width = DialogTextLayout.naturalWidth(candidate) ?: return null
            if (width <= room) return candidate to width
        }
        return null
    }
}
