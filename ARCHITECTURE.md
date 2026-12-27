# ArcRanks architecture

## Authority boundaries

- LuckPerms owns the permanent main-rank group.
- MySQL owns monotonic progress, historical access, perk selection, contract
  cycles and claims, idempotent external events, product rollups, and the
  promotion saga.
- ArcRanks owns evaluation, commands, GUI, placeholders, and event sampling.
- Existing plugins keep ownership of their gameplay mechanics and permission
  nodes. ArcRanks describes benefits but never derives permissions from prose.

## Promotion safety

A healthy player is either on LuckPerms' implicit `default` group with no
direct progression parent, or resolves to the highest direct parent from the
configured progression set. Legacy CMI/ARC sync may leave cumulative lower-rank
parents on a player; those are accepted as one linear rank history rather than
misclassified as a conflict. Only catalog progression parents are replaced.
Donor, staff, temporary and unrelated groups remain untouched.

### Confirmed purchase and recovery (0.23.0)

The native overview, inventory and `/rankup` share the same confirmation flow.
The click binds target, whole-coin price and explicit permission to initiate
a debit. A finish-only button can never authorize a new charge. Promotion
flushes buffered activity, reloads rank and progress, then rechecks the
current price, eligibility, ACTIVE mode and permission before withdrawing.

Migration 22 serializes purchases by player and generation. A deterministic
`rank_promotion` receipt covers a single player and target on both servers.
During payment, SQL stores a closed state with a non-null `pending_price`.
This keeps old readers from granting an unpaid rank. A check constraint
prevents an old writer from committing a new free PREPARED history row.
Existing in-flight grants retain their terms. A confirmed debit commits the
receipt and PREPARED state in one transaction. LuckPerms replacement, readback
and COMPLETED can then be retried without another charge. Login recovery only
resumes an accepted operation. A completed rank removed by staff stays removed
until the player actively qualifies and confirms again.

A known refusal releases the reservation. An unknown provider result or lost
acknowledgement blocks automatic retry. RedisEconomy uses the Vault currency,
checks the quoted amount and compares local and persisted balances before and
after the debit. The provider and MySQL are separate systems. For reconciliation
wait for both workers to finish, match player UUID, exact amount, currency and
`arc-rank:<claim UUID>` to the provider journal and the original CLAIMED row
with scope `<target>.<coins>`. A balance snapshot alone proves nothing.
Only with separate operator authority and conclusive debit evidence may that
specific claim be marked COMMITTED. Recovery then continues the original
grant. A proven non-debit permits releasing only that same claim and clearing
its matching pending price together under the player lock. Uncertain cases
remain pending. Preserve all committed receipts.

Coordinate activation on both nodes so old activity has flushed before the
one-time captures. Preserve both servers' original mastery thresholds.

The plugin default remains `SHADOW`, which counts and renders progress without
changing LuckPerms. The production ops profiles use `ACTIVE`; the managed base permission bundle
grants the ordinary player entry and promotion commands.

## Progress model

