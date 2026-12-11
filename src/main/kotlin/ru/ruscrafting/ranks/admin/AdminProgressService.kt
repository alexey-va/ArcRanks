package ru.ruscrafting.ranks.admin

import ru.ruscrafting.ranks.api.RankProgressApi
import ru.ruscrafting.ranks.domain.EarlyGoalProgress
import ru.ruscrafting.ranks.domain.ProgressMetric
import ru.ruscrafting.ranks.domain.RankEvaluation
import ru.ruscrafting.ranks.storage.ExternalProgressResult
import java.util.UUID
import java.util.concurrent.CompletableFuture

sealed interface AdminProgressAdvanceResult {
    data class Applied(val metric: ProgressMetric, val amount: Long) : AdminProgressAdvanceResult
    data object Duplicate : AdminProgressAdvanceResult
    data object Ready : AdminProgressAdvanceResult
    data object TopRank : AdminProgressAdvanceResult
}

class AdminProgressService(
    private val progress: RankProgressApi,
    private val eventId: () -> String = { "admin-menu:${UUID.randomUUID()}" },
) {
    fun advance(playerId: UUID, evaluation: RankEvaluation): CompletableFuture<AdminProgressAdvanceResult> {
        val next = evaluation.nextRank ?: return CompletableFuture.completedFuture(AdminProgressAdvanceResult.TopRank)
        val targetMinutes = if (evaluation.earlyGoals.any(EarlyGoalProgress::completed)) {
            next.earlyMinutes
        } else {
            next.activeMinutesRequired
        }
        val amount = targetMinutes - evaluation.activeMinutesCurrent
        if (amount <= 0) return CompletableFuture.completedFuture(AdminProgressAdvanceResult.Ready)

        val metric = ProgressMetric.ACTIVE_MINUTES
        return progress.record("admin-gui", eventId(), playerId, metric, amount).thenApply { result ->
            if (result == ExternalProgressResult.APPLIED) {
                AdminProgressAdvanceResult.Applied(metric, amount)
            } else {
                AdminProgressAdvanceResult.Duplicate
            }
        }
    }
}
