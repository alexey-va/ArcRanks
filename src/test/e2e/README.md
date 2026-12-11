# Real Paper rank menu tests

The GitHub E2E job starts a disposable MySQL service, supplies its synthetic
password through `ARC_RANKS_MYSQL_PASSWORD`, and runs `./gradlew plugwrightTest`.
Paper 26.1.2, Plugwright 2.0.4, Node 22.14.0, LuckPerms 5.5.17, Vault 1.7.3,
Redis 7.4 and RedisEconomy 4.5.12 are pinned in the build. CI downloads ARC 1.4.572, ArcCore 0.1.28 and
RedisEconomy 4.5.12 and verifies all three SHA-256 checksums before starting
Paper. The checksums and Maven URLs are maintained in the provider step of
[`ci.yml`](../../../.github/workflows/ci.yml). The isolated server binds to
127.0.0.1:25565. Runtime files are recreated under `build/plugwright`, and CI
retains the logs.

For an explicitly authorized local run, use empty, disposable MySQL and Redis
services on loopback. Supply the verified provider files with
`-Pe2eArcJar=/absolute/path/to/ARC-1.4.572.jar`,
`-Pe2eArcCoreJar=/absolute/path/to/ArcCore-0.1.28.jar` and
`-Pe2eRedisEconomyJar=/absolute/path/to/rediseconomy-4.5.12.jar`.

The ACTIVE fixture funds the disposable Vault wallet with 250 coins. Paper
must show the price before purchase, allow cancellation without a debit, then
charge exactly 250 coins on confirmation through /rankup. Reconnecting checks
the balance and the LuckPerms parent. A separate player finishes a personal
quest through gameplay and checks the actual reward delta across reconnects.
The separate MySQL integration suite runs in CI by default. Local storage
checks require the owner's explicit request under AGENTS.md.