Each step uses full active playtime or early playtime plus one lifetime
goal. Both have the same price. Migration 24 restores known personal quest
completions from the reward outbox, including weekly quests with verified
period or historical key and ID. Deliveries and dungeon completions come
from deduplicated provider events. Fish, harvest and enchant counters start
at cutover because historical aggregates mixed actions and bonuses. One raw
action counts once even if multiple cards advanced. Admin grants cannot
write these activity metrics. See [the progression table](README.md#player-flow).

Local high-frequency counters use a bounded coalescing buffer. Active minutes
enter it when the online, world, mode and idle checks pass, before asynchronous
neighbor planning. Shutdown cancels gameplay callbacks and waits for all
accepted batches, including writes queued behind an earlier commit, before
closing SQL. Cache refresh and reward delivery belong to the live runtime.
A successful promotion always flushes that player's buffer before evaluation. External
plugins use `RankProgressApi`, whose durable `source + eventId` identity makes
delivery idempotent across retries and servers.

## Contracts and perks

Contract offers are deterministic from player, Monday-UTC cycle, generation,
reroll nonce, and path. Accept captures the authoritative metric baseline.
Claim locks the active contract, checks flushed progress, inserts an idempotent
reward event, adds the reward, marks the stamp, and advances the generation in
one transaction. The money, RedisEconomy token, and ARC item components are
then delivered through the shared arc-core one-time-use ledger. Each component
has a deterministic cross-server identity; rejected provider calls remain
pending, while unknown outcomes enter explicit recovery instead of risking an
automatic duplicate. Pending rewards resume when the player joins. Missing a
week has no penalty.

`arcranks.admin.contract` exposes a deliberately separate test operation. It
sets an audited `admin_completed_at/admin_completed_by` marker on the locked
active contract but never changes path progress, inserts a reward event, or
marks the contract claimed. The ordinary claim transaction remains the only
way to receive the reward, so an administrator can test the real player flow
without manufacturing target progress or creating a second reward path.

Every player has two perk slots. Rank milestones unlock enhancements to existing play:
manual mature crop yield, vanilla tool durability, source-filtered orb XP,
movement exhaustion, fall damage and nearby-player PvE support. These never
unlock base mechanics, mint currency directly, change PvP damage or bypass
protection. Native events are adjusted at HIGHEST, retaining cancellation;
no synthetic job, quest or item-spawn events are emitted. One actual vanilla
crop stack may gain one item, regardless of Fortune. Item metadata excludes
custom crops/tools. XP excludes player deaths, bottles, grindstones and
unknown/custom sources; it modifies collected XP after native Mending.
Gameplay effects use the strongest equipped value per effect, with explicit
caps; overlapping source/nearby XP bonuses also use the strongest value.
Integer percentage changes use unbiased stochastic rounding, without a saved
bonus bank. World, mode, feature and access gates use cached selections.
Migration 23 freezes each player's highest historical tier per category, including
saved selections and presets. A single transaction commits the marker and all
captured grants. Effective access is the greater of this frozen tier and the
current rank entitlement (orders 2, 3, 4, 5, 7 and 9). Old counters remain
available for compatibility and no longer unlock perks. Gameplay perks do
not increase activity counters. IDs, selections and preset slots stay stable.
New native effects preserve drowning,
anvil minimum/maximum-cost boundaries and custom-equipment exclusions.

Five advanced perk slots now expose deterministic conveniences rather than
percentage rolls. Mechanic catalog entries omit basis-points, while old
percentage catalogs stay valid. Stable IDs retain selection compatibility:
farming IV/V/VI protect the holder's farmland steps, own tame pets (sneak to
hit intentionally), and replant mature crops with one inventory seed;
industry VI collects original block drops and building VI refills a depleted
held block stack from storage. No additional item rolls or synthetic block
placement/break events are emitted. Pickup honors native attempt/pickup cancellation.
Replanting checks both installed Lands and
WorldGuard placement authority, yields to existing crop replacement, and never
touches an unloaded chunk. Delayed actions revalidate final cancellation,
current perk eligibility, configuration generation and player/world state.

Migration 18 stores three named two-slot presets. Save reads the authoritative
current selection under the existing player owner lock. Apply loads and checks
the complete saved set against allowed perk IDs in that same transaction before
replacing either active slot. Empty/unavailable sets do not alter selection.
All SQL stays on SqlRuntime; gameplay cache updates only after successful commit.
The native perk screen owns explicit save/apply actions and visible previews;
switching does not grant perks, extra slots, progress or rewards.

Personal contract offers are retired in production. Their durable claims and
pending reward recovery remain supported, but the current perk catalog contains
no personal-contract effects. Daily quests retain their objectives and rewards;
path progress bonuses do not manufacture additional quest actions.

## Product telemetry

Gameplay records merge only into bounded in-memory maps. One idempotent batch
per minute updates hourly event rollups and daily player funnel flags. A failed
write keeps the exact batch UUID for an isolated retry; events received while
that write is in flight remain in the next batch. UUIDs
exist only in the daily SQL cohort table and never in Prometheus labels.
Operator summaries run on demand through `SqlRuntime` and are cached for 60
seconds. Shutdown drains queued batches within the existing five-second bound.
Telemetry failure does not block ranks, contracts, perks, or menus.

