plugins {
    kotlin("jvm") version "2.3.0"
    id("com.gradleup.shadow") version "9.3.0"
    jacoco
    id("io.github.drownek.plugwright") version "2.0.4"
}

group = "ru.ruscrafting"
version = "0.23.30"
description = "Cross-server rank progression for RusCrafting"

val e2eArcJar = providers.gradleProperty("e2eArcJar")
    .orElse(layout.buildDirectory.file("paper-e2e/ARC.jar").map { it.asFile.absolutePath })
val e2eRedisEconomyJar = providers.gradleProperty("e2eRedisEconomyJar").map { file(it) }
val e2eArcCoreJar = providers.gradleProperty("e2eArcCoreJar")
    .orElse(layout.buildDirectory.file("paper-e2e/ArcCore.jar").map { it.asFile.absolutePath })

val dialogPreviewAdapter = providers.gradleProperty("dialogPreviewArcJar").orNull?.let { arcJar ->
    tasks.register<Sync>("extractDialogPreviewAdapter") {
        from(zipTree(arcJar)) {
            include("ru/arc/gui/DialogTables*", "ru/arc/gui/DialogTextLayout*", "fonts/dialog-font-metrics.json")
        }
        into(layout.buildDirectory.dir("dialog-preview-adapter"))
    }
}

val integrationTestSourceSet = sourceSets.create("integrationTest") {
    kotlin.srcDir("src/integrationTest/kotlin")
    compileClasspath += sourceSets.main.get().output + sourceSets.test.get().output
    runtimeClasspath += sourceSets.main.get().output + sourceSets.test.get().output
}

// Keep ARC's test classes, using Paper's Adventure and the plugin's ArcCore menu dependency.
val arcProvider = "ru.ruscrafting:ARC:1.4.572"
val arcProviderJar = configurations.detachedConfiguration(dependencies.create(arcProvider)).apply {
    isTransitive = false
}
val arcTestClasses = tasks.register<Sync>("extractArcProviderTestClasses") {
    val excludedPackages = listOf("net/kyori/**", "ru/arc/paper/menu/**")
    inputs.property("excludedPackages", excludedPackages)
    from({ zipTree(arcProviderJar.singleFile) })
    exclude(excludedPackages)
    into(layout.buildDirectory.dir("arc-provider-test"))
}

// The Bukkit distribution embeds a second Adventure API. Paper owns it on both classpaths.
val huskSyncJar = configurations.detachedConfiguration(
    dependencies.create("net.william278.husksync:husksync-bukkit:4.1.0+26.3"),
).apply { isTransitive = false }
val huskSyncClasses = tasks.register<Sync>("extractHuskSyncClasses") {
    val apiPackages = listOf("net/william278/husksync/**", "net/kyori/adventure/platform/**")
    inputs.property("apiPackages", apiPackages)
    from({ zipTree(huskSyncJar.singleFile) }) { include(apiPackages) }
    into(layout.buildDirectory.dir("husksync-api"))
}

repositories {
    providers.gradleProperty("onboardingApiRepository").orNull?.let { staging ->
        maven(staging) { content { includeModule("ru.ruscrafting.arc", "arc-onboarding-api") } }
    }
    mavenCentral()
    maven("https://repo.rus-crafting.ru/grocermc/") {
        content {
            includeGroup("ru.ruscrafting.arc")
            includeGroup("ru.ruscrafting.thirdparty")
            includeModule("ru.ruscrafting", "ARC")
        }
    }
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.william278.net/releases/") { content { includeGroup("net.william278.husksync") } }
    maven("https://repo.codemc.io/repository/maven-public/") {
        content { includeGroup("com.github.retrooper") }
    }
    maven("https://jitpack.io")
    maven("https://maven.enginehub.org/repo/") {
        content { includeGroupByRegex("com\\.sk89q(\\..*)?"); includeGroupByRegex("org\\.enginehub(\\..*)?") }
    }
}

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }
kotlin { jvmToolchain(25) }

