import { EventEmitter } from 'node:events';
import fsp from 'node:fs/promises';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { WorldBus } from '../kernel/world-bus.mjs';
import { ResourceBroker } from '../kernel/resource-broker.mjs';
import { QuestSdk } from '../sdk/quest-sdk.mjs';

/**
 * Multi-app Micro-Kernel runtime host under `apps/<name>/`.
 * Manages isolated concurrent app capsules, per-app ID scoping,
 * shared hardware brokering, and decoupled `WorldBus` interaction.
 */
export class AppHost extends EventEmitter {
  constructor({ appsDir, userAppsDir = null, dataDir, assetsDir = null, bridge, assetWatcher }) {
    super();
    this.appsDir = path.resolve(appsDir);
    this.userAppsDir = userAppsDir ? path.resolve(userAppsDir) : null;
    if (this.userAppsDir === this.appsDir) {
      this.userAppsDir = null;
    }
    this.dataDir = path.resolve(dataDir);
    this.assetsDir = assetsDir ? path.resolve(assetsDir) : null;
    this.bridge = bridge;
    this.assetWatcher = assetWatcher;

    this.worldBus = new WorldBus();
    this.broker = new ResourceBroker({ bridge });
    this.worldBus.attachBridge(bridge);
    this.kernel = { worldBus: this.worldBus, broker: this.broker };

    // appName -> { name, appDir, source, manifest, mod, sdk, startedAt }
    this.runningApps = new Map();
  }

  get activeAppName() {
    const names = [...this.runningApps.keys()];
    if (names.length === 0) return null;
    const nonLauncher = names.filter((n) => n !== 'launcher');
    return nonLauncher.length > 0 ? nonLauncher[nonLauncher.length - 1] : names[names.length - 1];
  }

  async #readManifest(appDir, appName, mod = null) {
    const fallback = {
      name: appName,
      title: mod?.meta?.title || appName,
      description: mod?.meta?.description || '',
      category: 'app',
      system: false,
      osRequirements: [],
      tags: [],
      topics: { emits: [], listens: [] }
    };
    try {
      const raw = await fsp.readFile(path.join(appDir, 'manifest.json'), 'utf8');
      const parsed = JSON.parse(raw);
      return {
        ...fallback,
        ...parsed,
        name: appName,
        osRequirements: Array.isArray(parsed.osRequirements) ? parsed.osRequirements : [],
        tags: Array.isArray(parsed.tags) ? parsed.tags : []
      };
    } catch {
      return fallback;
    }
  }

  async resolveAppDir(appName) {
    if (!appName || typeof appName !== 'string' || /[/\\]|\.\./.test(appName)) {
      return null;
    }
    const roots = this.userAppsDir
      ? [{ dir: this.userAppsDir, source: 'user' }, { dir: this.appsDir, source: 'builtin' }]
      : [{ dir: this.appsDir, source: 'builtin' }];
    for (const { dir, source } of roots) {
      const appDir = path.join(dir, appName);
      const appFile = path.join(appDir, 'app.mjs');
      try {
        await fsp.access(appFile);
        return { appDir, appFile, source };
      } catch {
        // continue
      }
    }
    return null;
  }

  async #scanAppsRoot(rootDir, source, byName) {
    await fsp.mkdir(rootDir, { recursive: true });
    const entries = await fsp.readdir(rootDir, { withFileTypes: true });
    for (const entry of entries) {
      if (!entry.isDirectory() || entry.name.startsWith('_') || entry.name.startsWith('.')) continue;
      const appDir = path.join(rootDir, entry.name);
      const appFile = path.join(appDir, 'app.mjs');
      try {
        await fsp.access(appFile);
        const manifest = await this.#readManifest(appDir, entry.name);
        byName.set(entry.name, {
          name: entry.name,
          entry: appFile,
          appDir,
          source,
          running: this.runningApps.has(entry.name),
          ...manifest
        });
      } catch {
        // skip directories without app.mjs
      }
    }
  }

  async listApps() {
    const byName = new Map();
    await this.#scanAppsRoot(this.appsDir, 'builtin', byName);
    if (this.userAppsDir) {
      await this.#scanAppsRoot(this.userAppsDir, 'user', byName);
    }
    return [...byName.values()].sort((a, b) => {
      if (Boolean(a.system) !== Boolean(b.system)) return a.system ? -1 : 1;
      return a.name.localeCompare(b.name);
    });
  }

  listRunning() {
    const list = [];
    for (const entry of this.runningApps.values()) {
      list.push({
        name: entry.name,
        title: entry.manifest.title,
        category: entry.manifest.category,
        system: Boolean(entry.manifest.system),
        startedAt: entry.startedAt,
        counts: entry.sdk.getOwnedCounts(),
        manifest: entry.manifest
      });
    }
    return list;
  }

  async start(appName, { exclusive = false } = {}) {
    const resolved = await this.resolveAppDir(appName);
    if (!resolved) {
      const err = new Error(`App "${appName}" not found`);
      err.code = 'ENOENT';
      throw err;
    }
    const { appDir, appFile, source } = resolved;

    if (exclusive) {
      for (const existing of [...this.runningApps.keys()]) {
        if (existing !== appName && existing !== 'launcher') {
          await this.stop(existing);
        }
      }
    } else if (this.runningApps.has(appName)) {
      await this.stop(appName);
    }

    const modUrl = `${pathToFileURL(appFile).href}?t=${Date.now()}`;
    const mod = await import(modUrl);
    if (typeof mod.start !== 'function') {
      throw new Error(`App "${appName}" does not export a start(sdk, ctx) function`);
    }

    const manifest = await this.#readManifest(appDir, appName, mod);
    const persistenceFile = (source === 'builtin' && this.userAppsDir)
      ? path.join(this.dataDir, `${appName}.json`)
      : path.join(appDir, 'data', 'state.json');

    const sdk = new QuestSdk({
      bridge: this.bridge,
      assetWatcher: this.assetWatcher,
      dataDir: this.dataDir,
      assetsDir: this.assetsDir,
      appName,
      appDir,
      persistenceFile,
      kernel: this.kernel,
      scoped: true
    });

    const record = {
      name: appName,
      appDir,
      source,
      manifest,
      mod,
      sdk,
      startedAt: Date.now()
    };
    this.runningApps.set(appName, record);

    try {
      await mod.start(sdk, { appName, appDir, manifest, bridge: this.bridge, appHost: this });
    } catch (err) {
      this.runningApps.delete(appName);
      await sdk.cleanupOwned().catch(() => {});
      this.emit('apps.changed', this.listRunning());
      throw err;
    }

    this.emit('apps.changed', this.listRunning());
    return appName;
  }

  async reload(appName = null) {
    const target = appName || this.activeAppName;
    if (!target) {
      throw new Error('No active app to reload');
    }
    await this.start(target);
    return target;
  }

  async stop(appName = null) {
    if (!appName) {
      for (const name of [...this.runningApps.keys()]) {
        await this.stop(name);
      }
      return;
    }

    const record = this.runningApps.get(appName);
    if (!record) return;
    this.runningApps.delete(appName);

    try {
      if (typeof record.mod?.stop === 'function') {
        await record.mod.stop(record.sdk);
      }
    } catch (err) {
      console.error(`[AppHost] Error in ${appName}.stop():`, err.message);
    } finally {
      await record.sdk.cleanupOwned().catch(() => {});
    }

    this.emit('apps.changed', this.listRunning());
  }
}
