package ru.ruscrafting.ranks.dialog

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.format.NamedTextColor.WHITE
import net.kyori.adventure.text.format.ShadowColor
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import ru.arc.paper.menu.DialogDecoration
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.text.TextAlignment
import ru.arc.text.TextLayoutResult
import ru.ruscrafting.ranks.domain.RankId
import ru.ruscrafting.ranks.text.RankLocale

/** The proxy delivers the pack. Only a client with this exact atlas selects the second argument. */
internal object RankAtlas {
    const val HALF = 143
    const val WIDE = 250
    const val QUEST_WIDTH = 290
    private const val EXIT = 92
    private const val BASE = 0xF6000
    private val ranks = Key.key("arc:ranks")
    private val controls = Key.key("arc:fishing")
    private val decoration = DialogDecoration.library()
    private val undecorated = TextDecoration.values().associateWith { TextDecoration.State.FALSE }
    private val gold = TextColor.color(0xffdd8a)
    private val mint = TextColor.color(0x99f1c9)
    private val parchment = TextColor.color(0xf4eee0)

    enum class Icon(val advance: Int) {
        MAP(16), PICK(16), SWORD(17), WHEAT(15), GEARS(16), HOUSE(16), COMPASS(16), POTION(15),
        BOOK(16), SHIELD(15), AUCTION(16), HOURGLASS(15), BOW(17), FIRE(16), SADDLE(16), DUEL(15)
    }

    enum class Control(val half: Int, val wide: Int) {
        BLUE(0xE1D6, 0xE16E), GREEN(0xE1D5, 0xE164), WOOD(0xE1D7, 0xE167)
    }

    fun picture(plain: Component, illustrated: Component): Component =
        Component.translatable("arc.ui.ranks.atlas", "%s", plain, illustrated)

    fun glyph(point: Int, font: Key = ranks) =
        Component.text(String(Character.toChars(point)), WHITE).font(font).decorations(undecorated)
            .shadowColor(ShadowColor.none())

    fun frame(width: Int, draw: DialogDecoration.Row.() -> Unit) =
        decoration.buttonLabel(width, draw).color(WHITE).decoration(TextDecoration.ITALIC, false)

    private fun lines(rows: List<Component>) = Component.join(JoinConfiguration.newlines(), rows)
    private fun plain(value: Component) = PlainTextComponentSerializer.plainText().serialize(value)
    private fun width(value: Component) = DialogTextLayout.naturalWidth(value) ?: Int.MAX_VALUE
    private fun DialogDecoration.Row.center(x: Int, value: Component) {
        val advance = width(value)
        at(x - advance / 2, value, advance)
    }

    fun decorate(
        player: Player, runtime: PaperDialogRuntime, locale: RankLocale, screen: PaperDialogScreen, close: Boolean,
        shortTitle: Component? = null,
    ): PaperDialogScreen {
        fun heading(caption: Component): Component {
            val text = plain(caption)
            return if (text.startsWith("★ ")) caption else Component.text(text, gold)
        }
        val full = heading(screen.title)
        val title = if (width(full) > 175 && shortTitle != null) heading(shortTitle) else full
        val framedTitle = if (width(title) > 175) screen.title else picture(screen.title, frame(258) {
            at(0, glyph(BASE), 255)
            center(127, title)
        })
        val back = runtime.willReturnAfterShow(player, screen, close)
        val caption = if (screen.exitButton?.id?.value == "cancel") locale.render("dialogs.purchase.cancel", player)
            else locale.render(if (back) "dialogs.common.back" else "dialogs.common.close", player)
        val text = Component.text(plain(caption).removePrefix("‹ "), WHITE)
        val label = if (width(text) > 59) caption else picture(caption, frame(EXIT) {
            at(-1, glyph(if (back) 0xE16A else 0xE169, controls), EXIT - 1)
            center(49, text)
        })
        // Keep the registered action and its history policy. Core owns the actual dismissal.
        val footer = screen.exitButton ?: PaperDialogButton(
            PaperDialogActionId.of("arc_history_exit_0"), caption, closeDialogBeforeAction = close, onClick = {},
        )
        return screen.copy(
            title = framedTitle, externalTitle = screen.title,
            exitButton = footer.copy(label = label, width = EXIT, tooltip = caption),
        )
    }