dependencies {
    implementation(project(":arc-ranks-api"))
    implementation(kotlin("stdlib"))
    implementation("ru.ruscrafting.arc:arc-core:2.7.110")
    implementation("ru.ruscrafting.arc:arc-core-logging:2.7.110")
    implementation("ru.ruscrafting.arc:arc-core-menu:2.7.110")
    implementation("ru.ruscrafting.arc:arc-core-paper:2.7.110")
    implementation("ru.ruscrafting.arc:arc-core-paper-menu:2.7.110")
    implementation("ru.ruscrafting.arc:arc-core-sql:2.7.110")
    implementation("ru.ruscrafting.arc:arc-core-redis:2.7.110")
    compileOnly("ru.ruscrafting.arc:arc-core-paper-api:2.7.110")
    compileOnly("ru.ruscrafting.arc:arc-contracts-api:0.1.1")
    compileOnly("ru.ruscrafting.arc:arc-crate-api:0.1.2")
    compileOnly("ru.ruscrafting.arc:arc-dungeons-api:0.1.1")
    compileOnly("ru.ruscrafting.arc:arc-onboarding-api:0.1.5")
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    compileOnly("com.github.retrooper:packetevents-spigot:2.12.1") { exclude(group = "io.netty") }
    compileOnly("net.luckperms:api:5.5")
    compileOnly(files(huskSyncClasses))
    compileOnly("com.github.MilkBowl:VaultAPI:1.7") { isTransitive = false }
    compileOnly("ru.ruscrafting.thirdparty:placeholderapi:2.12.3")
    compileOnly("com.github.Zrips:CMI-API:9.8.6.4")
    compileOnly("com.github.Zrips:CMILib:1.5.8.1")
    compileOnly("com.github.angeschossen:LandsAPI:7.25.4")
    compileOnly("com.sk89q.worldguard:worldguard-bukkit:7.0.9")
    compileOnly("com.sk89q.worldedit:worldedit-bukkit:7.3.0")
    // Exact private API baseline for the active 10.x EliteMobs runtimes; provided by the server.
    compileOnly("ru.ruscrafting.thirdparty:elitemobs-api:10.1.1")
    compileOnly(arcProvider) { isTransitive = false }

    testImplementation("io.kotest:kotest-runner-junit5:6.0.7")
    testImplementation("io.kotest:kotest-assertions-core:6.0.7")
    testImplementation("io.mockk:mockk:1.14.7")
    testImplementation("org.yaml:snakeyaml:2.5")
    testImplementation("ru.ruscrafting.arc:arc-core-paper-testing:2.7.110")
    testImplementation("ru.ruscrafting.arc:arc-core-paper-api:2.7.110")
    testImplementation("com.github.retrooper:packetevents-spigot:2.12.1") { exclude(group = "io.netty") }
    testImplementation("ru.ruscrafting.arc:arc-contracts-api:0.1.1")
    testImplementation("ru.ruscrafting.arc:arc-crate-api:0.1.2")
    testImplementation("ru.ruscrafting.arc:arc-dungeons-api:0.1.1")
    testImplementation("ru.ruscrafting.arc:arc-onboarding-api:0.1.5")
    testImplementation("net.luckperms:api:5.5")
    testImplementation(files(huskSyncClasses))
    // Paper supplies HuskSync's Redis listener API at runtime.
    testRuntimeOnly("io.lettuce:lettuce-core:6.6.0.RELEASE") { isTransitive = false }
    testImplementation("com.github.MilkBowl:VaultAPI:1.7") { isTransitive = false }
    testImplementation("ru.ruscrafting.thirdparty:placeholderapi:2.12.3")
    testImplementation("com.github.Zrips:CMI-API:9.8.6.4")
    testImplementation("com.github.Zrips:CMILib:1.5.8.1")
    testImplementation(files(arcTestClasses.map { it.destinationDir }))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    "integrationTestImplementation"(sourceSets.test.get().output)
    "integrationTestImplementation"("ru.ruscrafting.arc:arc-core-integration-testing:2.7.110")
    configurations["integrationTestImplementation"].extendsFrom(configurations["testImplementation"])
    configurations["integrationTestRuntimeOnly"].extendsFrom(configurations["testRuntimeOnly"])
}

