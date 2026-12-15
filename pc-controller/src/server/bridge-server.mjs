import http from 'node:http';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import { EventEmitter } from 'node:events';
import { WebSocketServer, WebSocket } from 'ws';
import { DesktopBridge } from './desktop-bridge.mjs';
import { getLocalIpv4Addresses, LanDiscoveryBroadcaster } from './discovery.mjs';

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.htm': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.glb': 'model/gltf-binary',
  '.gltf': 'model/gltf+json',
  '.bin': 'application/octet-stream',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.webp': 'image/webp',
  '.svg': 'image/svg+xml',
  '.mp4': 'video/mp4',
  '.webm': 'video/webm',
  '.mkv': 'video/x-matroska',
  '.mp3': 'audio/mpeg',
  '.wav': 'audio/wav',
  '.ogg': 'audio/ogg',
  '.m4a': 'audio/mp4',
  '.txt': 'text/plain; charset=utf-8'
};

export const STREAM_TYPE_MIC_PCM = 0x01;
export const STREAM_TYPE_CAMERA_JPEG = 0x02;

/**
 * Single-port HTTP + WebSocket server bridging Quest 3 shell, PC assets, apps, and external controllers.
 */
export class BridgeServer extends EventEmitter {
  constructor({ port = 8765, host = '0.0.0.0', assetsDir, appsDir, userAppsDir = null, workspaceInfo = null, assetWatcher, disableDiscovery = false, discoveryPort = 8766 } = {}) {
    super();
    this.port = port;
    this.host = host;
    this.assetsDir = path.resolve(assetsDir);
    this.appsDir = path.resolve(appsDir);
    this.userAppsDir = userAppsDir ? path.resolve(userAppsDir) : null;
    if (this.userAppsDir === this.appsDir) {
      this.userAppsDir = null;
    }
    this.workspaceInfo = workspaceInfo;
    this.assetWatcher = assetWatcher;
    this.discoveryPort = discoveryPort;
    this.discovery = disableDiscovery ? null : new LanDiscoveryBroadcaster({ port: this.port, discoveryPort });

    this.server = null;
    this.wssQuest = null;
    this.wssControl = null;
    this.wssWinBridge = null;
    this.wssDesktop = null;
    this.wssNativeVideo = null;

    this.desktopBridge = new DesktopBridge({ port: this.port });
    this.on('mic.audio', ({ pcm }) => {
      this.desktopBridge.forwardQuestMicPcm(pcm);
    });
    this.desktopBridge.on('desktop.micToggle', ({ enabled }) => {
      this.setQuestMicEnabled(Boolean(enabled)).catch(() => {});
    });

    this.questSocket = null;
    this.questInfo = null;
    this.latestTelemetry = null;
    this.latestCameraFrame = null; // { ts, buffer }
    this.controlSockets = new Set();

    this.appHost = null; // attached after construction
    this.reqCounter = 0;
    this.pending = new Map(); // id -> { resolve, reject, timer, action }
  }

  attachAppHost(appHost) {
    this.appHost = appHost;
  }

  isQuestConnected() {
    return Boolean(this.questSocket && this.questSocket.readyState === WebSocket.OPEN);
  }

