package ru.ruscrafting.ranks.perk

import ru.ruscrafting.ranks.domain.MasteryEvaluator
import ru.ruscrafting.ranks.domain.MasteryLevel
import ru.ruscrafting.ranks.domain.MasteryThresholds
import ru.ruscrafting.ranks.domain.ProgressMetric
import ru.ruscrafting.ranks.domain.ProgressSnapshot
import ru.ruscrafting.ranks.domain.SpecializationPath
import java.sql.Connection

private const val PLAYER_PAGE_SIZE = 256

private class LegacyPlayer {
    val progress = mutableMapOf<ProgressMetric, Long>()
    val savedLevels = mutableMapOf<SpecializationPath, MasteryLevel>()
}

/** The marker and every player's earned levels commit together before gameplay starts on the first upgraded server. */
internal fun captureLegacyPerkLevels(
    connection: Connection,
    thresholds: Map<SpecializationPath, MasteryThresholds>,
    catalog: PerkCatalog,
) {
    // Every page must see the same pre-cutover counters even if a peer is still writing them.
    connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
    val claimed = connection.createStatement().use {
        it.executeUpdate("INSERT IGNORE INTO arc_ranks_legacy_perk_capture (id) VALUES (1)") == 1
    }
    if (!claimed) return

    val byId = catalog.perks.associateBy { it.id.value }
    val metrics = ProgressMetric.entries.associateBy { it.name }
    var after = ""
    connection.prepareStatement("""
        WITH players AS (
            (SELECT DISTINCT player_uuid FROM arc_ranks_progress WHERE player_uuid > ? ORDER BY player_uuid LIMIT $PLAYER_PAGE_SIZE)
            UNION (SELECT player_uuid FROM arc_ranks_profile WHERE player_uuid > ? ORDER BY player_uuid LIMIT $PLAYER_PAGE_SIZE)
            UNION (SELECT player_uuid FROM arc_ranks_perk_owner WHERE player_uuid > ? ORDER BY player_uuid LIMIT $PLAYER_PAGE_SIZE)
            ORDER BY player_uuid LIMIT $PLAYER_PAGE_SIZE
        )
        SELECT p.player_uuid, v.metric, v.value, NULL AS perk_id FROM players p LEFT JOIN arc_ranks_progress v USING (player_uuid)
        UNION ALL SELECT p.player_uuid, NULL, 0, s.perk_id FROM players p JOIN arc_ranks_perk_selection s USING (player_uuid)
        UNION ALL SELECT p.player_uuid, NULL, 0, s.perk_id FROM players p JOIN arc_ranks_perk_preset s USING (player_uuid)
        ORDER BY player_uuid
    """.trimIndent()).use { read ->
        connection.prepareStatement(
            "INSERT INTO arc_ranks_legacy_perk_level (player_uuid, path, mastery) VALUES (?, ?, ?)",
        ).use { write ->
            do {
                for (i in 1..3) read.setString(i, after)
                val players = mutableMapOf<String, LegacyPlayer>()
                read.executeQuery().use { rows ->
                    while (rows.next()) {
                        val player = players.getOrPut(rows.getString("player_uuid"), ::LegacyPlayer)
                        metrics[rows.getString("metric")]?.let { player.progress[it] = rows.getLong("value").coerceAtLeast(0) }
                        byId[rows.getString("perk_id")]?.let { perk ->
                            player.savedLevels.merge(perk.path, perk.requiredMastery, ::maxOf)
                        }
                    }
                }
                for ((playerId, player) in players) {
                    val progress = ProgressSnapshot(player.progress)
                    for (path in SpecializationPath.entries) {
                        val earned = MasteryEvaluator.level(progress, path, thresholds.getValue(path))
                        val level = maxOf(earned, player.savedLevels[path] ?: MasteryLevel.NONE)
                        if (level == MasteryLevel.NONE) continue
                        write.setString(1, playerId)
                        write.setString(2, path.name)
                        write.setInt(3, level.ordinal)
                        write.addBatch()
                    }
                }
                write.executeBatch()
                after = players.keys.lastOrNull() ?: break
            } while (players.size == PLAYER_PAGE_SIZE)
        }
    }
}
