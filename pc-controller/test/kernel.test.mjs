import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { WebSocket } from 'ws';
import { createPlatform } from '../src/index.mjs';
import { AppHost } from '../src/host/app-host.mjs';

async function writeCapsule(appsDir, name, manifest, code) {
  const dir = path.join(appsDir, name);
  await fs.mkdir(dir, { recursive: true });
  await fs.writeFile(path.join(dir, 'manifest.json'), JSON.stringify({
    name,
    title: name,
    description: `${name} test capsule`,
    tags: [],
    topics: { emits: [], listens: [] },
    ...manifest
  }, null, 2));
  await fs.writeFile(path.join(dir, 'app.mjs'), code, 'utf8');
}

async function run() {
  const port = 18767;
  const platform = await createPlatform({ port, enableRepl: false });
  const tmpRoot = await fs.mkdtemp(path.join(os.tmpdir(), 'quest-kernel-test-'));
  const tmpAppsDir = path.join(tmpRoot, 'apps');
  const tmpDataDir = path.join(tmpRoot, 'data');
  await fs.mkdir(tmpAppsDir, { recursive: true });
  await fs.mkdir(tmpDataDir, { recursive: true });

  const commandLog = [];
  let roomQueryCount = 0;

  try {
    // 1. Connect mock Quest WS that records all commands in order
    const questWs = new WebSocket(`ws://localhost:${port}/ws/quest`);
    await new Promise((resolve, reject) => {
      questWs.once('open', resolve);
      questWs.once('error', reject);
    });

    questWs.on('message', (data, isBinary) => {
      if (isBinary) return;
      const msg = JSON.parse(data.toString('utf8'));
      if (msg.type === 'cmd') {
        commandLog.push({ action: msg.action, params: msg.params || {} });
        let respData = { ok: true };
        if (msg.action === 'room.load' || msg.action === 'room.query' || msg.action === 'room.scan') {
          roomQueryCount++;
          respData = {
            rooms: [{ id: 'room-1', bounds: { width: 4, depth: 4, height: 2.6 } }],
            anchors: [
              { id: 'wall-n', label: 'wall', position: [0, 1.3, 2], size: [4, 2.6, 0.1] }
            ]
          };
        } else if (msg.action === 'system.info') {
          respData = { model: 'Mock Quest 3', capabilities: { passthrough: true } };
        }
        questWs.send(JSON.stringify({ v: 1, type: 'res', id: msg.id, ok: true, data: respData, error: null }));
      }
    });

    questWs.send(JSON.stringify({
      v: 1,
      type: 'evt',
      event: 'system.ready',
      ts: Date.now(),
      data: { model: 'Mock Quest 3', capabilities: { passthrough: true } }
    }));
    await new Promise((r) => setTimeout(r, 80));

    // 2. Create two isolated test capsules: `solar-system` and `meteor`
    await writeCapsule(
      tmpAppsDir,
      'solar-system',
      {
        tags: ['space'],
        topics: { emits: ['solar.orbitShift'], listens: [] }
      },
      `
      export const impacts = [];
      export const panelMessages = [];
      export let lastSdk = null;
      export async function start(sdk) {
        lastSdk = sdk;
        await sdk.room.load();
        await sdk.telemetry.configure({ rateHz: 30, hands: true });
        await sdk.env.setPassthrough(false);
        await sdk.physics.configure({ gravity: [0, 0, 0] });
        await sdk.entity.spawn({
          id: 'mars',
          primitive: 'sphere',
          pose: { position: [0, 1.2, 1.5] },
          tags: ['planet', 'gravity-well'],
          mass: 10
        });
        await sdk.entity.spawn({ id: 'main', primitive: 'cube', pose: { position: [1, 1, 1] } });
        await sdk.panel.create({ id: 'main', url: 'http://localhost:${port}/api/status', width: 0.4, height: 0.3 });
        sdk.on('panel.message', (evt) => panelMessages.push(evt));
        sdk.world.onImpact((evt) => impacts.push(evt));
        sdk.world.setState('space.gravity', 0.25);
        await sdk.persistence.save({ planets: 1 });
      }
      export async function stop(sdk) {}
      `
    );

    await writeCapsule(
      tmpAppsDir,
      'meteor',
      {
        tags: ['projectile'],
        topics: { emits: ['meteor.spawned'], listens: ['solar.orbitShift'] }
      },
      `
      export const impacts = [];
      export const panelMessages = [];
      export const topicEvents = [];
      export let queriedWells = [];
      export let lastSdk = null;
      export async function start(sdk) {
        lastSdk = sdk;
        await sdk.room.load();
        await sdk.telemetry.configure({ rateHz: 90, hands: true, joints: true });
        await sdk.env.setDepthMode('occlusion');
        await sdk.sensors.start({ imu: true });
        await sdk.mic.start({ rateHz: 16000 });
        await sdk.env.setSkybox({ enabled: true, preset: 'nebula' });
        await sdk.physics.configure({ gravity: [0, -1.62, 0] });
        await sdk.entity.spawn({
          id: 'rock-1',
          primitive: 'sphere',
          pose: { position: [0, 1.2, 1.0] },
          tags: ['heat-source', 'projectile'],
          mass: 2
        });
        await sdk.entity.spawn({ id: 'main', primitive: 'sphere', pose: { position: [-1, 1, 1] } });
        await sdk.panel.create({ id: 'main', url: 'http://localhost:${port}/api/status', width: 0.4, height: 0.3 });
        sdk.on('panel.message', (evt) => panelMessages.push(evt));
        sdk.world.onImpact((evt) => impacts.push(evt));
        sdk.world.on('solar.orbitShift', (payload, env) => topicEvents.push({ payload, env }));
        queriedWells = sdk.world.query({ tag: 'gravity-well' });
        sdk.world.emit('meteor.spawned', { id: 'rock-1' });
        await sdk.persistence.save({ thrown: 42 });
      }
      export async function stop(sdk) {}
      `
    );

    const host = new AppHost({
      appsDir: tmpAppsDir,
      dataDir: tmpDataDir,
      bridge: platform.bridge,
      assetWatcher: platform.assetWatcher
    });

    // Launch both concurrently
    await host.start('solar-system');
    await host.start('meteor');

    assert.deepEqual(host.listRunning().map((a) => a.name).sort(), ['meteor', 'solar-system'], 'Both apps run simultaneously');

    // Verify ID scoping in outgoing commands (no collision on 'main')
    const spawns = commandLog.filter((c) => c.action === 'entity.spawn').map((c) => c.params.id);
    assert.ok(spawns.includes('solar-system:mars'), 'Expected prefixed solar-system:mars');
    assert.ok(spawns.includes('solar-system:main'), 'Expected prefixed solar-system:main');
    assert.ok(spawns.includes('meteor:rock-1'), 'Expected prefixed meteor:rock-1');
    assert.ok(spawns.includes('meteor:main'), 'Expected prefixed meteor:main');

    const panels = commandLog.filter((c) => c.action === 'panel.create').map((c) => c.params.id);
    assert.ok(panels.includes('solar-system:main'));
    assert.ok(panels.includes('meteor:main'));

    // Verify room scan caching across apps (only 1 room query sent to Quest)
    assert.equal(roomQueryCount, 1, `Expected room.load() to cache across apps (got ${roomQueryCount} RPCs)`);

    // Verify telemetry merge upgraded to max(30, 90) = 90 Hz
    const telemetryRates = commandLog.filter((c) => c.action === 'telemetry.configure').map((c) => c.params.rateHz);
    assert.deepEqual(telemetryRates, [30, 90], 'Expected merged telemetry escalation 30 -> 90 Hz');

    // Verify scoped panel.message routing + unprefixing
    const solarEntry = host.runningApps.get('solar-system');
    const meteorEntry = host.runningApps.get('meteor');
    questWs.send(JSON.stringify({
      v: 1,
      type: 'evt',
      event: 'panel.message',
      ts: Date.now(),
      data: { panelId: 'meteor:main', payload: { action: 'launch' } }
    }));
    await new Promise((r) => setTimeout(r, 60));
    assert.equal(meteorEntry.mod.panelMessages.length, 1, 'Expected meteor to receive its own panel message');
    assert.equal(meteorEntry.mod.panelMessages[0].panelId, 'main', 'Expected panelId unprefixed to local id');
    assert.equal(solarEntry.mod.panelMessages.length, 0, 'Expected solar-system NOT to receive meteor panel message');

    // Verify WorldBus spatial query + shared state + pub/sub
    assert.equal(meteorEntry.mod.queriedWells.length, 1);
    assert.equal(meteorEntry.mod.queriedWells[0].id, 'solar-system:mars');
    assert.equal(meteorEntry.mod.queriedWells[0].ownerApp, 'solar-system');
    assert.equal(meteorEntry.mod.lastSdk.world.getState('space.gravity'), 0.25);

    solarEntry.mod.lastSdk.world.emit('solar.orbitShift', { planet: 'mars', delta: 0.4 });
    assert.equal(meteorEntry.mod.topicEvents.length, 1);
    assert.equal(meteorEntry.mod.topicEvents[0].payload.planet, 'mars');
    assert.equal(meteorEntry.mod.topicEvents[0].env.sourceApp, 'solar-system');

    // Verify physics.collision -> world.impact cross-app routing
    questWs.send(JSON.stringify({
      v: 1,
      type: 'evt',
      event: 'physics.collision',
      ts: Date.now(),
      data: {
        id: 'meteor:rock-1',
        collidedId: 'solar-system:mars',
        position: [0.1, 1.2, 1.4],
        normal: [0, 0, -1],
        impulse: 4.75
      }
    }));
    await new Promise((r) => setTimeout(r, 60));

    assert.equal(meteorEntry.mod.impacts.length, 1, 'Expected meteor to receive world.impact');
    assert.equal(solarEntry.mod.impacts.length, 1, 'Expected solar-system to receive world.impact');
    assert.equal(meteorEntry.mod.impacts[0].otherApp, 'solar-system');
    assert.ok(meteorEntry.mod.impacts[0].otherTags.includes('gravity-well'));
    assert.equal(meteorEntry.mod.impacts[0].impulse, 4.75);
    assert.deepEqual(meteorEntry.mod.impacts[0].point, [0.1, 1.2, 1.4]);
    assert.equal(solarEntry.mod.impacts[0].otherApp, 'meteor');
    assert.ok(solarEntry.mod.impacts[0].otherTags.includes('heat-source'));

    // Verify per-app persistence lives cleanly inside each app's own data/state.json
    const solarSaved = JSON.parse(await fs.readFile(path.join(tmpAppsDir, 'solar-system', 'data', 'state.json'), 'utf8'));
    const meteorSaved = JSON.parse(await fs.readFile(path.join(tmpAppsDir, 'meteor', 'data', 'state.json'), 'utf8'));
    assert.deepEqual(solarSaved, { planets: 1 });
    assert.deepEqual(meteorSaved, { thrown: 42 });

    // 3. Stop ONLY `meteor` -> destroy only meteor resources, step down hardware sensors/rate, restore env
    const cmdIndexBeforeStop = commandLog.length;
    await host.stop('meteor');

    assert.deepEqual(host.listRunning().map((a) => a.name), ['solar-system'], 'Expected solar-system to stay running');

    const postStopCmds = commandLog.slice(cmdIndexBeforeStop);
    const destroyedEntities = postStopCmds.filter((c) => c.action === 'entity.destroy').map((c) => c.params.id);
    const destroyedPanels = postStopCmds.filter((c) => c.action === 'panel.destroy').map((c) => c.params.id);

    assert.ok(destroyedEntities.includes('meteor:rock-1'));
    assert.ok(destroyedEntities.includes('meteor:main'));
    assert.ok(!destroyedEntities.some((id) => id.startsWith('solar-system:')), 'Must NOT destroy solar-system entities');
    assert.ok(destroyedPanels.includes('meteor:main'));
    assert.ok(!destroyedPanels.includes('solar-system:main'), 'Must NOT destroy solar-system panels');

    // ResourceBroker ref-count & stack restoration checks
    assert.ok(postStopCmds.some((c) => c.action === 'telemetry.configure' && c.params.rateHz === 30), 'Expected telemetry step-down to 30 Hz');
    assert.ok(postStopCmds.some((c) => c.action === 'env.setDepthMode' && c.params.mode === 'off'), 'Expected depth mode reset to off');
    assert.ok(postStopCmds.some((c) => c.action === 'sensors.stop'), 'Expected IMU sensors stopped at 0 refs');
    assert.ok(postStopCmds.some((c) => c.action === 'mic.stop'), 'Expected mic stopped at 0 refs');
    assert.ok(postStopCmds.some((c) => c.action === 'env.setSkybox' && c.params.clear === true), 'Expected skybox cleared on stop');
    assert.ok(
      postStopCmds.some((c) => c.action === 'physics.configure' && Array.isArray(c.params.gravity) && c.params.gravity[1] === 0),
      'Expected gravity restored to solar-system [0,0,0]'
    );

    // Stop remaining app -> everything tears down cleanly
    await host.stop('solar-system');
    assert.equal(host.listRunning().length, 0);
    assert.equal(host.worldBus.getSnapshot().objects.length, 0);
    const usage = host.broker.getUsage();
    assert.equal(usage.panelsUsed, 0);
    assert.equal(usage.entitiesUsed, 0);
    assert.equal(usage.depthMode, 'off');
    assert.equal(usage.sensorsActive, false);
    assert.equal(usage.micLeases, 0);
    assert.deepEqual(usage.envOwners, []);

    // 4. Verify real built-in `launcher` + `windows-desktop` coexist simultaneously
    await platform.appHost.start('launcher');
    await platform.appHost.start('windows-desktop');
    assert.deepEqual(platform.appHost.listRunning().map((a) => a.name).sort(), ['launcher', 'windows-desktop']);
    await platform.appHost.stop();
    assert.equal(platform.appHost.listRunning().length, 0);

    questWs.close();

    // 5. Verify Split Workspace mode (read-only built-in apps vs user-editable workspace)
    await testSplitWorkspace(tmpRoot);

    console.log('ALL KERNEL MULTI-APP TESTS PASSED');
  } finally {
    await platform.shutdown();
    await fs.rm(tmpRoot, { recursive: true, force: true }).catch(() => {});
  }
}

