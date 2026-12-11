# Real Paper rank menu tests

The GitHub E2E job starts a disposable MySQL service, supplies its synthetic
password through `ARC_RANKS_MYSQL_PASSWORD`, and runs `./gradlew plugwrightTest`.
Paper 26.1.2, Plugwright 2.0.4, Node 22.14.0, LuckPerms 5.5.17, Vault 1.7.3,
Redis 7.4 and RedisEconomy 4.5.12 are pinned in the build. CI builds the real
ARC provider from the pinned source revision and verifies the published ArcCore
0.1.28 JAR before starting Paper. Paper binds
to 127.0.0.1:25565; all runtime files are recreated under `build/plugwright`
and logs are retained as CI artifacts.

For a local run, clone `alexey-va/ARC` into `e2e-arc` at revision
`8a364813e774085faab83a7be9bcffff896c94c4`, build it with
`./gradlew --no-daemon shadowJar`, then run the repository's standard
Plugwright command. An existing ARC jar may instead be supplied with
`-Pe2eArcJar=/absolute/path/to/ARC-1.4.501.jar`.
Place ArcCore 0.1.28 at `build/e2e-dependencies/ArcCore-0.1.28.jar`, or supply
`-Pe2eArcCoreJar=/absolute/path/to/ArcCore-0.1.28.jar`. Its required SHA-256 is
`fb136467b825648025322f9252cd203874ac7864dc769112932380015a57466a`;
the CI preparation step contains the pinned Maven URL and checksum command.

The ACTIVE fixture funds the disposable Vault wallet with 250 coins. Paper
must show the price before purchase, allow cancellation without a debit, then
charge exactly 250 coins on confirmation through /rankup. Reconnecting checks
the balance and the LuckPerms parent. A separate player finishes a personal
quest through gameplay and checks the actual reward delta across reconnects.
Existing unit and MySQL integration suites remain separate. Follow AGENTS.md:
storage integration tests run in CI, not in local Docker.
