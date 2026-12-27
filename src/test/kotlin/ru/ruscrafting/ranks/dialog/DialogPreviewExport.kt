package ru.ruscrafting.ranks.dialog

import com.google.gson.GsonBuilder
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TranslatableComponent
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import ru.arc.paper.menu.PaperDialogScreen
import ru.ruscrafting.ranks.quest.DailyQuestBoard
import ru.ruscrafting.ranks.quest.DailyQuestCatalog
import ru.ruscrafting.ranks.quest.DailyQuestProgress
import ru.ruscrafting.ranks.quest.DailyRewardState
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID

/** Match the client's %s fallback and the pack's %2$s translation without flattening both variants. */
internal fun Component.atlasVariant(illustrated: Boolean = true): Component {
    if (this !is TranslatableComponent || key() != "arc.ui.ranks.atlas") return this
    require(fallback() == "%s" && arguments().size == 2)
    return arguments()[if (illustrated) 1 else 0].value() as Component
}

internal fun PaperDialogScreen.atlasVariant(illustrated: Boolean = true): PaperDialogScreen {
    fun button(value: ru.arc.paper.menu.PaperDialogButton) = value.copy(
        label = value.label.atlasVariant(illustrated), tooltip = value.tooltip.atlasVariant(illustrated),
    )
    return copy(
        title = title.atlasVariant(illustrated),
        body = body.map { it.copy(text = it.text.atlasVariant(illustrated)) },
        buttons = buttons.map(::button),
        exitButton = exitButton?.let(::button),
    )
}

/** Opt-in export of the actual presenter output, including ARC's measured table components. */
internal fun exportDialogPreview(source: PaperDialogScreen, sample: String? = null) {
    val directory = (System.getProperty("arcranks.dialogPreview") ?: System.getenv("ARCRANKS_DIALOG_PREVIEW_OUT")) ?: return
    val screen = source.atlasVariant()
    if (!screen.id.startsWith("ranks.") || screen == source) return
    if (sample == null && (screen.id == "ranks.benefits" || screen.buttons.isEmpty())) return
    val output = Path.of(directory)
    writeDialogPreview(screen, sample, output)
    writeDialogPreview(source.atlasVariant(false), sample, output, prefix = "plain-")
    // Keep both arguments in the native sample so an offline client can select using its own pack.
    if (sample != null) writeDialogPreview(source, sample, output.resolve("native"))
}

private fun writeDialogPreview(screen: PaperDialogScreen, sample: String?, output: Path, prefix: String = "") {
    val plain = PlainTextComponentSerializer.plainText()
    val mm = LegacyComponentSerializer.builder().character('&').hexColors().build()
    val content = mutableMapOf("title" to mm.serialize(screen.title))
    val body = screen.body.mapIndexed { index, item ->
        val key = "body-$index"
        content[key] = mm.serialize(item.text)
        mapOf("id" to key, "text-key" to key, "width" to item.width)
    }
    fun button(item: ru.arc.paper.menu.PaperDialogButton): Map<String, Any> {
        val key = item.id.value
        content[key] = mm.serialize(item.label)
        content["$key-tooltip"] = mm.serialize(item.tooltip)
        return mapOf("id" to key, "text-key" to key, "tooltip-key" to "$key-tooltip", "width" to item.width)
    }
    val dialog = mapOf(
        "id" to screen.id, "source" to screen.id, "format" to "reference-multi-action",
        "name-key" to "title", "external-title-key" to "title", "columns" to screen.columns,
        "body" to body, "buttons" to screen.buttons.map(::button),
        "exit-button" to screen.exitButton?.let(::button), "viewport" to listOf(854, 480),
        "variants" to listOf(mapOf("id" to "example")),
    )
    Files.createDirectories(output)
    val gson = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
    val suffix = if (screen.id == "ranks.benefits.detail" || screen.id == "ranks.perks.category")
        "." + plain.serialize(screen.title).replace(Regex("[^\\p{L}0-9]+"), "_").trim('_') + "." + (screen.buttons.firstOrNull { plain.serialize(it.label).contains("✔") }?.id?.value ?: "main") else ""
    Files.writeString(output.resolve("$prefix${sample ?: (screen.id + suffix)}.json"), gson.toJson(mapOf("content" to content, "dialog" to dialog,
        "title-component" to com.google.gson.JsonParser.parseString(GsonComponentSerializer.gson().serialize(screen.title)),
        "external-title-component" to com.google.gson.JsonParser.parseString(GsonComponentSerializer.gson().serialize(screen.externalTitle)),
        "button-components" to (screen.buttons + listOfNotNull(screen.exitButton)).map { mapOf(
            "id" to it.id.value, "width" to it.width,
            "label" to com.google.gson.JsonParser.parseString(GsonComponentSerializer.gson().serialize(it.label)),
            "tooltip" to com.google.gson.JsonParser.parseString(GsonComponentSerializer.gson().serialize(it.tooltip)),
        ) }, "components" to screen.body.map { mapOf("width" to it.width, "text" to com.google.gson.JsonParser.parseString(GsonComponentSerializer.gson().serialize(it.text))) })))
}

internal fun previewLocale(): ru.ruscrafting.ranks.text.RankLocale? =
    (System.getProperty("arcranks.dialogPreview") ?: System.getenv("ARCRANKS_DIALOG_PREVIEW_OUT"))?.let {
        ru.ruscrafting.ranks.text.RankLocale.fresh(
            Path.of(System.getProperty("arcranks.projectDir"), "src/main/resources"), { "ru" }, { false },
        )
    }

internal val dialogQuestCatalog by lazy {
    DailyQuestCatalog.load(
        ru.arc.config.Config(Path.of("src/main/resources"), "daily-quests.yml"),
        setOf("settler", "peasant", "citizen", "artisan", "knight", "baron", "count", "prince", "caesar"),
    )
}

internal fun previewQuests(): List<ru.ruscrafting.ranks.quest.DailyQuest>? =
    (System.getProperty("arcranks.dialogPreview") ?: System.getenv("ARCRANKS_DIALOG_PREVIEW_OUT"))?.let { dialogQuestCatalog.pool }

/** Real assignment and payouts, synthetic progress. Never read a player profile for screenshots. */
internal fun sampleQuestBoard(rank: String): DailyQuestBoard {
    val day = LocalDate.of(2026, 12, 27)
    val player = UUID(0, 1234)
    val quests = dialogQuestCatalog.select(player, day, rank) + dialogQuestCatalog.selectWeekly(player, day, rank)
    val completed = quests.drop(1).first { it.plan == null }
    val progress = quests.map { quest ->
        val plan = quest.plan
        when {
            quest == completed -> DailyQuestProgress(quest, quest.target, DailyRewardState.GRANTED)
            plan == null -> DailyQuestProgress(quest, quest.target / 3)
            else -> {
                val steps = plan.steps.mapIndexed { index, step -> if (index == 0) step.target / 2 else 0L }
                DailyQuestProgress(quest, plan.progress(steps), stepValues = steps)
            }
        }
    }
    return DailyQuestBoard(day, progress, replacementsLeft = dialogQuestCatalog.replacementsPerDay)
}