  async start() {
    this.server = http.createServer((req, res) => {
      this.#handleHttp(req, res).catch((err) => {
        if (!res.headersSent) {
          this.#sendJson(res, 500, { ok: false, error: err.message });
        }
      });
    });

    this.wssQuest = new WebSocketServer({ noServer: true, maxPayload: 32 * 1024 * 1024, perMessageDeflate: false });
    this.wssControl = new WebSocketServer({ noServer: true, maxPayload: 16 * 1024 * 1024, perMessageDeflate: false });
    this.wssWinBridge = new WebSocketServer({ noServer: true, maxPayload: 16 * 1024 * 1024, perMessageDeflate: false });
    this.wssDesktop = new WebSocketServer({ noServer: true, maxPayload: 16 * 1024 * 1024, perMessageDeflate: false });
    this.wssNativeVideo = new WebSocketServer({ noServer: true, maxPayload: 16 * 1024 * 1024, perMessageDeflate: false });

    this.wssQuest.on('connection', (ws, req) => this.#onQuestConnection(ws, req));
    this.wssControl.on('connection', (ws) => this.#onControlConnection(ws));
    this.wssWinBridge.on('connection', (ws) => this.desktopBridge.handleWinBridgeConnection(ws));
    this.wssDesktop.on('connection', (ws, req) => this.desktopBridge.handleDesktopClient(ws, req));
    this.wssNativeVideo.on('connection', (ws, req) => this.desktopBridge.handleNativeVideoClient(ws, req));

    this.server.on('upgrade', (req, socket, head) => {
      socket.setNoDelay(true);
      const url = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
      if (url.pathname === '/ws/quest') {
        this.wssQuest.handleUpgrade(req, socket, head, (ws) => {
          this.wssQuest.emit('connection', ws, req);
        });
      } else if (url.pathname === '/ws/control') {
        this.wssControl.handleUpgrade(req, socket, head, (ws) => {
          this.wssControl.emit('connection', ws, req);
        });
      } else if (url.pathname === '/ws/win-bridge') {
        this.wssWinBridge.handleUpgrade(req, socket, head, (ws) => {
          this.wssWinBridge.emit('connection', ws, req);
        });
      } else if (url.pathname === '/ws/desktop') {
        this.wssDesktop.handleUpgrade(req, socket, head, (ws) => {
          this.wssDesktop.emit('connection', ws, req);
        });
      } else if (url.pathname === '/ws/native-video') {
        this.wssNativeVideo.handleUpgrade(req, socket, head, (ws) => {
          this.wssNativeVideo.emit('connection', ws, req);
        });
      } else {
        socket.destroy();
      }
    });

    if (this.assetWatcher) {
      this.assetWatcher.on('change', ({ event, asset }) => {
        this.emit(event, asset);
        this.#broadcastControl({ v: 1, type: 'evt', event, ts: Date.now(), data: asset });
      });
    }

    await new Promise((resolve, reject) => {
      this.server.once('error', reject);
      this.server.listen(this.port, this.host, () => {
        this.server.removeListener('error', reject);
        resolve();
      });
    });
    if (this.discovery) {
      await this.discovery.start();
    }
  }

  async stop() {
    if (this.discovery) {
      await this.discovery.stop();
    }
    this.desktopBridge.sendToWinBridge({ type: 'mic.routeWindows', enabled: false });
    this.desktopBridge.sendToWinBridge({ type: 'pcAudio.config', routeWindowsToQuest: false });
    this.desktopBridge.sendToWinBridge({ type: 'monitor.sleep', sleep: false });
    this.desktopBridge.setMicPassthrough(false);
    for (const [, entry] of this.pending) {
      clearTimeout(entry.timer);
      entry.reject(new Error('Bridge server shutting down'));
    }
    this.pending.clear();

    if (this.questSocket) {
      try { this.questSocket.close(); } catch {}
      this.questSocket = null;
    }
    for (const ws of this.controlSockets) {
      try { ws.close(); } catch {}
    }
    this.controlSockets.clear();
    this.desktopBridge.stop();

    await new Promise((resolve) => {
      if (!this.server) return resolve();
      this.server.close(() => resolve());
    });
  }

  /**
   * Toggle Quest 3 mic -> Windows virtual mic routing globally across all apps.
   */
  async setQuestMicEnabled(enabled) {
    const next = Boolean(enabled);
    if (next) {
      this.desktopBridge.ensureRunning();
      if (this.isQuestConnected()) {
        await this.sendCommand('mic.start', { sampleRate: 48000, chunkMs: 20 });
      }
      this.desktopBridge.setMicPassthrough(true);
      this.desktopBridge.sendToWinBridge({ type: 'mic.routeWindows', enabled: true });
      return { enabled: true };
    }
    if (this.isQuestConnected()) {
      await this.sendCommand('mic.stop', {}).catch(() => {});
    }
    this.desktopBridge.setMicPassthrough(false);
    this.desktopBridge.sendToWinBridge({ type: 'mic.routeWindows', enabled: false });
    return { enabled: false };
  }

  /**
   * Send a protocol v1 command to the connected Quest 3 shell and await its response.
   */
  sendCommand(action, params = {}, timeoutMs = 15000) {
    if (!this.isQuestConnected()) {
      return Promise.reject(new Error(`Quest 3 shell is not connected (cannot run ${action})`));
    }

    const id = `pc-${++this.reqCounter}`;
    const frame = JSON.stringify({
      v: 1,
      type: 'cmd',
      id,
      action,
      params: params ?? {}
    });

    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`Command ${action} (${id}) timed out after ${timeoutMs}ms`));
      }, timeoutMs);

      this.pending.set(id, { resolve, reject, timer, action });
      this.questSocket.send(frame, (err) => {
        if (err) {
          clearTimeout(timer);
          this.pending.delete(id);
          reject(err);
        }
      });
    });
  }

  #onQuestConnection(ws, req) {
    if (this.questSocket && this.questSocket !== ws) {
      try { this.questSocket.close(4000, 'Replaced by new Quest connection'); } catch {}
    }
    this.questSocket = ws;
    const remote = req.socket?.remoteAddress || 'unknown';
    this.emit('quest.connected', { remote });
    this.#broadcastControl({ v: 1, type: 'evt', event: 'quest.connected', ts: Date.now(), data: { remote } });

    ws.on('message', (data, isBinary) => {
      if (isBinary) {
        this.#handleBinaryFrame(Buffer.isBuffer(data) ? data : Buffer.from(data));
      } else {
        this.#handleQuestTextFrame(data.toString('utf8'));
      }
    });

    ws.on('close', (code, reason) => {
      if (this.questSocket === ws) {
        this.questSocket = null;
        this.desktopBridge.setMicPassthrough(false);
        this.desktopBridge.sendToWinBridge({ type: 'mic.routeWindows', enabled: false });
        this.desktopBridge.sendToWinBridge({ type: 'pcAudio.config', routeWindowsToQuest: false });
        this.desktopBridge.sendToWinBridge({ type: 'monitor.sleep', sleep: false });
        for (const [id, entry] of this.pending) {
          clearTimeout(entry.timer);
          entry.reject(new Error(`Quest disconnected while waiting for ${entry.action}`));
          this.pending.delete(id);
        }
        const info = { code, reason: reason?.toString() || '' };
        this.emit('quest.disconnected', info);
        this.#broadcastControl({ v: 1, type: 'evt', event: 'quest.disconnected', ts: Date.now(), data: info });
      }
    });

    ws.on('error', (err) => {
      this.emit('quest.error', err);
    });
  }

  #handleQuestTextFrame(raw) {
    let msg;
    try {
      msg = JSON.parse(raw);
    } catch {
      return;
    }

    if (msg.type === 'res' && msg.id) {
      const entry = this.pending.get(msg.id);
      if (!entry) return;
      clearTimeout(entry.timer);
      this.pending.delete(msg.id);
      if (msg.ok) {
        entry.resolve(msg.data ?? {});
      } else {
        const errMsg = msg.error?.message || `Command ${entry.action} failed`;
        const err = new Error(errMsg);
        err.code = msg.error?.code || 'QUEST_ERROR';
        entry.reject(err);
      }
      return;
    }

    if (msg.type === 'evt' && msg.event) {
      if (msg.event === 'system.ready') {
        this.questInfo = msg.data || null;
      } else if (msg.event === 'telemetry.frame') {
        this.latestTelemetry = { ts: msg.ts || Date.now(), ...msg.data };
      }
      this.emit(msg.event, msg.data, msg.ts);
      this.emit('quest.event', msg);
      this.#broadcastControl(msg);
    }
  }

  #handleBinaryFrame(buf) {
    if (buf.length < 9) return;
    const streamType = buf.readUInt8(0);
    const ts = Number(buf.readBigUInt64BE(1));
    const payload = buf.subarray(9);

    if (streamType === STREAM_TYPE_MIC_PCM) {
      this.emit('mic.audio', { ts, pcm: payload });
    } else if (streamType === STREAM_TYPE_CAMERA_JPEG) {
      this.latestCameraFrame = { ts, buffer: payload };
      this.emit('camera.frame', { ts, jpeg: payload });
    }
  }

  #onControlConnection(ws) {
    this.controlSockets.add(ws);
    ws.send(JSON.stringify({
      v: 1,
      type: 'evt',
      event: 'bridge.hello',
      ts: Date.now(),
      data: {
        questConnected: this.isQuestConnected(),
        questInfo: this.questInfo,
        activeApp: this.appHost?.activeAppName || null
      }
    }));

    ws.on('message', async (raw) => {
      let msg;
      try {
        msg = JSON.parse(raw.toString('utf8'));
      } catch {
        return;
      }
      if (msg.type === 'cmd' && msg.action) {
        try {
          const data = await this.sendCommand(msg.action, msg.params || {});
          ws.send(JSON.stringify({ v: 1, type: 'res', id: msg.id || null, ok: true, data, error: null }));
        } catch (err) {
          ws.send(JSON.stringify({
            v: 1,
            type: 'res',
            id: msg.id || null,
            ok: false,
            data: null,
            error: { code: err.code || 'ERROR', message: err.message }
          }));
        }
      }
    });

    ws.on('close', () => this.controlSockets.delete(ws));
  }

  #broadcastControl(obj) {
    if (this.controlSockets.size === 0) return;
    const raw = JSON.stringify(obj);
    for (const ws of this.controlSockets) {
      if (ws.readyState === WebSocket.OPEN) {
        ws.send(raw);
      }
    }
  }

  async #handleHttp(req, res) {
    res.setHeader('Access-Control-Allow-Origin', '*');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, PUT, OPTIONS');
    res.setHeader('Access-Control-Allow-Headers', 'Content-Type');
    if (req.method === 'OPTIONS') {
      res.writeHead(204);
      res.end();
      return;
    }

    const url = new URL(req.url || '/', `http://${req.headers.host || 'localhost'}`);
    const pathname = decodeURIComponent(url.pathname);

    if (req.method === 'GET' && pathname === '/api/status') {
      return this.#sendJson(res, 200, {
        ok: true,
        port: this.port,
        questConnected: this.isQuestConnected(),
        questInfo: this.questInfo,
        activeApp: this.appHost?.activeAppName || null,
        runningApps: this.appHost ? this.appHost.listRunning() : [],
        resources: this.appHost?.broker ? this.appHost.broker.getUsage() : null,
        workspace: this.workspaceInfo,
        assetsCount: this.assetWatcher ? this.assetWatcher.list().length : 0,
        latestTelemetryTs: this.latestTelemetry?.ts || null
      });
    }

    if (req.method === 'GET' && pathname === '/api/world/status') {
      return this.#sendJson(res, 200, {
        ok: true,
        runningApps: this.appHost ? this.appHost.listRunning() : [],
        resources: this.appHost?.broker ? this.appHost.broker.getUsage() : null,
        world: this.appHost?.worldBus ? this.appHost.worldBus.getSnapshot() : null
      });
    }

    if (req.method === 'POST' && pathname === '/api/world/emit') {
      const body = await this.#readJsonBody(req);
      if (!body?.topic) {
        return this.#sendJson(res, 400, { ok: false, error: 'Missing topic' });
      }
      const delivered = this.appHost?.worldBus
        ? this.appHost.worldBus.emitTopic(String(body.topic), body.payload ?? {}, { sourceApp: 'http' })
        : 0;
      return this.#sendJson(res, 200, { ok: true, topic: body.topic, delivered });
    }

    if (req.method === 'GET' && pathname === '/api/capabilities') {
      return this.#sendJson(res, 200, {
        ok: true,
        questConnected: this.isQuestConnected(),
        capabilities: this.questInfo?.capabilities || null
      });
    }

    if (req.method === 'GET' && pathname === '/api/network') {
      return this.#sendJson(res, 200, {
        ok: true,
        hostname: os.hostname(),
        port: this.port,
        discoveryPort: this.discoveryPort,
        ips: getLocalIpv4Addresses()
      });
    }

    if (req.method === 'GET' && pathname === '/api/desktop/status') {
      return this.#sendJson(res, 200, {
        ok: true,
        ...this.desktopBridge.getStatus()
      });
    }

    if (req.method === 'POST' && pathname === '/api/desktop/monitors/refresh') {
      return this.#sendJson(res, 200, {
        ok: true,
        ...this.desktopBridge.refreshMonitors()
      });
    }

    if (req.method === 'POST' && pathname === '/api/desktop/virtual-displays') {
      const body = await this.#readJsonBody(req);
      const resVdd = this.desktopBridge.configureVirtualDisplays(body?.count ?? 2);
      return this.#sendJson(res, resVdd.ok ? 200 : 400, resVdd);
    }

    if (req.method === 'GET' && pathname === '/api/assets') {
      return this.#sendJson(res, 200, {
        ok: true,
        assets: this.assetWatcher ? this.assetWatcher.list() : []
      });
    }

    if ((req.method === 'POST' || req.method === 'PUT') && pathname === '/api/assets/upload') {
      return this.#handleAssetUpload(req, res, url);
    }

    if (req.method === 'GET' && pathname === '/api/apps') {
      const apps = this.appHost ? await this.appHost.listApps() : [];
      return this.#sendJson(res, 200, {
        ok: true,
        activeApp: this.appHost?.activeAppName || null,
        runningApps: this.appHost ? this.appHost.listRunning() : [],
        resources: this.appHost?.broker ? this.appHost.broker.getUsage() : null,
        workspace: this.workspaceInfo,
        apps
      });
    }

    if (req.method === 'GET' && pathname === '/api/camera/latest.jpg') {
      if (!this.latestCameraFrame) {
        return this.#sendJson(res, 404, { ok: false, error: 'No camera frame captured yet' });
      }
      res.writeHead(200, {
        'Content-Type': 'image/jpeg',
        'Content-Length': this.latestCameraFrame.buffer.length,
        'Cache-Control': 'no-store'
      });
      res.end(this.latestCameraFrame.buffer);
      return;
    }

    if (req.method === 'POST' && pathname === '/api/cmd') {
      const body = await this.#readJsonBody(req);
      if (!body?.action) {
        return this.#sendJson(res, 400, { ok: false, error: 'Missing action' });
      }
      try {
        const data = await this.sendCommand(body.action, body.params || {}, body.timeoutMs || 15000);
        return this.#sendJson(res, 200, { ok: true, data });
      } catch (err) {
        return this.#sendJson(res, 502, { ok: false, code: err.code || 'CMD_FAILED', error: err.message });
      }
    }

    if (req.method === 'POST' && pathname.startsWith('/api/apps/')) {
      const rest = pathname.slice('/api/apps/'.length);
      if (rest === 'stop') {
        if (!this.appHost) return this.#sendJson(res, 500, { ok: false, error: 'AppHost unavailable' });
        await this.appHost.stop();
        return this.#sendJson(res, 200, { ok: true, activeApp: null, runningApps: this.appHost.listRunning() });
      }
      if (rest === 'reload') {
        if (!this.appHost) return this.#sendJson(res, 500, { ok: false, error: 'AppHost unavailable' });
        const name = await this.appHost.reload();
        return this.#sendJson(res, 200, { ok: true, activeApp: name, runningApps: this.appHost.listRunning() });
      }
      const startMatch = rest.match(/^([^/]+)\/start$/);
      if (startMatch) {
        if (!this.appHost) return this.#sendJson(res, 500, { ok: false, error: 'AppHost unavailable' });
        const body = await this.#readJsonBody(req).catch(() => ({}));
        await this.appHost.start(startMatch[1], { exclusive: Boolean(body?.exclusive) });
        return this.#sendJson(res, 200, {
          ok: true,
          started: startMatch[1],
          activeApp: this.appHost.activeAppName,
          runningApps: this.appHost.listRunning()
        });
      }
      const stopMatch = rest.match(/^([^/]+)\/stop$/);
      if (stopMatch) {
        if (!this.appHost) return this.#sendJson(res, 500, { ok: false, error: 'AppHost unavailable' });
        await this.appHost.stop(stopMatch[1]);
        return this.#sendJson(res, 200, {
          ok: true,
          stopped: stopMatch[1],
          activeApp: this.appHost.activeAppName,
          runningApps: this.appHost.listRunning()
        });
      }
      const reloadMatch = rest.match(/^([^/]+)\/reload$/);
      if (reloadMatch) {
        if (!this.appHost) return this.#sendJson(res, 500, { ok: false, error: 'AppHost unavailable' });
        await this.appHost.reload(reloadMatch[1]);
        return this.#sendJson(res, 200, {
          ok: true,
          reloaded: reloadMatch[1],
          activeApp: this.appHost.activeAppName,
          runningApps: this.appHost.listRunning()
        });
      }
      const appUploadMatch = rest.match(/^([^/]+)\/assets\/upload$/);
      if (appUploadMatch) {
        const appName = appUploadMatch[1].replace(/[^a-zA-Z0-9._-]/g, '');
        if (!appName || !this.appHost) {
          return this.#sendJson(res, 400, { ok: false, error: 'Invalid app name' });
        }
        let baseAppsDir = this.appsDir;
        if (this.userAppsDir && (fs.existsSync(path.join(this.userAppsDir, appName)) || !fs.existsSync(path.join(this.appsDir, appName)))) {
          baseAppsDir = this.userAppsDir;
        }
        const appAssetsDir = path.resolve(baseAppsDir, appName, 'assets');
        if (!appAssetsDir.startsWith(baseAppsDir + path.sep)) {
          return this.#sendJson(res, 403, { ok: false, error: 'Forbidden' });
        }
        return this.#writeBinaryAssetUpload(
          req,
          res,
          url,
          appAssetsDir,
          `http://localhost:${this.port}/apps/${encodeURIComponent(appName)}/assets/`
        );
      }
    }

    if (req.method === 'GET' && pathname.startsWith('/assets/')) {
      const rel = pathname.slice('/assets/'.length);
      return this.#serveStatic(req, res, this.assetsDir, rel);
    }

    if (req.method === 'GET' && pathname.startsWith('/apps/')) {
      const rel = pathname.slice('/apps/'.length).replace(/^\/+/, '');
      const slashIdx = rel.indexOf('/');
      const appSeg = slashIdx >= 0 ? rel.slice(0, slashIdx) : rel;
      let rootDir = this.appsDir;
      if (this.userAppsDir && appSeg && !appSeg.includes('..')) {
        const candidate = path.join(this.userAppsDir, appSeg);
        if (candidate.startsWith(this.userAppsDir + path.sep) && fs.existsSync(candidate)) {
          rootDir = this.userAppsDir;
        }
      }
      return this.#serveStatic(req, res, rootDir, rel);
    }

    this.#sendJson(res, 404, { ok: false, error: `Not found: ${pathname}` });
  }

  async #serveStatic(req, res, rootDir, relPath) {
    const cleanRel = relPath.replace(/^\/+/, '');
    const target = path.resolve(rootDir, cleanRel);
    if (!target.startsWith(rootDir + path.sep) && target !== rootDir) {
      return this.#sendJson(res, 403, { ok: false, error: 'Forbidden' });
    }

    let stat;
    try {
      stat = await fsp.stat(target);
      if (stat.isDirectory()) {
        const indexHtml = path.join(target, 'index.html');
        stat = await fsp.stat(indexHtml);
        return this.#streamFile(req, res, indexHtml, stat);
      }
    } catch {
      return this.#sendJson(res, 404, { ok: false, error: 'File not found' });
    }

    return this.#streamFile(req, res, target, stat);
  }

  #streamFile(req, res, filePath, stat) {
    const ext = path.extname(filePath).toLowerCase();
    const contentType = MIME_TYPES[ext] || 'application/octet-stream';
    const total = stat.size;
    const range = req.headers.range;

    if (range) {
      const parts = range.replace(/bytes=/, '').split('-');
      const start = parseInt(parts[0], 10);
      const end = parts[1] ? parseInt(parts[1], 10) : total - 1;
      if (Number.isNaN(start) || Number.isNaN(end) || start > end || end >= total) {
        res.writeHead(416, { 'Content-Range': `bytes */${total}` });
        res.end();
        return;
      }
      res.writeHead(206, {
        'Content-Range': `bytes ${start}-${end}/${total}`,
        'Accept-Ranges': 'bytes',
        'Content-Length': end - start + 1,
        'Content-Type': contentType,
        'Cache-Control': 'no-cache'
      });
      fs.createReadStream(filePath, { start, end }).pipe(res);
      return;
    }

    res.writeHead(200, {
      'Accept-Ranges': 'bytes',
      'Content-Length': total,
      'Content-Type': contentType,
      'Cache-Control': 'no-cache'
    });
    fs.createReadStream(filePath).pipe(res);
  }

  async #handleAssetUpload(req, res, url) {
    return this.#writeBinaryAssetUpload(
      req,
      res,
      url,
      this.assetsDir,
      `http://localhost:${this.port}/assets/`
    );
  }

  async #writeBinaryAssetUpload(req, res, url, baseDir, urlPrefix) {
    const rawRel = decodeURIComponent(url.searchParams.get('path') || '').replace(/\\/g, '/').replace(/^\/+/, '');
    if (!rawRel) {
      return this.#sendJson(res, 400, { ok: false, error: 'Missing ?path= query parameter' });
    }
    const cleanRel = rawRel.replace(/[^a-zA-Z0-9._/\- ]/g, '_');
    const target = path.resolve(baseDir, cleanRel);
    if (!target.startsWith(baseDir + path.sep)) {
      return this.#sendJson(res, 403, { ok: false, error: 'Forbidden path' });
    }
    const ext = path.extname(target).toLowerCase();
    const allowed = new Set(['.glb', '.gltf', '.png', '.jpg', '.jpeg', '.webp', '.hdr', '.json']);
    if (!allowed.has(ext)) {
      return this.#sendJson(res, 400, { ok: false, error: `Unsupported upload extension: ${ext || 'none'}` });
    }

    let body;
    try {
      body = await this.#readRawBody(req, 64 * 1024 * 1024);
    } catch (err) {
      return this.#sendJson(res, 413, { ok: false, error: err.message });
    }
    if (!body || body.length === 0) {
      return this.#sendJson(res, 400, { ok: false, error: 'Empty upload body' });
    }

    await fsp.mkdir(path.dirname(target), { recursive: true });
    const tmp = `${target}.${Date.now()}.part`;
    await fsp.writeFile(tmp, body);
    await fsp.rename(tmp, target);

    const relUrl = path.relative(baseDir, target).replace(/\\/g, '/');
    return this.#sendJson(res, 200, {
      ok: true,
      path: relUrl,
      bytes: body.length,
      url: `${urlPrefix}${relUrl.split('/').map(encodeURIComponent).join('/')}`
    });
  }

  #readRawBody(req, maxBytes = 64 * 1024 * 1024) {
    return new Promise((resolve, reject) => {
      const chunks = [];
      let bytes = 0;
      req.on('data', (c) => {
        bytes += c.length;
        if (bytes > maxBytes) {
          reject(new Error(`Upload exceeded ${Math.round(maxBytes / (1024 * 1024))}MB limit`));
          req.destroy();
          return;
        }
        chunks.push(c);
      });
      req.on('end', () => resolve(Buffer.concat(chunks)));
      req.on('error', reject);
    });
  }

  #readJsonBody(req) {
    return new Promise((resolve, reject) => {
      const chunks = [];
      let bytes = 0;
      req.on('data', (c) => {
        bytes += c.length;
        if (bytes > 2 * 1024 * 1024) {
          reject(new Error('Body too large'));
          req.destroy();
          return;
        }
        chunks.push(c);
      });
      req.on('end', () => {
        if (chunks.length === 0) return resolve({});
        try {
          resolve(JSON.parse(Buffer.concat(chunks).toString('utf8')));
        } catch (err) {
          reject(err);
        }
      });
      req.on('error', reject);
    });
  }

  #sendJson(res, status, obj) {
    const body = JSON.stringify(obj);
    res.writeHead(status, {
      'Content-Type': 'application/json; charset=utf-8',
      'Content-Length': Buffer.byteLength(body)
    });
    res.end(body);
  }
}