    fun header(
        left: Pair<Component, Component>,
        right: Pair<Component, Component>,
        rank: RankId? = null,
    ): PaperDialogBody {
        val fallback = lines(listOf(left, right).map { (key, value) -> key.append(Component.space()).append(value) })
        val labels = listOf(left.first, right.first).map { Component.text(plain(it), gold) }
        val values = listOf(left.second.colorIfAbsent(parchment), right.second.colorIfAbsent(mint))
        if ((labels + values).any { width(it) > 110 }) return panel(wide = true) {
            fact(left)
            fact(right)
        }
        val emblem = RankEmblems[rank]
        val rows = listOf(labels, values).mapIndexed { row, cells ->
            // The final bitmap advances to x=289 before the negative spacer moves back over it.
            frame(293) {
                if (row == 0) {
                    at(0, glyph(BASE + 1), 145)
                    at(144, glyph(BASE + 2), 145)
                    if (emblem != null) at(129, glyph(BASE + 0x20 + emblem.index), emblem.crestAdvance)
                    else at(129, glyph(BASE + if (rank == null) 15 else 16), 30)
                }
                center(61, cells[0])
                center(227, cells[1])
            }
        }
        return PaperDialogBody(picture(fallback, lines(rows)), 300)
    }

    /** Each nine-pixel native line owns one slice. Unmeasured text keeps the entire plain panel. */
    class Panel(wide: Boolean) {
        private val canvas = if (wide) 288 else 248
        private val inside = canvas - 20
        private val fallback = mutableListOf<Component>()
        private val rows = mutableListOf<DialogDecoration.Row.() -> Unit>()
        private var measurable = true

        fun fits(left: Component, right: Component) = fits(width(left), width(right))
        private fun fits(a: Int, b: Int) = a <= inside && b <= inside && a + b <= inside - 8

        fun fact(pair: Pair<Component, Component>) {
            val (key, value) = pair
            val row = key.append(Component.space()).append(value)
            val a = width(key)
            val b = width(value)
            if (!fits(a, b)) return line(row)
            fallback += row
            rows += {
                at(10, key.colorIfAbsent(parchment), a)
                at(canvas - 10 - b, value.colorIfAbsent(mint), b)
            }
        }

        /** Compare three short quantities without making the last goal scroll off a 240px screen. */
        fun metrics(facts: List<Pair<Component, Component>>) {
            if (facts.size < 3) facts.forEach(::fact)
            else table(facts.map { it.first }, listOf(facts.map { it.second }))
        }

        /** Each column is measured across the heading and every row, including completed check marks. */
        fun table(headings: List<Component>, values: List<List<Component>>) {
            val cells = listOf(headings) + values
            val widths = headings.indices.map { index -> cells.maxOf { width(it[index]) } }
            if (widths.any { it > inside } || widths.sum() + (widths.size - 1) * 8 > inside) {
                values.forEach { row -> headings.zip(row).forEach(::fact) }
                return
            }
            val space = inside - widths.sum()
            val centers = widths.mapIndexed { i, w -> 10 + widths.take(i).sum() + w / 2 + space * (2 * i + 1) / (2 * widths.size) }
            cells.forEachIndexed { index, row ->
                val color = if (index == 0) parchment else mint
                rows += { row.forEachIndexed { i, cell -> center(centers[i], cell.colorIfAbsent(color)) } }
            }
            for (row in values) {
                fallback += Component.join(JoinConfiguration.separator(Component.text("   ")),
                    headings.zip(row) { key, value -> key.append(Component.space()).append(value) })
            }
        }

        fun line(value: Component, alignment: TextAlignment = TextAlignment.CENTER) {
            fallback += value
            val wrapped = DialogTextLayout.layout(value, alignment, inside + 8) as? TextLayoutResult.Aligned
            if (wrapped == null) {
                measurable = false
                return
            }
            var part = Component.text()
            fun finish() {
                val caption = part.build().colorIfAbsent(parchment)
                rows += { at(10, caption, inside) }
                part = Component.text()
            }
            wrapped.component.children().forEach { if (it == Component.newline()) finish() else part.append(it) }
            finish()
        }

