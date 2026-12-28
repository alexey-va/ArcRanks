import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { createRequire } from 'node:module';
import { test, expect, waitForAssertion, waitUntil } from '@drownek/plugwright';

const require = createRequire(import.meta.url);
const run = promisify(execFile);

function unwrap(value) {
  if (Array.isArray(value)) return value.map(unwrap);
  if (!value || typeof value !== 'object') return value;
  if (typeof value.type === 'string' && 'value' in value) {
    return unwrap(value.type === 'list' ? value.value.value : value.value);
  }
  return Object.fromEntries(Object.entries(value).map(([key, child]) => [key, unwrap(child)]));
}

function plain(value) {
  if (value == null) return '';
  if (typeof value === 'string') return value;
  if (Array.isArray(value)) return value.map(plain).join('');
  if (typeof value !== 'object') return '';
  if (typeof value[''] === 'string' && Object.keys(value).length === 1) return value[''];
  if (value.translate === 'arc.ui.ranks.atlas') {
    // The test client has no server pack. Read only the same argument it displays.
    assert.equal(value.fallback, '%s');
    assert.equal(value.with?.length, 2);
    return plain(value.with[0]) + plain(value.extra);
  }
  return [value.text, value.contents, value.extra, value.body].map(plain).join('');
}

function varint(value) {
  const bytes = [];
  do {
    const byte = value & 127;
    value >>>= 7;
    bytes.push(byte | (value ? 128 : 0));
  } while (value);
  return Buffer.from(bytes);
}

function nbtString(value) {
  const bytes = Buffer.from(value);
  const length = Buffer.alloc(2);
  length.writeUInt16BE(bytes.length);
  return Buffer.concat([length, bytes]);
}

function sendClick(player, id, input) {
  const mappings = require('minecraft-data')(player.bot.version)
    .protocol.play.toServer.types.packet[1][0].type[1].mappings;
  const packetId = Object.keys(mappings).find(key => mappings[key] === 'custom_click_action');
  assert.ok(packetId, 'Client protocol has no native dialog action packet');
  const payload = input === undefined ? Buffer.from([10, 0]) : Buffer.concat([
    Buffer.from([10, 8]),
    nbtString('message'),
    nbtString(input),
    Buffer.from([0]),
  ]);
  const key = Buffer.from(id);
  player.bot._client.writeRaw(Buffer.concat([
    varint(Number(packetId)),
    varint(key.length),
    key,
    varint(payload.length),
    payload,
  ]));
}

function actionSuffix(action) {
  return action?.action?.id?.split('/').pop();
}

function nativeActions(dialog) {
  return [
    ...(dialog?.actions ?? []),
    dialog?.exit_action,
    dialog?.action,
  ].filter(Boolean);
}

function actionFrom(dialog, suffix) {
  return nativeActions(dialog).find(action => actionSuffix(action) === suffix);
}

function nativeExit(dialog) {
  return dialog?.exit_action ?? dialog?.action;
}

function nativeText(dialog) {
  return plain(dialog?.title) + plain(dialog?.body);
}

function nativeTableRow(text, label) {
  const escapedLabel = label.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const normalized = String(text)
    .replace(/§./g, '')
    .replace(/[\p{Co}\uFFF0-\uFFFF]/gu, ' ');
  const match = normalized.match(new RegExp(
    `${escapedLabel}\\s*:?\\s*\\+?([\\d,]+(?: \\d{3})*)(?:\\s*/\\s*([\\d,]+(?: \\d{3})*))?`,
    'i',
  ));
  if (!match) return undefined;
  return {
    value: Number(match[1].replace(/[ ,]/g, '')),
    target: match[2] == null ? undefined : Number(match[2].replace(/[ ,]/g, '')),
  };
}