## Threading and lifecycle

JDBC runs exclusively through `SqlRuntime`. Bukkit inventory, title, sound,
and command callbacks return through the arc-core lifecycle task scope. The
runtime owns SQL, repeating telemetry flushes, and health reporting. Startup
fails closed if MySQL or LuckPerms is unavailable; Vault and PlaceholderAPI
are optional at startup. A missing wallet blocks a new purchase and leaves
previously paid grants recoverable.

## Localization and GUI

`lang/ru.yml` and `lang/en.yml` must keep exact leaf-key parity. Catalog keys,
command surfaces, and GUI names/lore are validated at startup and in tests.
GUI item roots explicitly disable italics. The source theme uses clean warm
amber `#f4bd6a`, cream body `#fff0d8`, neutral structure `#8c8c8c`, and
semantic green/warning/error colors; runtime may replace the portable filler
with `arc:background`.

## Daily quests

`daily-quests.yml` owns an 80-template pool (72 enabled by default), concrete objective counters, path
bonuses, coin rewards and a rank-to-count map (6/8/10/12/14/16/18/20/21 by default).
Selection is deterministic by player and UTC date and interleaves paths. Two eligible quests become rare in every new board (`rewards.rare-per-day: 2`,
400 coins and 1 token before rank scaling). This replaces the ordinary payment.
Daily entries use `quests.<id>.money` or the 100-coin default. Quick errands pay
50 coins and cannot become rare. Longer objectives pay 200, farm shifts and
dungeon objectives 300. `scaling-by-rank` independently controls target,
money and path-bonus integer percentages and rare token quantities. Defaults
scale targets from 100% to 300%, coins from 100% to 350%, path bonuses from 100%
to 200%, rare tokens from 1 to 3. Positive fractions round up. Only crop counters
with target scaling enabled double their scaled target when rare. Counts and scaling are frozen in the same assignment.
All quantities are configurable. Setting `rare-per-day` to zero explicitly restores
the legacy single-card `rare-chance-percent` lottery. Replacements never roll additional
token quests; completed or already assigned boards are not rewritten. Material/species-qualified actions
feed both a matching specific goal and an assigned generic goal; unrelated
variants never receive credit. Ordinary collectors emit actual Bukkit material
or entity identifiers; the bounded buffer accommodates them during an outage.
A promotion or reload changes the next assignment; today's quantities remain frozen.
A deliberate unfinished-card replacement keeps the original money and rarity. Completion updates lifetime rank goals in the same transaction.
Historical point values are retained only for compatibility. Non-AFK active minutes include creative
play, while resource actions and community progress retain their configured
survival/adventure eligibility; spectator and excluded worlds never earn active time.

Daily quest templates may optionally snapshot one validated ARC preset and an
amount of 1..64 on assignment. The localized card, native dialog, quest HUD and
completion notice show the configured human-readable preset label. Replacements
keep the original item reward, just as they keep the original currency and
rarity. Completion copies the assigned preset and amount into the existing
transactional pending-reward outbox; the shared one-time reward ledger delivers
it alongside currency. These nullable snapshots preserve existing assignments
and pending payouts without rereading mutable quest configuration. Migration 19
adds the assignment and outbox columns.

Ordinary gameplay counts harvest, fish, breed, crafted item quantities, smelted items,
enchant, smith, villager trade, placed blocks, decoration, travel, advancements,
active minutes and community minutes. Existing collector eligibility and repeat
gates apply. Quest counters use concrete action quantities, independent of perk
multipliers. Builder committed operations count tool uses and accepted positions.
EliteMobs completed runs count their original participants still present at the
finish. The legacy Mines goal still matches `em_id_the_mines` on frozen boards,
but is disabled for new assignments.
ArcFarms `WorkShiftCompletedEvent` counts real farm/lumber/mine contributors.
ARC `ResourceContractCommittedEvent` counts committed submissions and quantity.
These optional public events are consumed reflectively without new hard plugin
dependencies; provider updates must accompany activation of their goals across
the network. An unavailable integration logs a warning; it does not fabricate
progress. Keep unavailable activities out of the configured network pool.

