import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { WebSocket } from 'ws';
import { createPlatform } from '../src/index.mjs';

async function run() {
  const port = 18765;
  const platform = await createPlatform({ port, enableRepl: false });

  try {
    // 1. Check REST status & apps & assets endpoints
    const statusRes = await fetch(`http://localhost:${port}/api/status`);
    assert.equal(statusRes.status, 200);
    const statusJson = await statusRes.json();
    assert.equal(statusJson.ok, true);
    assert.equal(statusJson.questConnected, false);

    const appsRes = await fetch(`http://localhost:${port}/api/apps`);
    const appsJson = await appsRes.json();
    assert.equal(appsJson.ok, true);
    assert.ok(appsJson.apps.some((a) => a.name === 'launcher'));
    assert.ok(appsJson.apps.some((a) => a.name === 'windows-desktop'));

    const worldRes = await fetch(`http://localhost:${port}/api/world/status`);
    assert.equal(worldRes.status, 200);
    const worldJson = await worldRes.json();
    assert.equal(worldJson.ok, true);

    // 1b. Check per-app binary asset upload endpoint + launcher & windows-desktop static hosting
    const uploadBytes = Buffer.from([0x67, 0x6c, 0x54, 0x46, 2, 0, 0, 0, 12, 0, 0, 0]);
    const upRes = await fetch(`http://localhost:${port}/api/apps/launcher/assets/upload?path=smoke-check.glb`, {
      method: 'POST',
      body: uploadBytes
    });
    assert.equal(upRes.status, 200);
    const upJson = await upRes.json();
    assert.equal(upJson.ok, true);
    assert.equal(upJson.bytes, uploadBytes.length);
    const fetchedGlb = await fetch(upJson.url);
    assert.equal(fetchedGlb.status, 200);
    const tsFile = path.resolve(path.dirname(new URL(import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, '$1')), '../../apps/launcher/assets/smoke-check.glb');
    await fs.rm(tsFile, { force: true });
    await fs.rmdir(path.dirname(tsFile)).catch(() => {});

    const launcherHtmlRes = await fetch(`http://localhost:${port}/apps/launcher/panel.html`);
    assert.equal(launcherHtmlRes.status, 200);
    const deskBarRes = await fetch(`http://localhost:${port}/apps/windows-desktop/desktop-bar.html`);
    assert.equal(deskBarRes.status, 200);

    // 2. Connect a mock Quest shell WebSocket client
    const questWs = new WebSocket(`ws://localhost:${port}/ws/quest`);
    await new Promise((resolve, reject) => {
      questWs.once('open', resolve);
      questWs.once('error', reject);
    });

    const receivedCommands = [];
    questWs.on('message', (data, isBinary) => {
      if (isBinary) return;
      const msg = JSON.parse(data.toString('utf8'));
      if (msg.type === 'cmd') {
        receivedCommands.push(msg);
        let respData = { ok: true };
        if (msg.action === 'system.info') {
          respData = { model: 'Mock Quest 3', androidRelease: '14', batteryLevel: 88, capabilities: { passthrough: true } };
        } else if (msg.action === 'anchor.create') {
          respData = { id: 'anc-mock-1', persistenceMode: 'hardware' };
        } else if (msg.action === 'room.query') {
          respData = { rooms: [{ id: 'room-1' }], anchors: [] };
        }
        questWs.send(JSON.stringify({ v: 1, type: 'res', id: msg.id, ok: true, data: respData, error: null }));
      }
    });

    // Send system.ready event
    questWs.send(JSON.stringify({
      v: 1,
      type: 'evt',
      event: 'system.ready',
      ts: Date.now(),
      data: { model: 'Mock Quest 3', androidRelease: '14', capabilities: { passthrough: true } }
    }));

    // Wait briefly for system.ready processing
    await new Promise((r) => setTimeout(r, 100));

    // 3. Test POST /api/cmd
    const cmdRes = await fetch(`http://localhost:${port}/api/cmd`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ action: 'env.setPassthrough', params: { enabled: true } })
    });
    const cmdJson = await cmdRes.json();
    assert.equal(cmdJson.ok, true);
    assert.ok(receivedCommands.some((c) => c.action === 'env.setPassthrough'));

    // 4. Test binary camera frame ingestion -> /api/camera/latest.jpg
    const fakeJpeg = Buffer.from([0xff, 0xd8, 0xff, 0xd9]);
    const header = Buffer.alloc(9);
    header.writeUInt8(0x02, 0);
    header.writeBigUInt64BE(BigInt(Date.now()), 1);
    questWs.send(Buffer.concat([header, fakeJpeg]));

    await new Promise((r) => setTimeout(r, 80));
    const camRes = await fetch(`http://localhost:${port}/api/camera/latest.jpg`);
    assert.equal(camRes.status, 200);
    const camBuf = Buffer.from(await camRes.arrayBuffer());
    assert.deepEqual(camBuf, fakeJpeg);

    // 4b. Test Native Video WS + Multi-Monitor DesktopBridge status + video.list / video.update dispatch
    const nativeWs = new WebSocket(`ws://localhost:${port}/ws/native-video?monitor=1&width=1280&height=720&fps=60&bitrate=8`);
    await new Promise((resolve, reject) => {
      nativeWs.once('open', resolve);
      nativeWs.once('error', reject);
    });
    nativeWs.send(JSON.stringify({ type: 'mouse.move', x: 0.42, y: 0.61, monitorIndex: 1 }));
    await new Promise((r) => setTimeout(r, 80));

    const deskRes = await fetch(`http://localhost:${port}/api/desktop/status`);
    assert.equal(deskRes.status, 200);
    const deskJson = await deskRes.json();
    assert.equal(deskJson.ok, true);
    assert.ok(deskJson.nativeClients >= 1, 'Expected >=1 native client tracked');
    assert.ok(Array.isArray(deskJson.streams), 'Expected streams array');
    assert.ok(deskJson.streams.some((s) => s.monitorIndex === 1), 'Expected stream for monitorIndex=1');
    assert.equal(typeof deskJson.virtualDisplayDriver?.installed, 'boolean');

    const vListRes = await fetch(`http://localhost:${port}/api/cmd`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ action: 'video.list', params: {} })
    });
    assert.equal(vListRes.status, 200);
    assert.ok(receivedCommands.some((c) => c.action === 'video.list'));

    const vUpdRes = await fetch(`http://localhost:${port}/api/cmd`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ action: 'video.update', params: { id: 'win-screen-0', monitorIndex: 1 } })
    });
    assert.equal(vUpdRes.status, 200);
    assert.ok(receivedCommands.some((c) => c.action === 'video.update' && c.params?.monitorIndex === 1));

    nativeWs.close();
    await new Promise((r) => setTimeout(r, 60));

    // 4c. Test QuestSdk.appUrl preserves query strings and resolves live HTTP 200
    const { QuestSdk } = await import('../src/sdk/quest-sdk.mjs');
    const sdkProbe = new QuestSdk({ bridge: platform.bridge, dataDir: os.tmpdir(), appName: 'windows-desktop' });
    const barUrl = sdkProbe.appUrl('desktop-bar.html?screenId=win-screen-0&monitor=0&audio=1&primary=1');
    assert.ok(barUrl.includes('desktop-bar.html?screenId=win-screen-0&monitor=0&audio=1&primary=1'), `Expected unencoded query string in ${barUrl}`);
    const barRes = await fetch(barUrl);
    assert.equal(barRes.status, 200, 'Expected desktop-bar.html with query params to return 200');

    // 5. Test AppHost multi-app start/reload/stop with launcher
    await platform.appHost.start('launcher');
    assert.ok(platform.appHost.listRunning().some((a) => a.name === 'launcher'));
    await platform.appHost.reload('launcher');
    assert.ok(platform.appHost.listRunning().some((a) => a.name === 'launcher'));
    await platform.appHost.stop('launcher');
    assert.equal(platform.appHost.listRunning().length, 0);

    // 6. Test AppPersistence
    const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), 'quest-smoke-'));
    const { AppPersistence } = await import('../src/sdk/persistence.mjs');
    const store = new AppPersistence(tmpDir, 'smoke');
    await store.save({ count: 3 });
    assert.deepEqual(await store.load(), { count: 3 });
    await fs.rm(tmpDir, { recursive: true, force: true });

    questWs.close();
    console.log('ALL PC-CONTROLLER SMOKE TESTS PASSED');
  } finally {
    await platform.shutdown();
  }
}

run().catch((err) => {
  console.error(err);
  process.exit(1);
});