tasks {
    processResources {
        inputs.property("pluginVersion", project.version.toString())
        filesMatching("plugin.yml") { expand("version" to project.version) }
    }
    test {
        useJUnitPlatform()
        testLogging {
            events("failed")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        }
        systemProperty("arcranks.projectDir", projectDir.absolutePath)
        systemProperty("arcranks.projectVersion", project.version.toString())
        dialogPreviewAdapter?.let { adapter ->
            dependsOn(adapter)
            classpath += files(adapter.map { it.destinationDir })
            systemProperty("arcranks.dialogPreview", layout.buildDirectory.dir("reports/dialog-tables/export").get().asFile.absolutePath)
        }
    }
    register<Test>("integrationTest") {
        description = "Runs disposable MySQL integration tests."
        group = "verification"
        testClassesDirs = integrationTestSourceSet.output.classesDirs
        classpath = integrationTestSourceSet.runtimeClasspath
        useJUnitPlatform()
        shouldRunAfter(test)
    }
    jar { archiveClassifier.set("plain") }
    shadowJar {
        archiveClassifier.set("")
        mergeServiceFiles()
        exclude("org/slf4j/**")
        exclude("ru/arc/paper/api/**")
        exclude("ru/arc/paper/sql/PaperSqlServiceProvider*.class")
        exclude("ru/arc/paper/sql/SharedPaperSqlService*.class")
        exclude("ru/arc/paper/redis/PaperRedisServiceProvider*.class")
        exclude("ru/arc/paper/redis/SharedPaperRedisService*.class")
        exclude("ru/arc/paper/metrics/PaperArcMetricsProvider*.class")
        exclude("ru/arc/paper/packet/PaperVisualPacketRuntime*.class")
        exclude("ru/arc/paper/display/PaperDisplayPassengerServiceProvider*.class")
        exclude("ru/arc/paper/display/SharedDisplayPassengers*.class")
        exclude("ru/arc/paper/scene/PaperSceneObservationServiceProvider*.class")
        exclude("ru/arc/paper/scene/PaperSceneEntityInfoServiceProvider*.class")
        exclude("ru/arc/paper/runtime/PaperNativeCleanupServiceProvider*.class")
    }
    check { dependsOn(shadowJar, "integrationTest") }
}

plugwright {
    minecraftVersion.set("26.3")
    runDir.set(layout.buildDirectory.dir("plugwright"))
    testsDir.set(layout.buildDirectory.dir("paper-client/e2e"))
    downloadNode.set(true)
    nodeVersion.set("22.14.0")
    acceptEula.set(true)
    jvmArgs.set(listOf("-Xms512M", "-Xmx2G", "-XX:ActiveProcessorCount=2"))
    downloadPlugins {
        url("https://cdn.modrinth.com/data/Vebnzrzj/versions/OrIs0S6b/LuckPerms-Bukkit-5.5.17.jar")
        url("https://github.com/MilkBowl/Vault/releases/download/1.7.3/Vault.jar")
        if (!e2eRedisEconomyJar.isPresent) {
            url("https://repo.rus-crafting.ru/grocermc/ru/ruscrafting/thirdparty/rediseconomy/4.5.12/rediseconomy-4.5.12.jar")
        }
    }
    writeFiles {
        file("plugins/PacketEvents.jar", rootProject.file("build/paper-e2e/PacketEvents.jar"))
        file("server.properties", projectDir.resolve("src/test/e2e/fixtures/server.properties"))
        file("plugins/ARC.jar", file(e2eArcJar.get()))
        file("plugins/ArcCore.jar", file(e2eArcCoreJar.get()))
        file("plugins/ArcCore/modules/redis.yml", projectDir.resolve("src/test/e2e/fixtures/arc-redis.yml"))
        file("plugins/ARC/modules/runtime.yml", projectDir.resolve("src/test/e2e/fixtures/arc-runtime.yml"))
        file("plugins/ARC/modules/ops-http.yml", projectDir.resolve("src/test/e2e/fixtures/arc-ops-http.yml"))
        file("plugins/ARC/modules/command-hide.yml", projectDir.resolve("src/test/e2e/fixtures/arc-command-hide.yml"))
        file("plugins/ARC/modules/redis.yml", projectDir.resolve("src/test/e2e/fixtures/arc-redis.yml"))
        e2eRedisEconomyJar.orNull?.let { file("plugins/rediseconomy-4.5.12.jar", it) }
        file("plugins/RedisEconomy/config.yml", projectDir.resolve("src/test/e2e/fixtures/rediseconomy.yml"))
        file("plugins/ArcRanks/config.yml", projectDir.resolve("src/test/e2e/fixtures/config.yml").readText())
        file("plugins/ArcRanks/daily-quests.yml", projectDir.resolve("src/test/e2e/fixtures/daily-quests.yml").readText())
    }
}

tasks.named<me.drownek.plugwright.PlugwrightTestTask>("plugwrightTest") {
    serverJarPath.set(rootProject.file("build/paper-e2e/paper.jar").absolutePath)
}