ArcOrigin, ArcCasino and ArcMounts use the Java-shaped `arc-ranks-api:0.1.0`
contract, compiled only in producers and owned at runtime by ArcRanks. Origin
reports credited side-job orders and committed furniture deliveries; Casino
reports completed paid rounds (including losses) and settled poker hands, not
cancellations/refunds. Mounts batches actual mounted distance every five seconds
and at dismount, excluding teleports and discontinuities. Stable source/event IDs
deduplicate bounded retries. These producers do not promise a crash-safe outbox.
The `mount.owned` assignment flag requires the optional MountQuestEligibility
service to confirm cached ownership; an absent or unknown result excludes the
goal. Existing assignments retain their terms if a provider becomes unavailable.

Native quest details show the localized `description` list above progress and
rewards. Configured `quest-travel.locations` map objective selectors to public
approaches; specific selectors override broad choices. Current chain steps choose
their own destinations. Buttons close the dialog and invoke typed cross-server
ArcDungeonNavigation, with the existing leave-dungeon-first guard. They never
start an activity or spend currency. Source generation guards invalidate stale
actions, and the destination is rechecked against current configuration at click.
The existing dungeon entrance configuration remains compatible with frozen goals.

Migration 12 freezes assignments under a per-player board lock and retains a
separate reward outbox. Local progress, completion, permanent path bonuses and
currency/item reward obligations commit together. Rollover replaces only current goals;
pending rewards survive. Migration 19 adds optional item snapshots to assigned
goals and pending payouts; old rows remain null. External `RankQuestApi` events have source-scoped,
stable IDs and persistent deduplication; a duplicate does not count again even
on another day. Provider emission is not a transactional network outbox: a
crash before emission can lose an observation, and bounded retries cannot
promise recovery after a prolonged outage. Local buffered raw actions retain
the existing crash/ambiguous-commit limitations. Dedup and reward history are
retained; do not prune IDs without a coordinated source replay horizon.

`RankRewardDeliveryService` shares the existing one-time ledger with legacy
contracts, using distinct `daily` and `contract` identities. Confirmed failures
remain pending; uncertain provider outcomes go to recovery, never blind replay.
Delivery runs after progress and on join/startup; confirmed grants notify the
player. New weekly rank offers are retired. Previously accepted contracts and
pending grants remain available through `/rank legacy-contracts`; ARC resource
contracts are independent and remain active.

`DailyQuestMenu` displays automatic rewards and uses 3..5 chest rows for 1..21 cards, seven per
row. `/rank quests`, `/rank daily` and `/rank contracts` open the same board,
as does the existing contracts entry in the passport. The root menu does not
grow. Header status uses the configured anchor; back/refresh anchors shift with
the footer. Card slots follow `DailyQuestLayout`; the old three-card region and
extra passport daily slot are compatibility configuration, no longer rendered.
All async rendering checks holder identity and config generation. Opening and
refreshing flush buffered actions; no accept or reward-claim click is needed.

Focused verification includes quest catalog/geometry, payout identity, progress
buffer, contract compatibility and configuration tests. MySQL integration tests
cover completion, rollback, assignment freeze, rollover and event deduplication;
compile them locally and run them in CI or explicit integration validation.


## Personal weekly quests (0.21)

The same personal board also contains up to three weekly goals selected from eight
fixed composite templates in `daily-quests.yml`. `period: weekly` and
`selection.weekly-count` are independent of the daily rank allowance and daily
composite limit. Weekly targets and rewards do not scale with rank or rare rolls.
The period starts Monday 00:00 UTC (03:00 Moscow); cards show their own actual
expiry. Ordinary daily goals retain the existing UTC midnight boundary.

Migration 21 adds an independent weekly marker and period/assignment snapshots
to the existing board and goals. The player lock serializes both periods. A daily
rollover replaces only daily rows; Monday replaces the expired weekly rows. A v20
board gains weekly rows without changing today's assignments or completed grants.
Completion uses the saved reward identity, so continuing the same goal tomorrow
cannot create another reward. Weekly cards cannot be replaced; unplayed weeks do
not accumulate. A disabled zero-count week does not freeze an empty assignment, so
enabling the prepared catalog midweek appends goals without replacing daily rows. Pending and recovery rewards survive both rollovers.