        internal fun build(): PaperDialogBody {
            val text = lines(fallback)
            if (!measurable || rows.isEmpty()) return PaperDialogBody(text, canvas + 12)
            val art = rows.mapIndexed { index, draw ->
                val slice = when {
                    rows.size == 1 -> 3
                    index == 0 -> 0
                    index == rows.lastIndex -> 2
                    else -> 1
                }
                frame(canvas + 5) {
                    if (canvas == 288) {
                        val point = BASE + 0x50 + 2 * slice
                        at(0, glyph(point), 145)
                        at(144, glyph(point + 1), 145)
                    } else at(0, glyph(BASE + 11 + slice), 249)
                    draw()
                }
            }
            return PaperDialogBody(picture(text, lines(art)), canvas + 12)
        }
    }

    fun panel(wide: Boolean = false, draw: Panel.() -> Unit): PaperDialogBody = Panel(wide).apply(draw).build()

    enum class State { NORMAL, SELECTED, COMPLETED, LOCKED }

    /** Give a long objective the icon's space before shortening it. The tooltip keeps the full text. */
    fun entry(
        button: PaperDialogButton,
        state: State,
        icon: Icon = Icon.BOOK,
        rank: RankId? = null,
        caption: Component = button.label,
    ): PaperDialogButton {
        var face = caption
        var advance = width(face)
        val inner = HALF - 4 // Native buttons reserve two pixels on either side.
        if (advance in 135 until inner && plain(face).take(2) in listOf("✔ ", "✘ ", "⚑ ", "★ ")) {
            // Tighten only the status gap, keeping the rare star and the title's own colour.
            face = face.replaceText { it.matchLiteral(" ").once().replacement(DialogTextLayout.spacing.padding(2)) }
            advance = width(face)
        }
        if (advance >= inner) {
            val name = plain(face)
            var end = minOf(name.codePointCount(0, name.length), 24)
            do {
                val clipped = name.substring(0, name.offsetByCodePoints(0, end)).trimEnd() + "…"
                face = Component.text(clipped, caption.color() ?: WHITE)
                advance = width(face)
                end--
            } while (advance > 128 && end > 0)
        }
        if (advance >= inner) return button.copy(width = HALF)
        val emblem = RankEmblems[rank]
        val withIcon = advance <= 108 && (rank == null || emblem != null)
        val art = entryFrame(state, icon.takeIf { withIcon }, emblem) {
            val x = when {
                withIcon -> 25
                advance > 128 -> (inner - advance) / 2
                else -> 6
            }
            at(x, face, advance)
        }
        return button.copy(width = HALF, label = picture(button.label, art))
    }

    fun entryFrame(
        state: State, icon: Icon?, emblem: RankEmblem? = null, draw: DialogDecoration.Row.() -> Unit,
    ): Component = frame(HALF) {
        at(-1, glyph(BASE + (if (icon != null) 3 else 7) + state.ordinal), HALF - 1)
        if (icon != null) {
            if (emblem != null) at(3, glyph(BASE + 0x30 + emblem.index), emblem.buttonAdvance)
            else at(3, glyph(BASE + 0x40 + icon.ordinal), icon.advance)
        }
        draw()
    }