// Captured from the failing native table: labels are followed by formatting
// glyphs and values, not a literal colon.
const capturedDailyDetail = 'Progress\uFFFD\uE1950 / 6  0% Coins\uFFFD\uE195+150';
assert.deepEqual(nativeTableRow(capturedDailyDetail, 'Progress'), { value: 0, target: 6 });
assert.deepEqual(nativeTableRow(capturedDailyDetail, 'Coins'), { value: 150, target: undefined });

const capturedRankPrice = 'One-time price\u{F0F07}\u{F0F05}\u{F0F01}\u{F0F05}75 000💰';
assert.equal(nativeTableRow(capturedRankPrice, 'One-time price').value, 75000);

const singleReward = plain({
  translate: 'arc.ui.ranks.atlas', fallback: '%s',
  with: [{ text: 'Reward ', extra: ['+100', '💰'] }, { text: 'illustrated' }],
});
assert.equal(singleReward, 'Reward +100💰');
assert.equal(nativeTableRow(singleReward, 'Reward').value, 100);

// Minecraft 26.3 encodes the separators in a mixed NBT list as anonymous strings.
const dailyProgress = plain({
  translate: 'arc.ui.ranks.atlas', fallback: '%s',
  with: [{ text: '○ Ripe plants harvested', extra: [{ '': ' ' }, { text: '0/6' }] }, 'illustrated'],
});
assert.equal(dailyProgress, '○ Ripe plants harvested 0/6');
assert.deepEqual(nativeTableRow(dailyProgress, 'Ripe plants harvested'), { value: 0, target: 6 });

function nativeDialog(player, signal) {
  let dialog;
  const observe = packet => {
    dialog = unwrap(packet.dialog?.data ?? packet.dialog ?? packet);
  };
  player.bot._client.on('show_dialog', observe);

  const waitFor = (predicate, message) => waitUntil(
    () => predicate(dialog),
    { signal, timeout: 15000, message },
  );
  const waitForAction = suffix => waitFor(
    current => Boolean(actionFrom(current, suffix)),
    'Native dialog missing action ' + suffix,
  );
  const actionKeys = () => nativeActions(dialog).map(actionSuffix).filter(Boolean);
  const clickObserved = async (action, description, destination) => {
    assert.ok(action?.action?.id, 'No observed native action ' + description);
    dialog = undefined;
    sendClick(player, action.action.id);
    await waitFor(
      destination ?? (current => Boolean(current)),
      'Native dialog did not advance after ' + description,
    );
    return dialog;
  };
  const click = (suffix, destination) => clickObserved(actionFrom(dialog, suffix), suffix, destination);
  const clickExit = destination => clickObserved(nativeExit(dialog), 'history footer', destination);
  const close = () => {
    const exit = nativeExit(dialog);
    assert.ok(exit?.action?.id, 'Native dialog has no observed exit action');
    dialog = undefined;
    sendClick(player, exit.action.id);
  };

  return {
    action: suffix => actionFrom(dialog, suffix),
    actionKeys,
    click,
    clickExit,
    close,
    current: () => dialog,
    text: () => nativeText(dialog),
    waitFor,
    waitForAction,
    dispose: () => player.bot._client.off('show_dialog', observe),
  };
}

async function runLuckPerms(player, command, expected) {
  const since = player.getMessageBufferIndex();
  player.chat('/lp ' + command);
  await expect(player).toHaveReceivedMessage(expected, { since });
  // LuckPerms throttles consecutive commands from the same player, even after a reply.
  await player.bot.waitForTicks(20);
}

async function grantPermission(player, permission) {
  await runLuckPerms(
    player,
    'user ' + player.username + ' permission set ' + permission + ' true',
    new RegExp('Set ' + permission.replaceAll('.', '\\.') + ' to true', 'i'),
  );
}

