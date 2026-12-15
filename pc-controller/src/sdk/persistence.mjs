import fs from 'node:fs/promises';
import path from 'node:path';

/**
 * Per-app JSON persistence store. Defaults to `apps/<appName>/data/state.json`
 * when an app directory is provided, or `pc-controller/data/<appName>.json` otherwise.
 */
export class AppPersistence {
  constructor(dataDir, appName = 'global', customFilePath = null) {
    this.dataDir = path.resolve(dataDir);
    this.appName = appName.replace(/[^a-zA-Z0-9._-]/g, '_');
    this.filePath = customFilePath
      ? path.resolve(customFilePath)
      : path.join(this.dataDir, `${this.appName}.json`);
  }

  async load(defaultValue = {}) {
    try {
      const raw = await fs.readFile(this.filePath, 'utf8');
      return JSON.parse(raw);
    } catch (err) {
      if (err.code === 'ENOENT') return defaultValue;
      throw err;
    }
  }

  async save(data) {
    await fs.mkdir(path.dirname(this.filePath), { recursive: true });
    await fs.writeFile(this.filePath, JSON.stringify(data, null, 2), 'utf8');
    return data;
  }

  async update(updater, defaultValue = {}) {
    const current = await this.load(defaultValue);
    const next = await updater(current);
    return this.save(next);
  }
}