Each new weekly assignment snapshots 1,500 coins and one ordinary
`case_weekly` key, with no premium tokens. Historical key-only assignments
still use their original terms. Each component has a separate delivery claim. On `server-id: spawn`, the optional ArcExcellentCrates service
supplies the physical key through `CrateLocationService.keyTemplateAsync`. Only
an immediately available template from the registered owner can be used under
the current ledger claim. It must carry the requested physical key ID and no
periodic key markers.
ArcRanks clones it with its name, key identity and ItemsAdder data intact, then
checks room for the entire stack before inventory mutation. A missing provider,
delayed template or full inventory defers delivery through the existing durable
reward ledger. Uncertain inventory mutations enter recovery. Survival can deliver
the coins and leaves the key pending until the player's next Spawn join. Earned keys are
transferable and retainable across weeks, independently of the existing expiring
free weekly key. No cross-server console grant or transient receiver cache is used.

## Advanced daily goals (0.11)

A card can be a counter, ordered `chain`, `all` checklist, `any` alternative, or
`distinct` collection. Plans have at most eight non-overlapping objectives.
Each step tracks its own quantity; repeated actions cannot fill another entry.
Only the current chain step receives new actions, with no retroactive credit.
Local buffered actions retain sequence across metrics and retries. A completed
card creates one outbox reward and one permanent path bonus, never one per step.

Migration 13 stores the plan, step values, challenge state, rank/scaling snapshot,
replacement allowance, 30-day assignment history and permanent once-only markers.
Existing boards and pending payouts survive; newly introduced settings apply at
the next UTC assignment. Selection prefers different families and recent gaps,
with up to three advanced cards. Higher ranks unlock composite routes in addition
to larger counters. Missing optional provider status is unavailable, never false.

Right-click replaces an unfinished card up to twice per day by default. It does
not change money, tokens or rarity and cannot select another card already issued
that day. An unavailable contextual objective may be replaced without consuming
that allowance. Operators can turn replacements, mechanic families, individual
quests and optional challenge bonuses off in `daily-quests.yml`.

A flawless dungeon card gives an optional 25% coin bonus only if every required
completion occurred without the player's death. Team shifts require at least two
real ArcFarms contributors. Town delivery cards require an open ARC resource order
with quantity, funding and a window lasting through the current UTC day.

ArcVotes 0.4.1 publishes persisted, UUID-resolved vote confirmations. Opening
`/vote` alone gives no progress; pending vote delivery can replay the original
identity on join. Social cards direct players to `/discord` or `/telegram` only
when ProxyARC authoritatively reports that platform unlinked. Both occupy normal
daily slots and reward once for that quest ID; retain their canonical IDs.
ProxyARC responds through the existing ARC Redis connection with Minecraft UUID
and linked/unlinked/unavailable states only. No external account IDs or linking
codes cross into Paper. ArcRanks checks pending cards on join, menu refresh and
periodically while online; confirmed linking completes them automatically, even
if it happened while offline. Stable platform/player event identities also stop
unlink/relink replay. Unavailable providers never fabricate completion.

The source release needs coordinated ArcRanks, ArcVotes and ProxyARC artifacts,
plus the earlier ArcFarms and ARC public event releases. Building or publishing
these sources does not activate the feature on any server.

Migration 13 checks each new column before its DDL and can resume after partial
MySQL commits. A startup compatibility gate rejects an upgrade when orphaned
v11 daily progress exists for the current UTC day. Those early source candidates
used incompatible fixed goals without currency snapshots: retain that release
until the normal UTC rollover, or migrate its assignments explicitly before
activation. The gate never deletes those rows or resets permanent progress.


## Quest guidance

Left click toggles one tracked unfinished daily quest; right click retains replacement.
Migration 14 stores its UTC day and quest ID in `arc_ranks_quest_tracking`.
`QuestTracker` restores it on join, displays changed persisted progress in the action
bar, and clears completed, replaced or expired selections. Composite quests show
an unfinished step and its partial progress. `tracking.enabled` and
`tracking.interval-seconds` (default 3) control this optional HUD.

