package ru.ruscrafting.ranks.domain

enum class MasteryLevel(val requiredRankOrder: Int) {
    NONE(1),
    I(2),
    II(3),
    III(4),
    IV(5),
    V(7),
    VI(9),
    ;

    companion object {
        fun forRank(order: Int): MasteryLevel = entries.lastOrNull { it.requiredRankOrder <= order } ?: NONE
    }
}

data class MasteryThresholds(
    val levelOne: Long,
    val levelTwo: Long,
    val levelThree: Long,
    val advancedLevels: List<Long> = emptyList(),
    val activeMinutes: List<Long> = List(3 + advancedLevels.size) { 0L },
) {
    val values: List<Long> = listOf(levelOne, levelTwo, levelThree) + advancedLevels

    init {
        require(values.size == 3 || values.size == 6) { "Mastery must define three or six levels" }
        require(values.all { it >= 0 } && values.zipWithNext().all { (a, b) -> a < b }) {
            "Mastery thresholds must be nonnegative and strictly increasing"
        }
        require(activeMinutes.size == values.size && activeMinutes.all { it >= 0 } &&
            activeMinutes.zipWithNext().all { (a, b) -> a <= b }) { "Invalid mastery active-time requirements" }
        require(activeMinutes.take(3).all { it == 0L }) { "Existing mastery levels must retain their eligibility" }
    }
}

data class PlayerProgressProfile(
    val progress: ProgressSnapshot,
    val selectedFocus: SpecializationPath,
    val legacyPerkLevels: Map<SpecializationPath, MasteryLevel> = emptyMap(),
) {
    fun selectFocus(path: SpecializationPath): PlayerProgressProfile = copy(selectedFocus = path)

    fun availablePerkLevels(rankOrder: Int): Map<SpecializationPath, MasteryLevel> {
        val rankLevel = MasteryLevel.forRank(rankOrder)
        return SpecializationPath.entries.associateWith { path ->
            maxOf(rankLevel, legacyPerkLevels[path] ?: MasteryLevel.NONE)
        }
    }
}

/** Historical progression used only when capturing the perks earned before ranks opened them. */
object MasteryEvaluator {
    fun level(
        progress: ProgressSnapshot,
        path: SpecializationPath,
        thresholds: MasteryThresholds,
    ): MasteryLevel = MasteryLevel.entries[thresholds.values.indices.takeWhile { index ->
        val value = if (path == SpecializationPath.TRADE && index + 1 >= MasteryLevel.IV.ordinal) {
            progress.value(ProgressMetric.TRADE_ACTIONS)
        } else path.progressValue(progress)
        value >= thresholds.values[index] && progress.value(ProgressMetric.ACTIVE_MINUTES) >= thresholds.activeMinutes[index]
    }.size]
}
