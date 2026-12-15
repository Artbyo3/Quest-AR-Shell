import fs from 'node:fs/promises';
import path from 'node:path';
import { EventEmitter } from 'node:events';
import chokidar from 'chokidar';

const ASSET_EXT_TYPES = new Map([
  ['.glb', 'model'],
  ['.gltf', 'model'],
  ['.png', 'image'],
  ['.jpg', 'image'],
  ['.jpeg', 'image'],
  ['.webp', 'image'],
  ['.mp4', 'video'],
  ['.webm', 'video'],
  ['.mkv', 'video'],
  ['.mp3', 'audio'],
  ['.wav', 'audio'],
  ['.ogg', 'audio'],
  ['.m4a', 'audio']
]);

/**
 * Watches pc-controller/assets/ for runtime models, textures, audio, and video.
 */
export class AssetWatcher extends EventEmitter {
  constructor(assetsDir) {
    super();
    this.assetsDir = path.resolve(assetsDir);
    this.assets = new Map();
    this.watcher = null;
  }

  async start() {
    await fs.mkdir(this.assetsDir, { recursive: true });
    await this.scanAll();

    this.watcher = chokidar.watch(this.assetsDir, {
      ignoreInitial: true,
      awaitWriteFinish: { stabilityThreshold: 300, pollInterval: 100 }
    });

    this.watcher.on('add', (filePath) => this.#handleChange('asset.added', filePath));
    this.watcher.on('change', (filePath) => this.#handleChange('asset.changed', filePath));
    this.watcher.on('unlink', (filePath) => this.#handleDelete(filePath));
  }

  async stop() {
    if (this.watcher) {
      await this.watcher.close();
      this.watcher = null;
    }
  }

  async scanAll() {
    this.assets.clear();
    const walk = async (dir) => {
      const entries = await fs.readdir(dir, { withFileTypes: true });
      for (const entry of entries) {
        const full = path.join(dir, entry.name);
        if (entry.isDirectory()) {
          await walk(full);
        } else if (entry.isFile()) {
          await this.#recordFile(full);
        }
      }
    };
    await walk(this.assetsDir);
    return this.list();
  }

  list() {
    return Array.from(this.assets.values()).sort((a, b) => a.path.localeCompare(b.path));
  }

  async #recordFile(filePath) {
    const rel = path.relative(this.assetsDir, filePath).replace(/\\/g, '/');
    const ext = path.extname(filePath).toLowerCase();
    const kind = ASSET_EXT_TYPES.get(ext) || 'other';
    try {
      const stat = await fs.stat(filePath);
      const info = {
        path: rel,
        name: path.basename(filePath),
        ext,
        kind,
        size: stat.size,
        mtimeMs: stat.mtimeMs,
        url: `/assets/${rel.split('/').map(encodeURIComponent).join('/')}`
      };
      this.assets.set(rel, info);
      return info;
    } catch {
      return null;
    }
  }

  async #handleChange(eventName, filePath) {
    const info = await this.#recordFile(filePath);
    if (info) {
      this.emit(eventName, info);
      this.emit('change', { event: eventName, asset: info });
    }
  }

  #handleDelete(filePath) {
    const rel = path.relative(this.assetsDir, filePath).replace(/\\/g, '/');
    const prev = this.assets.get(rel);
    this.assets.delete(rel);
    if (prev) {
      this.emit('asset.removed', prev);
      this.emit('change', { event: 'asset.removed', asset: prev });
    }
  }
}