async function readBalance(player, signal) {
  const uuid = player.bot._client.uuid;
  assert.ok(uuid && process.env.E2E_REDIS_CONTAINER, 'Expected a player UUID and the disposable Redis container');
  const { stdout } = await run('docker', [
    'exec', process.env.E2E_REDIS_CONTAINER, 'redis-cli', '--raw', '-e',
    'ZSCORE', 'arcranks-e2e-rediseco:balances_vault', uuid,
  ], { signal, timeout: 5000 });
  const score = stdout.trim();
  assert.ok(score && Number.isFinite(Number(score)), `Missing or invalid persisted Vault balance: ${stdout}`);
  return Number(score);
}

function expandedDailyJournal(current) {
  return Boolean(actionFrom(current, 'section_daily') && actionFrom(current, 'goal_harvest_wheat'));
}

async function readDailyGoal(dialog) {
  // The E2E fixture has one enabled template. The full action id is still
  // observed from the server before the click; this checks its actual suffix.
  await dialog.waitForAction('goal_harvest_wheat');
  const goalKey = dialog.actionKeys().find(key => key.startsWith('goal_'));
  assert.equal(goalKey, 'goal_harvest_wheat');
  // The dialog codec omits columns when it equals the vanilla default, two.
  assert.equal(dialog.current().columns ?? 2, 2, 'The journal must use a two-column grid');
  assert.ok(dialog.current().actions.every(action => action.width === 143), 'Every journal cell uses half width');
  const cells = dialog.current().actions;
  const goalIndex = cells.findIndex(cell => actionSuffix(cell) === goalKey);
  assert.equal(goalIndex % 2, 0, 'An unpaired quest stays in the left column');
  const filler = cells[goalIndex + 1];
  assert.ok(filler && filler.action == null && filler.tooltip == null, 'The right cell is decoration only');
  const heading = cells.findIndex(cell => actionSuffix(cell) === 'section_daily');
  assert.equal(heading % 2, 0, 'Start the daily divider on the left');
  assert.equal(actionSuffix(cells[heading + 1]), 'section_daily_right');
  assert.ok(!dialog.actionKeys().some(key => key.startsWith('facts_')), 'One quest must be one action');
  const summary = plain(dialog.action(goalKey)?.label);
  const boardProgress = summary.match(/(\d+)\s*\/\s*(\d+)/);
  assert.ok(boardProgress, 'Daily board did not expose a numeric progress target: ' + summary);
  await dialog.click(goalKey, current => Boolean(nativeExit(current)));
  const detail = dialog.text();
  // The header shows a percent. The quantity belongs to the wheat objective.
  const progress = nativeTableRow(detail, 'Ripe plants harvested');
  const money = nativeTableRow(detail, 'Reward');
  assert.ok(progress, 'Daily detail did not expose a numeric progress target: ' + detail);
  assert.notEqual(progress.target, undefined, 'Daily detail did not expose a numeric progress target: ' + detail);
  assert.deepEqual(progress, { value: Number(boardProgress[1]), target: Number(boardProgress[2]) },
    'Daily progress must match on the board and in its detail: ' + summary + ' / ' + detail);
  assert.ok(money, 'Daily detail did not expose its actual coin reward: ' + detail);
  assert.ok(detail.indexOf('Ripe plants harvested') < detail.indexOf('Reward'),
    'Daily reward must appear after the task: ' + detail);
  await dialog.clickExit(expandedDailyJournal);
  return {
    id: 'harvest_wheat',
    target: progress.target,
    money: money.value,
  };
}