`DailyQuestHints` maps objective sources to RU/EN action hints, including server
work, contracts and confirmed social actions. The menu does not add passport slots.
New assignments ignore saved focus. Existing boards retain their frozen terms.
Reward scaling, rarity, token limits and daily counts are unchanged.

## Compact quest HUD and diagnostics (0.12.1)

The same persisted pin drives three player-selected modes: scoreboard (default),
action bar, and off. Clicking the daily menu summary cycles the mode. Migration
15 stores this preference separately from the daily pin, so completion and UTC
rollover do not reset a player's choice. `QuestTracker` owns main-thread updates
and publishes immutable strings for asynchronous PlaceholderAPI reads. ARC
owns the ordinary Paper sidebar; ArcRanks only publishes placeholders and never
enables or replaces a sidebar. Velocity TAB continues to own the tab list.

`arcranks_quest_active`, `quest_context`, `quest_line_1..3`, and `quest_compact`
publish the persisted pin. On join, scoreboard mode preloads the daily board and
persists its first unfinished quest when no pin exists; a completed, replaced or
expired pin advances to the next unfinished quest. Normal panels show title,
progress and next action; contextual panels may use a single matching work/run
line. Scoreboard mode suppresses ordinary action-bar progress, retaining stage
transitions and completion. Off suppresses all quest HUD notifications.

Daily-board assignment is single-flight per player/day. It batches goal and history
inserts. Menus no longer wait for a second profile read. Explicitly stopping a pin still leaves the HUD empty for
that session; cycling back to scoreboard restores the default selection.

Shift-left-click expands a card's conditions and a recent confirmed collector
rejection when one exists. `QuestProgressDiagnostics` is bounded, expires after
30 seconds and is cleared on quit; it cannot award progress. Ambiguous failures
or unavailable external confirmations are not fabricated as a specific cause.
Normal cards show the current step; expanded cards retain the full plan.
Completed ANY/DISTINCT cards show their completed aggregate, rather than an
unfinished optional alternative. Native quest screens state the required number
of alternatives and link directly to the rank passport, where promotion uses
the ordinary eligibility and permission checks independently of staff roles.
Fishing collector decisions are retained in the ordinary server logs as
`ARCRANKS_FISH`: material, quantity, world, mode, buffer admission and rejection
reason. Opening the quest board flushes progress and logs its persisted fishing
steps and reward state as `ARCRANKS_EVENT event=fishing_quest_snapshot`.
`ARCRANKS_RANK_VIEW` records the evaluated requirements, promotion permission
and resulting button visibility. Buffer admission alone does not prove a quest
increment or reward; completed alternatives deliberately stop advancing.
Resource-contract guidance directs players to contract NPCs at the public spawn
forge, bank or guild,
never a command that bypasses visiting the NPC.

When no pin is chosen, the menu suggests one eligible unfinished goal at least
80% complete. Composite suggestions compare completion of the full plan, with
ANY/DISTINCT respecting their required alternatives; raw quantities from different
activities are never compared.

### Dialogue-first rank interface (0.13.0)

`/rank` and `/rank dialog` start the shared native Paper dialogue flow.
The overview links to personal quests, benefits, perks and confirmation. `/rank chest` keeps the inventory alternative. Native daily quests use
six entries per page and a separate detail screen; tracking, replacement and
reward state share the same service callbacks as the chest board. No reward
calculation or progress authority belongs to the presenter.

The overview uses `dialogs.overview` and `dialogs.purchase` strings. The chest board centres partial rows, uses
action-specific icons for existing and new quests and the configured shared Back
item, and expands conditions without duplicating the next-action hint.

Rank and daily summaries use `RankDialogTables`, a narrow optional bridge to
ARC's pack-owned `DialogTables.render` API. Only resolved Adventure components
cross the plugin boundary; ArcRanks wraps the result in its own core body type.
EPIC frames group rank/day fields, LEGENDARY groups quest progress and rewards.
Missing ARC/table API retains every field as ordinary text. The adapter does not
copy font metrics, spacer glyphs or layout algorithms. Actions/history are unchanged.
For an actual presenter export, run the two dialog controller tests with
`-PdialogPreviewArcJar=/absolute/path/to/ARC.jar`; output is in
`build/reports/dialog-tables/export`. Run `python3 scripts/render-dialog-tables`
to render it. This opt-in test dependency is never packaged.

