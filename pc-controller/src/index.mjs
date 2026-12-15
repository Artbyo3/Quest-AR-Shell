import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { AssetWatcher } from './server/asset-watcher.mjs';
import { BridgeServer } from './server/bridge-server.mjs';
import { AppHost } from './host/app-host.mjs';
import { ensureUserWorkspace, resolveWorkspacePaths } from './host/workspace.mjs';
import { startRepl } from './cli/repl.mjs';
import { runSelfTest } from './cli/selftest.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const pcRoot = path.resolve(__dirname, '..');
const repoRoot = path.resolve(pcRoot, '..');

const PORT = Number(process.env.QUEST_PORT || 8765);

const args = new Set(process.argv.slice(2));
const autoAppArg = process.argv.find((a) => a.startsWith('--app='));
const autoAppsArg = process.argv.find((a) => a.startsWith('--apps='));
const startupApps = autoAppsArg
  ? autoAppsArg.slice('--apps='.length).split(',').map((s) => s.trim()).filter(Boolean)
  : (autoAppArg ? [autoAppArg.slice('--app='.length).trim()].filter(Boolean) : []);

export async function createPlatform({
  port = PORT,
  enableRepl = true,
  workspaceDir = '',
  userAppsDir = '',
  dataDir = '',
  assetsDir = ''
} = {}) {
  const wsPaths = await ensureUserWorkspace(resolveWorkspacePaths({
    repoRoot,
    pcRoot,
    workspaceDir,
    userAppsDir,
    dataDir,
    assetsDir
  }));

  const assetWatcher = new AssetWatcher(wsPaths.assetsDir);
  await assetWatcher.start();

  const workspaceInfo = {
    mode: wsPaths.mode,
    workspaceDir: wsPaths.workspaceDir,
    builtinAppsDir: wsPaths.builtinAppsDir,
    userAppsDir: wsPaths.userAppsDir
  };

  const bridge = new BridgeServer({
    port,
    host: '0.0.0.0',
    assetsDir: wsPaths.assetsDir,
    appsDir: wsPaths.builtinAppsDir,
    userAppsDir: wsPaths.userAppsDir,
    workspaceInfo,
    assetWatcher
  });

  const appHost = new AppHost({
    appsDir: wsPaths.builtinAppsDir,
    userAppsDir: wsPaths.userAppsDir,
    dataDir: wsPaths.dataDir,
    assetsDir: wsPaths.assetsDir,
    bridge,
    assetWatcher
  });
  bridge.attachAppHost(appHost);

  bridge.on('quest.connected', ({ remote }) => {
    console.log(`\n[Quest] Connected from ${remote}`);
  });
  bridge.on('system.ready', async (info) => {
    console.log(`[Quest] Ready: ${info?.model || 'Quest 3'} (Android ${info?.androidRelease || '?'})`);
    const existing = appHost.listRunning().map((a) => a.name);
    const targets = existing.length > 0
      ? existing
      : (startupApps.length > 0 ? startupApps : (args.has('--headless') ? ['launcher'] : []));
    for (const targetApp of targets) {
      try {
        await appHost.start(targetApp);
        console.log(`[AppHost] Started "${targetApp}"`);
      } catch (err) {
        console.error(`[AppHost] Failed to start "${targetApp}": ${err.message}`);
      }
    }
  });
  bridge.on('quest.disconnected', () => {
    console.log('\n[Quest] Disconnected');
  });

  assetWatcher.on('asset.added', (asset) => {
    console.log(`\n[Assets] Added ${asset.path} (${asset.kind}) -> ${asset.url}`);
  });
  assetWatcher.on('asset.changed', (asset) => {
    console.log(`\n[Assets] Updated ${asset.path} (${asset.kind})`);
  });

  await bridge.start();
  console.log(`[PC Controller] Listening on http://0.0.0.0:${bridge.port}`);
  console.log(`[PC Controller] Quest WS: ws://localhost:${bridge.port}/ws/quest`);
  console.log(`[PC Controller] Watched assets: ${wsPaths.assetsDir}`);
  console.log(`[PC Controller] Built-in apps: ${wsPaths.builtinAppsDir}`);
  if (wsPaths.userAppsDir) {
    console.log(`[PC Controller] User apps workspace: ${wsPaths.userAppsDir}`);
  }

  let rl = null;
  if (enableRepl && process.stdin.isTTY) {
    rl = startRepl({ bridge, appHost, assetWatcher, dataDir: wsPaths.dataDir });
  }

  const shutdown = async () => {
    if (rl) rl.close();
    await appHost.stop();
    await bridge.stop();
    await assetWatcher.stop();
  };

  return { bridge, appHost, assetWatcher, dataDir: wsPaths.dataDir, workspace: wsPaths, shutdown };
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  const platform = await createPlatform({ enableRepl: !args.has('--selftest') && !args.has('--headless') });

  const onSig = async () => {
    console.log('\nShutting down...');
    await platform.shutdown();
    process.exit(0);
  };
  process.on('SIGINT', onSig);
  process.on('SIGTERM', onSig);

  if (args.has('--selftest')) {
    if (!platform.bridge.isQuestConnected()) {
      console.log('[selftest] Waiting up to 30s for Quest 3 shell to connect on ws://localhost:8765/ws/quest...');
      await new Promise((resolve, reject) => {
        const timer = setTimeout(() => reject(new Error('Timed out waiting for Quest 3 connection')), 30000);
        platform.bridge.once('system.ready', () => {
          clearTimeout(timer);
          resolve();
        });
      });
    }
    try {
      const res = await runSelfTest({
        bridge: platform.bridge,
        assetWatcher: platform.assetWatcher,
        dataDir: platform.dataDir
      });
      await platform.shutdown();
      process.exit(res.ok ? 0 : 1);
    } catch (err) {
      console.error('[selftest] FAILED:', err.message);
      await platform.shutdown();
      process.exit(1);
    }
  }
}
