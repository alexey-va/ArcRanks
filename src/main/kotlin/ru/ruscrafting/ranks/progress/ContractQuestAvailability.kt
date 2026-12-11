package ru.ruscrafting.ranks.progress

import org.bukkit.plugin.Plugin
import ru.arc.contracts.api.ArcContractsService
import ru.arc.contracts.api.ArcContractsService.ContractMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** Reads the ArcContracts board, including the leader's catalog on observe replicas. */
class ContractQuestAvailability(private val plugin: Plugin) {
    fun available(): Set<String> {
        if (!plugin.isEnabled) return emptySet()

        return runCatching {
            val service = plugin.server.servicesManager.load(ArcContractsService::class.java)
                ?: return@runCatching emptySet()
            if (!service.isAvailable) return@runCatching emptySet()
            val board = service.boardSnapshot()
            if (!board.enabled || board.mode == ContractMode.DISABLED) return@runCatching emptySet()
            if (board.leader && !board.submissionsEnabled) return@runCatching emptySet()

            val now = Instant.now()
            val utcDayEnd = LocalDate.ofInstant(now, ZoneOffset.UTC).plusDays(1)
                .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            buildSet {
                for (view in board.contracts) {
                    require(CONTRACT_ID.matches(view.id))
                    if (view.status != "open" || view.windowStartsAt > now.toEpochMilli() ||
                        view.windowEndsAt < utcDayEnd) continue
                    if (view.minSubmissionQuantity <= 0 || view.remainingQuantity < view.minSubmissionQuantity) continue
                    val payout = view.minimumSubmissionPayoutMinor
                    if (view.payoutMinorPerUnit <= 0L || payout <= 0L || payout > board.remainingWeeklyBudgetMinor) continue
                    if (view.budgetMinor <= 0L || view.spentMinor < 0L || view.reservedMinor < 0L) continue
                    val unspent = view.budgetMinor - view.spentMinor
                    if (unspent < view.reservedMinor || unspent - view.reservedMinor < payout) continue
                    add("contract.open:${view.id}")
                }
            }
        }.getOrElse { emptySet() }
    }

    private companion object {
        val CONTRACT_ID = Regex("[a-z0-9][a-z0-9_-]{2,47}")
    }
}