Daily-menu reads only flush progress and load the persisted board/profile. Eligibility
is checked by `QuestAvailability.forAssignment` only when generating a new board
or assigning a replacement. Social completion polling reads `existingBoard` and
contacts the identity provider only for a pending assigned account-link quest;
it cannot create a board. Unknown provider status never means unlinked.
`selection.social-chance-percent` defaults to 15: one stable player/day roll admits
at most one eligible Discord/Telegram quest. Ordinary quests fill the other slots.
Replacement assignments exclude account-link quests; reopening cannot reroll them.
Existing boards keep their assignments. Payouts and rank scaling are unchanged.
Native screens no longer offer chest-switch buttons; explicit chest commands
remain available. Path overview/progress, perk slots and weekly-kit status use
the same shared textured tables; instructions and benefit prose remain text.
Rare daily quests keep the existing violet `★` marker in both the chest and
native catalog, including the native detail title; their higher coin and token
rewards remain part of the frozen assignment rather than presentation logic.


### Daily quest administration (0.13.6)

`/rank admin quests` requires `arcranks.admin.quests` (OP by default). Inspect
reads existing assignments; assign creates only a missing current-day board.
Replace retains the normal eligibility, history, completion, allowance and
frozen-money checks. Reset clears only unfinished counter/plan/challenge progress
under the completion lock. Completed goals, permanent path progress, once
markers, reward outboxes and event deduplication are never reset.
Mutations log actor, player UUID, arguments and outcome. Commands target online
players on the current node; no bulk real-player reset or reward injection exists.

### Celebration preview (0.14.11)

`/rank admin effects list`, `/rank admin effects play <scene>`, and
`/rank admin effects all` require `arcranks.admin.effects` (OP by default).
Previewing never changes quest progress, rewards, ranks, or analytics. Scenes
are selected by typed rank/quest routes in `config.yml`: personal title, toast,
action-bar and sound feedback is private, while particles and display entities
are sent only to a bounded nearby viewer set. Display scenes use typed topologies
(`HERO`, `RING`, `HELIX`, `CROWN`, `STACK`, `SHARDS`, `CONSTELLATION`, `BADGE`),
up to eight display entities, per-entity interpolation and configurable spin.
By default the render origin follows the player every animation frame, so a
walking player never leaves the celebration behind; the `follow-player` switch
is available for an intentionally anchored scene. Viewer membership is
reconciled as the player moves. A new scene replaces the player's previous
scene; teleport, quit, reload generation change, and plugin shutdown remove its
tasks and entities.


### Completion notification (0.13.7)

Confirmed daily reward delivery shows the quest title and the actual currency,
item or key components. Migration 16 retains text ID, metric and
bonus in the daily reward outbox, so next-day delivery does not depend on the
current board. Old pending rows with matching goals are backfilled; older rows
without a recoverable title show a truthful generic payout notice. Presentation
metadata does not participate in reward identities or change grant amounts.

## Shared clan combat projects (0.20.0)

`clan-quests.yml` owns six cooperative combat templates. Each native JustTeams
clan receives three deterministic projects per Monday-UTC week. Plans, targets,
participant requirements and internal renown are frozen at assignment. Migration
20 uses separate `arc_ranks_clan_*` tables; permanent ranks, personal daily boards,
existing clan points/balances and pending rewards are not reset.

ArcJustTeams alone reads native cached membership and publishes immutable
`ClanMembership` snapshots. ArcRanks resolves that service on the gameplay
thread. Dungeon participants must be present at start and finish in the same
clan. EliteMobs kills require positive native encounter damage by at least two
current clan members still online and near the creature; summons/mounts are
excluded and configured BOSS/MINIBOSS/EVENT enemies use the boss objective.
Damager identities resolve to current Player instances after reconnect.