async function preparePhysicalGoal(player, server, goal, signal) {
  const origin = { x: 32, y: 65, z: 32 };
  const columns = 16;
  const rows = Math.ceil(goal.target / columns);
  const endZ = origin.z + rows - 1;
  const endX = origin.x + columns - 1;

  await player.makeOp();
  await player.setGameMode('survival');
  assert.equal(player.bot.game.gameMode, 'survival');
  server.execute(
    'minecraft:fill ' + (origin.x - 2) + ' 63 ' + (origin.z - 2) + ' ' + (endX + 2) + ' 63 ' + (endZ + 2)
      + ' minecraft:dirt',
  );
  server.execute('minecraft:fill ' + origin.x + ' 64 ' + origin.z + ' ' + endX + ' 64 ' + endZ + ' minecraft:farmland');
  server.execute('minecraft:fill ' + origin.x + ' 64 ' + (origin.z - 1) + ' ' + endX + ' 64 ' + (origin.z - 1) + ' minecraft:water');
  server.execute(
    'minecraft:fill ' + origin.x + ' ' + origin.y + ' ' + origin.z + ' ' + endX + ' ' + origin.y + ' ' + endZ
    + ' minecraft:wheat[age=7]',
  );
  await player.giveItem('diamond_hoe', 1);
  await waitUntil(
    () => player.bot.inventory.items().some(item => item.name === 'diamond_hoe'),
    { signal, timeout: 5000, message: 'Harvest fixture did not receive a hoe' },
  );
  await player.deOp();
  return origin;
}

async function harvestRealCrop(player, origin, index, signal) {
  const x = origin.x + (index % 16);
  const z = origin.z + Math.floor(index / 16);
  const nearby = player.bot.entity.position.clone().set(x + 0.5, origin.y + 1, z + 2.5);
  await player.teleport(nearby.x, nearby.y, nearby.z);
  await waitUntil(() => player.bot.entity.position.distanceTo(nearby) < 0.5, {
    signal, timeout: 5000, message: 'Player did not reach harvest position ' + x + ',' + z,
  });
  await player.bot.waitForChunksToLoad();
  await waitUntil(() => player.bot.entity.onGround && Math.abs(player.bot.entity.position.y - (origin.y - 1)) < 0.25, {
    signal, timeout: 5000, message: 'Player did not land on the harvest platform',
  });
  const target = player.bot.entity.position.clone().set(x, origin.y, z);
  const block = player.bot.blockAt(target);
  assert.ok(block?.name === 'wheat', 'Missing mature wheat fixture at ' + x + ',' + z);
  const properties = typeof block.getProperties === 'function' ? block.getProperties() : null;
  assert.ok(properties, 'Harvest fixture block has no state properties at ' + x + ',' + z);
  assert.equal(String(properties.age), '7', 'Harvest fixture is not mature at ' + x + ',' + z);
  await player.bot.equip(player.bot.inventory.items().find(item => item.name === 'diamond_hoe'), 'hand');
  await player.bot.dig(block);
  await waitUntil(() => player.bot.blockAt(target)?.name === 'air', {
    signal, timeout: 5000, message: 'Crop was not harvested at ' + x + ',' + z,
  });
}

async function completePhysicalGoal(player, origin, goal, signal) {
  for (let index = 0; index < goal.target; index += 1) {
    await harvestRealCrop(player, origin, index, signal);
  }
}

test('promotes through the native rank dialog without removing a temporary LuckPerms role', async ({ player, signal }) => {
  await player.makeOp();
  const role = 'ci_supporter';
  await runLuckPerms(player, 'creategroup ' + role, role);
  await runLuckPerms(player, 'user ' + player.username + ' parent addtemp ' + role + ' 1h', role);
  for (const permission of ['arcranks.use', 'arcranks.rankup', 'arcranks.admin.grant']) {
    await grantPermission(player, permission);
  }
  for (let step = 0; step < 2; step += 1) {
    const since = player.messageBuffer.length;
    player.chat('/rank admin advance');
    await expect(player).toHaveReceivedMessage(
      /added .* nearest requirement|next rank requirements are complete/i,
      { since },
    );
    await player.bot.waitForTicks(20);
  }
  await player.deOp();

  const dialog = nativeDialog(player, signal);
  try {
    player.chat('/rank');
    await dialog.waitForAction('promote');
    assert.ok(!dialog.action('paths'), 'Retired path selector must be absent');
    await dialog.click('promote', current => Boolean(actionFrom(current, 'confirm')));
    assert.match(dialog.text(), /Peasant/i);
    assert.equal(nativeTableRow(dialog.text(), 'One-time price')?.value, 3000);
    assert.equal(nativeTableRow(dialog.text(), 'Your balance')?.value, 3000);
    await dialog.clickExit(current => Boolean(actionFrom(current, 'promote')));
    dialog.close();
    assert.equal(await readBalance(player, signal), 3000, 'Cancel must leave the account untouched');

    player.chat('/rankup');
    await dialog.waitForAction('confirm');
    const since = player.messageBuffer.length;
    await dialog.click('confirm', current => Boolean(actionFrom(current, 'daily_quests')));
    await expect(player).toHaveReceivedMessage(/You earned the rank Peasant/i, { since });
    assert.equal(await readBalance(player, signal), 0, 'Only the confirmed price may be debited');
    dialog.close();
  } finally {
    dialog.dispose();
  }

  await player.rejoin();
  assert.equal(await readBalance(player, signal), 0, 'Recovery must not debit again');
  await player.makeOp();
  const since = player.messageBuffer.length;
  player.chat('/lp user ' + player.username + ' parent info');
  await expect(player).toHaveReceivedMessage(/rank_peasant/i, { since });
  await expect(player).toHaveReceivedMessage(role, { since });
  await player.deOp();
});

