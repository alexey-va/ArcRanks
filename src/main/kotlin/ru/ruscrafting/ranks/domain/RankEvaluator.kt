package ru.ruscrafting.ranks.domain

data class EarlyGoalProgress(
    val metric: ProgressMetric,
    val current: Long,
    val required: Long,
) {
    val completed: Boolean
        get() = current >= required
}

enum class RankEligibility {
    READY,
    CORE_INCOMPLETE,
    TOP_RANK,
}

sealed interface NextStep {
    data class ActiveMinutes(val remaining: Long) : NextStep

    data class EarlyGoal(val metric: ProgressMetric, val remaining: Long) : NextStep
}

data class RankEvaluation(
    val currentRank: RankDefinition,
    val nextRank: RankDefinition?,
    val eligibility: RankEligibility,
    val activeMinutesCurrent: Long,
    val activeMinutesRequired: Long,
    val earlyGoals: List<EarlyGoalProgress>,
    val recommendation: NextStep?,
)

class RankEvaluator(private val catalog: RankCatalog) {
    fun evaluate(currentRankId: RankId, progress: ProgressSnapshot): RankEvaluation {
        val current = catalog.require(currentRankId)
        val next = catalog.next(currentRankId)
        val activeCurrent = progress.value(ProgressMetric.ACTIVE_MINUTES)
        val earlyGoals = next?.earlyGoals.orEmpty().map { (metric, required) ->
            EarlyGoalProgress(metric, progress.value(metric), required)
        }
        val eligibility = when {
            next == null -> RankEligibility.TOP_RANK
            activeCurrent >= next.activeMinutesRequired -> RankEligibility.READY
            activeCurrent >= next.earlyMinutes && earlyGoals.any(EarlyGoalProgress::completed) -> RankEligibility.READY
            else -> RankEligibility.CORE_INCOMPLETE
        }
        val recommendation = when {
            next == null || eligibility != RankEligibility.CORE_INCOMPLETE -> null
            activeCurrent < next.earlyMinutes -> NextStep.ActiveMinutes(next.earlyMinutes - activeCurrent)
            else -> {
                val goal = earlyGoals.minWith(
                    compareBy<EarlyGoalProgress> { (it.required - it.current).toDouble() / it.required }
                        .thenBy { it.metric.ordinal },
                )
                NextStep.EarlyGoal(goal.metric, goal.required - goal.current)
            }
        }
        return RankEvaluation(
            currentRank = current,
            nextRank = next,
            eligibility = eligibility,
            activeMinutesCurrent = activeCurrent,
            activeMinutesRequired = next?.activeMinutesRequired ?: current.activeMinutesRequired,
            earlyGoals = earlyGoals,
            recommendation = recommendation,
        )
    }
}