ArcDuels snapshots start/finish membership before asynchronous result storage.
After a durably completed elimination/objective result it calls the typed
`ClanArenaQuestApi` with the frozen groups and original match timestamp. Team
arena sides stay separate; 1v1/FFA permit clan practice. Forfeits, disconnect
results, cancellation and shutdown do not count. ArcDuels keeps this optional
adapter isolated and remains usable without ArcRanks or its API classes.

One group observation advances the clan once, independent of participant count.
MySQL deduplicates `(clan_id, source, event_id)` across retries and servers.
Canonical board-then-member lock order serializes shared progress. The first
credited clan binds a player for that UTC week; leaving does not carry progress,
and joining another clan cannot farm an additional board that week. Captured old
cycles remain addressable after rollover. The public catalogue accepts only
confirmed group combat objectives.

Every completed project grants exactly one nonredeemable renown, derived from
retained completed rows. It grants no Vault money, tokens, items, XP, native
JustTeams points or rank-path bonus. There is no claim or reward delivery path.
Clan score and completed records persist across weeks.

`/quests clan` and `/rank clan` open one native board. Personal daily native and
existing chest menus show a separately labelled clan section. ArcJustTeams uses
`ClanQuestMenuApi` to enter that same flow with the existing shared history;
no command dispatch or chest-menu handoff is used. Optional clan-summary failure
does not prevent loading personal daily quests. Catalogue and locale changes are
validated within the normal isolated reload snapshot.

## Quest presentation settings (0.21.1)

Personal quest navigation begins with rank/clan actions, followed by the goal
grid. The body groups daily and weekly progress/deadlines in authored panels.
The former catalog/chest display-cycle control is removed; goal pinning remains.
ARC's existing main-menu settings flow dispatches the player-only internal
`rank quest-display` route to a native ArcRanks settings screen. Three explicit
choices reuse the existing preference table and tracker lifecycle; mode/cache/HUD
change only after a successful asynchronous save. Shared native dialog history
retains the originating settings page across plugin owners. No reward, weekly
assignment, rank requirement or player-permission change is introduced.

Quest time labels (0.21.2) show remaining full days/hours from the actual period
end instant. Under one hour and expired periods have explicit localized states.
The rendering clock is injectable in fixtures; period rollover remains unchanged.

## Shared quest journal (0.22)

`/quests`, `/rank quests` and the rank dialog's quest entry open `ranks.journal`.
It shows the currently tracked quest, ARC's authored story chains, the existing
daily/weekly board and clan quests. `/rank daily`, `/rank contracts` and
`/quests daily|weekly` retain direct access to recurring goals. Story detail
navigation preserves the shared native-dialog history; accepting a story,
observing its milestones and tracking it remain ARC-owned operations.

The Java-shaped `arc-onboarding-api:0.1.5` service supplies bounded cached,
player-localized journal snapshots and asynchronous tracking acknowledgements.
ARC owns the runtime API classes, story persistence, personal world cues and
story sidebar/bossbar. ArcRanks consumes the artifact with `compileOnly`; a
coordinated ARC upgrade must supply the new classes before this consumer runs.
An absent registered provider shows an explicit journal notice while the
daily/weekly and clan destinations remain usable. Optional build property
`onboardingApiRepository` points at a staged Maven repository for verification.

A selected active story temporarily suppresses the daily HUD without deleting
the daily pin. Selecting a recurring quest first acknowledges clearing the
story selection, then saves or resumes the chosen daily pin. A failed story
save keeps the old selection. The existing `SCOREBOARD` preference now shows
the same selected goal in the sidebar and a progress bossbar; `ACTIONBAR` and
`OFF` retain their meanings. Explicit pins take precedence over rare-goal
fallbacks. Bossbars are removed on quit, shutdown, mode changes, death and
story selection; a lightweight cached check reconciles story ownership every
second without polling SQL. No assignments, objectives or rewards change.

Focused verification: `QuestJournalDialogControllerTest`, `RankCommandTest`,
`QuestTrackerMockBukkitTest`, and `QuestDisplaySettingsDialogControllerTest`.
The journal fixture participates in the existing opt-in compiled dialog export.