    /** One native button owns the whole quest, including its progress, rewards and hover target. */
    fun questRow(
        button: PaperDialogButton, icon: Icon, progress: Component, payout: Component, fallback: Component,
        items: Int = 0, keys: Int = 0,
    ): PaperDialogButton {
        val label = Component.join(JoinConfiguration.separator(Component.text(" · ", parchment)), button.label, fallback)
        val row = button.copy(width = QUEST_WIDTH, label = label)
        val progressWidth = width(progress)
        val payoutWidth = width(payout)
        if (progressWidth > 270 || payoutWidth > 270) return row
        val rewards = buildList {
            if (payoutWidth > 0) add(payout to payoutWidth)
            fun extra(count: Int, point: Int, advance: Int) {
                if (count <= 0) return
                val amount = Component.text("+$count", gold)
                val badge = amount.append(DialogTextLayout.spacing.padding(1)).append(glyph(BASE + point))
                add(badge to width(amount) + 1 + advance)
            }
            extra(items, 0x60, 12)
            extra(keys, 0x61, 7)
        }
        val rewardX = 279 - rewards.sumOf { it.second } - 4 * (rewards.size - 1).coerceAtLeast(0)
        // Keep a common centre until a large payout needs more room. Give up the icon before the name.
        val progressX = minOf(190 - progressWidth / 2, rewardX - 6 - progressWidth)
        val nameWidth = width(button.label)
        val nameX = if (nameWidth <= progressX - 32) 26 else 6
        val available = progressX - nameX - 6
        if (available < 24) return row
        val name = if (nameWidth <= available) button.label else {
            val dots = Component.text("…", button.label.color() ?: WHITE)
            val wrapped = DialogTextLayout.layout(button.label, TextAlignment.LEFT, available - width(dots) + 8)
                as? TextLayoutResult.Aligned ?: return row
            Component.empty().children(wrapped.component.children().takeWhile { it != Component.newline() }).append(dots)
        }
        val art = frame(row.width) {
            at(-1, glyph(BASE + 0x56), 145)
            at(143, glyph(BASE + 0x57), 145)
            if (nameX == 26) at(5, glyph(BASE + 0x40 + icon.ordinal), icon.advance)
            at(nameX, name, width(name))
            at(progressX, progress, progressWidth)
            var x = rewardX
            rewards.forEach { (reward, advance) ->
                at(x, reward, advance)
                x += advance + 4
            }
        }
        return row.copy(label = picture(label, art))
    }

    /** Two pages use tabs. Above two, both arrows keep a useful wrap-around destination. */
    fun navigation(
        page: Int, pages: Int, caption: (Int) -> Component,
        action: (id: String, to: Int, label: Component) -> PaperDialogButton,
    ): List<PaperDialogButton> {
        if (pages <= 1) return emptyList()
        return listOf(true, false).map { previous ->
            val id = if (previous) "previous" else "next"
            if (pages == 2) {
                val to = if (previous) 0 else 1
                val active = page == to
                val name = Component.text((if (active) "✔ " else "○ ") + plain(caption(to)), if (active) mint else WHITE)
                return@map entry(action(id, to, name), if (active) State.SELECTED else State.NORMAL, Icon.MAP)
            }
            val to = (page + if (previous) -1 else 1).mod(pages)
            val name = caption(to)
            turn(action(id, to, name), previous)
        }
    }

    fun turn(button: PaperDialogButton, previous: Boolean): PaperDialogButton {
        val name = button.label
        val label = if (previous) Component.text("‹ ").append(name) else name.append(Component.text(" ›"))
        if (width(name) > 93) return button.copy(width = HALF, label = label)
        return button.copy(width = HALF, label = picture(label, frame(HALF) {
            at(-1, glyph(if (previous) 0xE1D3 else 0xE1D4, controls), HALF - 1)
            center(if (previous) 76 else 63, name.colorIfAbsent(gold))
        }))
    }

    fun control(
        button: PaperDialogButton,
        tone: Control = Control.BLUE,
        icon: Icon? = null,
        size: Int = WIDE,
        caption: Component = button.label,
    ): PaperDialogButton {
        val name = plain(caption)
        // The destination frame already has its own right-hand chevron.
        val face = if (name.endsWith(" ›")) Component.text(name.removeSuffix(" ›"), WHITE) else caption
        val advance = width(face)
        val shownIcon = icon?.takeIf { advance <= size - 54 }
        val label = if (advance <= size - 34) {
            val image = if (size == HALF) tone.half else tone.wide
            picture(caption, frame(size) {
                at(-1, glyph(image, controls), size - 1)
                if (shownIcon != null) at(if (size == HALF) 6 else 7, glyph(BASE + 0x40 + shownIcon.ordinal), shownIcon.advance)
                center((size - if (shownIcon != null) 4 else 18) / 2, face)
            })
        } else caption
        return button.copy(width = size, label = label)
    }
}
