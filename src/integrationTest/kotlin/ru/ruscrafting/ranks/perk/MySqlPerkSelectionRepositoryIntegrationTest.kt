package ru.ruscrafting.ranks.perk

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import ru.arc.config.Config
import ru.arc.sql.SqlConnectionConfig
import ru.arc.sql.SqlRuntime
import ru.arc.sql.SqlSslMode
import ru.arc.testing.containers.MySqlTestService
import ru.arc.testing.containers.MySqlTestSettings
import ru.ruscrafting.ranks.domain.MasteryLevel
import ru.ruscrafting.ranks.domain.MasteryThresholds
import ru.ruscrafting.ranks.domain.ProgressMetric
import ru.ruscrafting.ranks.domain.SpecializationPath
import ru.ruscrafting.ranks.storage.MySqlProgressRepository
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

class MySqlPerkSelectionRepositoryIntegrationTest : StringSpec({
    "cutover freezes all earned perks, active slots and presets across servers even for offline players" {
        MySqlTestService.start(MySqlTestSettings(database = "arc_ranks_legacy_perk_test")).use { mysql ->
            val endpoint = mysql.endpoint
            SqlRuntime.create(
                SqlConnectionConfig(endpoint.host, endpoint.port, endpoint.database, endpoint.username, endpoint.password,
                    sslMode = SqlSslMode.DISABLED, minimumIdle = 0, maximumPoolSize = 3),
                "arc-ranks-legacy-perk-test",
            ).use { runtime ->
                val perks = MySqlPerkSelectionRepository(runtime)
                val progress = MySqlProgressRepository(runtime)
                progress.initialize().join()
                val catalog = PerkCatalogLoader(Config(Files.createTempDirectory("legacy-perk-catalog"), "perks.yml")).load()
                val thresholds = SpecializationPath.entries.associateWith {
                    MasteryThresholds(1, 2, 3, listOf(4, 5, 6), listOf(0, 0, 0, 40, 50, 60))
                }
                val player = UUID(0, 257)
                val late = UUID(0, 258)
                fun addValues(values: List<Triple<UUID, ProgressMetric, Long>>) {
                    runtime.executor.write { connection ->
                        connection.prepareStatement("INSERT INTO arc_ranks_progress (player_uuid, metric, value) VALUES (?, ?, ?)").use {
                            for ((id, metric, value) in values) {
                                it.setString(1, id.toString())
                                it.setString(2, metric.name)
                                it.setLong(3, value)
                                it.addBatch()
                            }
                            it.executeBatch()
                        }
                    }.join()
                }
                // Force a second capture page and preserve a tier never equipped or saved.
                addValues((1L..257L).map { Triple(UUID(0, it), ProgressMetric.CROPS_HARVESTED, 6L) } + listOf(
                    Triple(player, ProgressMetric.WEALTH_PEAK, 6L), Triple(player, ProgressMetric.ACTIVE_MINUTES, 40L),
                ))
                val presetOnly = catalog.forPath(SpecializationPath.BUILDING).single { it.requiredMastery == MasteryLevel.V }
                val active = catalog.forPath(SpecializationPath.COMMUNITY).single { it.requiredMastery == MasteryLevel.II }
                perks.assign(player, 2, presetOnly.id).join()
                val savedPreset = perks.savePreset(player, PerkPreset.BUILD).join()
                perks.assign(player, 2, active.id).join()

                // Failure after claiming the cutover rolls back the claim along with the levels.
                shouldThrow<CompletionException> { perks.captureLegacyAccess(emptyMap(), catalog).join() }
                CompletableFuture.allOf(
                    perks.captureLegacyAccess(thresholds, catalog),
                    MySqlPerkSelectionRepository(runtime).captureLegacyAccess(thresholds, catalog),
                ).join()
                val frozen = mapOf(
                    SpecializationPath.FARMING to MasteryLevel.IV, SpecializationPath.TRADE to MasteryLevel.III,
                    SpecializationPath.BUILDING to MasteryLevel.V, SpecializationPath.COMMUNITY to MasteryLevel.II,
                )
                progress.load(player).join().legacyPerkLevels shouldBe frozen
                progress.load(UUID(0, 1)).join().legacyPerkLevels shouldBe mapOf(SpecializationPath.FARMING to MasteryLevel.III)
                perks.load(player).join().slots shouldBe mapOf(2 to active.id)
                perks.loadPresets(player).join()[PerkPreset.BUILD] shouldBe savedPreset

                addValues(listOf(Triple(player, ProgressMetric.TRADE_ACTIONS, 6L), Triple(late, ProgressMetric.CROPS_HARVESTED, 6L)))
                val changed = SpecializationPath.entries.associateWith { MasteryThresholds(0, 1, 2) }
                perks.captureLegacyAccess(changed, catalog).join()
                progress.load(player).join().legacyPerkLevels shouldBe frozen
                progress.load(late).join().legacyPerkLevels shouldBe emptyMap()
                val access = progress.load(player).join().availablePerkLevels(1)
                PerkSelectionService(catalog, perks).applyPreset(player, PerkPreset.BUILD, access).join() shouldBe
                    PerkPresetApplyResult.Applied(savedPreset)
            }
        }
    }

    "two concurrent slots remain bounded and removal preserves the other perk" {
        MySqlTestService.start(MySqlTestSettings(database = "arc_ranks_perks_test")).use { mysql ->
            val endpoint = mysql.endpoint
            SqlRuntime.create(
                SqlConnectionConfig(
                    endpoint.host, endpoint.port, endpoint.database, endpoint.username, endpoint.password,
                    sslMode = SqlSslMode.DISABLED, minimumIdle = 0, maximumPoolSize = 3,
                ),
                "arc-ranks-perks-test",
            ).use { runtime ->
                val repository = MySqlPerkSelectionRepository(runtime)
                repository.initialize().join()
                val player = UUID.randomUUID()
                val attempts = listOf(
                    repository.equip(player, PerkId("farming_momentum")),
                    repository.equip(player, PerkId("industry_momentum")),
                    repository.equip(player, PerkId("building_momentum")),
                )
                CompletableFuture.allOf(*attempts.toTypedArray()).join()

                val selected = repository.load(player).join()
                selected.active.size shouldBe PerkSelection.MAX_SLOTS
                val retained = selected.active.last()
                repository.remove(player, selected.active.first()).join().removed shouldBe true
                repository.load(player).join().active shouldBe listOf(retained)

                val saved = repository.savePreset(player, PerkPreset.MINE).join()
                saved.slots shouldBe mapOf(2 to retained)
                repository.loadPresets(player).join().getValue(PerkPreset.MINE) shouldBe saved

                repository.assign(player, 1, PerkId("community_momentum")).join()
                val beforeRejectedApply = repository.load(player).join()
                val rejected = repository.applyPreset(player, PerkPreset.MINE, emptySet()).join()
                    .shouldBeInstanceOf<PerkPresetApplyResult.Unavailable>()
                rejected.perkIds shouldBe setOf(retained)
                repository.load(player).join() shouldBe beforeRejectedApply

                repository.applyPreset(player, PerkPreset.MINE, setOf(retained)).join() shouldBe
                    PerkPresetApplyResult.Applied(saved)
                repository.load(player).join().slots shouldBe mapOf(2 to retained)
            }
        }
    }
})