async function testSplitWorkspace(tmpRoot) {
  const splitWsDir = path.join(tmpRoot, 'split-ws');
  const splitDataDir = path.join(tmpRoot, 'split-data');
  const splitPort = 18768;

  const splitPlatform = await createPlatform({
    port: splitPort,
    enableRepl: false,
    workspaceDir: splitWsDir,
    dataDir: splitDataDir
  });

  const splitQuestWs = new WebSocket(`ws://localhost:${splitPort}/ws/quest`);
  await new Promise((resolve, reject) => {
    splitQuestWs.once('open', resolve);
    splitQuestWs.once('error', reject);
  });
  splitQuestWs.on('message', (data, isBinary) => {
    if (isBinary) return;
    const msg = JSON.parse(data.toString('utf8'));
    if (msg.type === 'cmd') {
      splitQuestWs.send(JSON.stringify({ v: 1, type: 'res', id: msg.id, ok: true, data: { ok: true }, error: null }));
    }
  });
  splitQuestWs.send(JSON.stringify({
    v: 1,
    type: 'evt',
    event: 'system.ready',
    ts: Date.now(),
    data: { model: 'Mock Quest 3', capabilities: { passthrough: true } }
  }));
  await new Promise((r) => setTimeout(r, 60));

  try {
    await fs.access(path.join(splitWsDir, 'APP_CONTRACT.md'));
    await fs.access(path.join(splitWsDir, 'AGENTS.md'));
    await fs.access(path.join(splitWsDir, 'CLAUDE.md'));
    await fs.access(path.join(splitWsDir, 'apps', '_template', 'app.mjs'));

    const userClockDir = path.join(splitWsDir, 'apps', 'user-clock');
    await writeCapsule(
      path.join(splitWsDir, 'apps'),
      'user-clock',
      { tags: ['clock'] },
      `
      export async function start(sdk) {
        await sdk.persistence.save({ alarm: true });
      }
      export async function stop() {}
      `
    );
    await fs.writeFile(path.join(userClockDir, 'panel.html'), '<h1>User Clock</h1>', 'utf8');

    const appsRes = await fetch(`http://localhost:${splitPort}/api/apps`);
    assert.equal(appsRes.status, 200);
    const appsJson = await appsRes.json();
    assert.equal(appsJson.workspace?.mode, 'split');
    const launcherEntry = appsJson.apps.find((a) => a.name === 'launcher');
    const clockEntry = appsJson.apps.find((a) => a.name === 'user-clock');
    assert.equal(launcherEntry?.source, 'builtin');
    assert.equal(clockEntry?.source, 'user');

    const htmlRes = await fetch(`http://localhost:${splitPort}/apps/user-clock/panel.html`);
    assert.equal(htmlRes.status, 200);
    assert.ok((await htmlRes.text()).includes('User Clock'));

    await splitPlatform.appHost.start('launcher');
    await splitPlatform.appHost.start('user-clock');
    assert.deepEqual(splitPlatform.appHost.listRunning().map((a) => a.name).sort(), ['launcher', 'user-clock']);

    const clockState = JSON.parse(await fs.readFile(path.join(userClockDir, 'data', 'state.json'), 'utf8'));
    assert.deepEqual(clockState, { alarm: true });

    const launcherSdk = splitPlatform.appHost.runningApps.get('launcher').sdk;
    assert.equal(launcherSdk.persistence.filePath, path.join(splitDataDir, 'launcher.json'));
  } finally {
    splitQuestWs.close();
    await splitPlatform.shutdown();
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
