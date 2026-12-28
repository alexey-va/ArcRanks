# Real Paper rank menu tests

The GitHub E2E job starts a disposable MySQL service, supplies its synthetic
password through `ARC_RANKS_MYSQL_PASSWORD`, and runs `bash ../arc-core/.github/actions/paper-e2e/run.sh build/plugwright --shared-client plugwrightTest`.
The shared Paper E2E action verifies and stages Paper 26.3 and the ARC providers in `build/paper-e2e/`. Plugwright 2.0.4 and Node 22.14.0
drive a native 26.3 client (protocol 777). The provider step in
[`ci.yml`](../../../.github/workflows/ci.yml) verifies RedisEconomy 4.5.12.
The isolated server binds to 127.0.0.1:25565, stores disposable data under
`build/plugwright` and retains its logs in CI.

For an explicitly authorized local run, use empty disposable MySQL and Redis
services on loopback and set `E2E_REDIS_CONTAINER` to the Redis service container.
Stage the verified inputs as in the workflow.

The ACTIVE fixture funds the disposable Vault wallet with 3,000 coins. Paper
must show the price before purchase, allow cancellation without a debit, then
charge exactly 3,000 coins on confirmation through /rankup. Reconnecting checks
the persisted Vault balance and the promoted and temporary LuckPerms groups.
A separate player without a clan opens the unified journal from the rank menu,
folds and unfolds the daily section, and returns from a quest detail. The player
finishes the quest through gameplay and checks the actual reward delta across
reconnects.
The separate MySQL integration suite runs in CI by default. Local storage
checks require the owner's explicit request under AGENTS.md.