test('completes one daily quest through real gameplay and credits its reward once', async ({ player, server, signal }) => {
  await player.makeOp();
  await grantPermission(player, 'arcranks.use');
  await player.deOp();

  let goal;
  const dialog = nativeDialog(player, signal);
  try {
    player.chat('/rank');
    await dialog.waitForAction('daily_quests');
    await dialog.click('daily_quests', expandedDailyJournal);
    assert.ok(!dialog.action('daily'), 'The journal must open directly on the quest list');
    assert.ok(!dialog.action('section_clan') && !dialog.action('clan'), 'A player without a clan has no clan section');
    await dialog.click('section_daily_right', current =>
      Boolean(actionFrom(current, 'section_daily')) && !actionFrom(current, 'goal_harvest_wheat'));
    await dialog.click('section_daily', expandedDailyJournal);
    goal = await readDailyGoal(dialog);
    await dialog.clickExit(current => Boolean(actionFrom(current, 'daily_quests')));
    dialog.close();
  } finally {
    dialog.dispose();
  }

  const before = await readBalance(player, signal);
  const origin = await preparePhysicalGoal(player, server, goal, signal);
  const since = player.messageBuffer.length;
  await completePhysicalGoal(player, origin, goal, signal);
  await waitUntil(() => player.messageBuffer.slice(since).some(message => {
    const text = String(message).replace(/§./g, '');
    return /completed!/i.test(text) && /Reward:\s*\+\d/i.test(text);
  }), {
    signal, timeout: 15000, message: 'Real daily quest completion did not deliver its reward',
  });

  const after = before + goal.money;
  await waitForAssertion(async () => {
    assert.equal(await readBalance(player, signal), after, 'Balance delta must equal the native daily reward');
  }, { signal });

  await player.rejoin();
  const afterReconnect = await readBalance(player, signal);
  assert.equal(afterReconnect, after, 'Reconnect must not deliver the daily reward twice');

  const reopened = nativeDialog(player, signal);
  try {
    player.chat('/rank');
    await reopened.waitForAction('daily_quests');
    await reopened.click('daily_quests', expandedDailyJournal);
    await reopened.click('goal_' + goal.id, current =>
      /Completed\s*[—-]\s*all rewards credited/i.test(nativeText(current)));
    assert.match(reopened.text(), /Completed\s*[—-]\s*all rewards credited/i);
    await reopened.clickExit(expandedDailyJournal);
    await reopened.clickExit(current => Boolean(actionFrom(current, 'daily_quests')));
    reopened.close();
  } finally {
    reopened.dispose();
  }

  const finalBalance = await readBalance(player, signal);
  assert.equal(finalBalance, after, 'Reopening the completed daily quest must not duplicate money');
});
