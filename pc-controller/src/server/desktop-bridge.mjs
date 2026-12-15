import { EventEmitter } from 'node:events';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { WebSocket } from 'ws';
import { getVirtualDisplayStatus, setVirtualDisplayCount } from './virtual-display.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WIN_BRIDGE_EXE = path.resolve(__dirname, '../../win-bridge/bin/Release/net9.0-windows/WinBridge.exe');

function findModernFfmpeg() {
  if (process.env.FFMPEG_PATH && fs.existsSync(process.env.FFMPEG_PATH)) {
    return process.env.FFMPEG_PATH;
  }
  const wingetBase = path.join(process.env.LOCALAPPDATA || '', 'Microsoft', 'WinGet', 'Packages');
  try {
    if (fs.existsSync(wingetBase)) {
      for (const pkg of fs.readdirSync(wingetBase)) {
        if (!pkg.startsWith('Gyan.FFmpeg')) continue;
        const pkgDir = path.join(wingetBase, pkg);
        for (const sub of fs.readdirSync(pkgDir)) {
          const cand = path.join(pkgDir, sub, 'bin', 'ffmpeg.exe');
          if (fs.existsSync(cand)) return cand;
        }
      }
    }
  } catch {}
  for (const cand of ['C:\\ffmpeg\\bin\\ffmpeg.exe', 'C:\\Program Files\\ffmpeg\\bin\\ffmpeg.exe']) {
    if (fs.existsSync(cand)) return cand;
  }
  return null;
}

const MODERN_FFMPEG = findModernFfmpeg();

export class DesktopBridge extends EventEmitter {
  constructor({ port = 8765 } = {}) {
    super();
    this.port = port;
    this.proc = null;
    this.winSocket = null;
    this.desktopClients = new Set();
    this.nativeClients = new Set();

    // monitorIndex -> MonitorStream
    this.streams = new Map();

    this.monitors = [];
    this.audioDevices = [];
    this.selectedAudioDevice = -1;
    this.renderDevices = [];
    this.captureDevices = [];
    this.pcAudioEnabled = true;
    this.routeWindowsToQuest = false;
    this.selectedRenderDeviceId = 'default';
    this.defaultRenderName = '';
    this.defaultCaptureName = '';
    this.questMicRoutedToWindows = false;
    this.pcAudioPacketsForwarded = 0;
    this.monitorSleeping = false;

    this.videoMode = MODERN_FFMPEG ? 'h264' : 'jpeg';
    this.defaultStreamConfig = {
      width: 1920,
      height: 1080,
      fps: 90,
      bitrateMbps: 14
    };

    this.captureConfig = {
      enabled: true,
      monitorIndex: 0,
      maxWidth: 1280,
      quality: 74,
      fps: 35
    };

    this.micPassthroughEnabled = false;
    this.pcmChunksForwarded = 0;
    this.framesInWindow = 0;
    this.fpsWindowStart = Date.now();
    this.fps = 0;
    this.h264FramesSent = 0;
    this.lastLevelBroadcastMs = 0;
  }

  ensureRunning() {
    if (this.winSocket && this.winSocket.readyState === WebSocket.OPEN) return true;
    if (this.proc && !this.proc.killed && this.proc.exitCode === null) return true;
    if (process.platform !== 'win32' || !fs.existsSync(WIN_BRIDGE_EXE)) {
      return false;
    }

    this.proc = spawn(WIN_BRIDGE_EXE, [`--port=${this.port}`], {
      windowsHide: true,
      stdio: ['ignore', 'pipe', 'pipe']
    });
    this.proc.stdout?.on('data', (d) => {
      const line = d.toString('utf8').trim();
      if (line) console.log(line);
    });
    this.proc.stderr?.on('data', (d) => {
      const line = d.toString('utf8').trim();
      if (line) console.error(line);
    });
    this.proc.on('exit', (code) => {
      console.log(`[DesktopBridge] WinBridge exited (${code})`);
      this.proc = null;
    });
    return true;
  }

  refreshMonitors() {
    this.ensureRunning();
    this.sendToWinBridge({ type: 'monitors.refresh' });
    return {
      monitors: this.monitors,
      virtualDisplayDriver: getVirtualDisplayStatus()
    };
  }

  configureVirtualDisplays(count) {
    return setVirtualDisplayCount(count);
  }

  handleWinBridgeConnection(ws) {
    if (this.winSocket && this.winSocket !== ws) {
      try { this.winSocket.close(); } catch {}
    }
    this.winSocket = ws;
    console.log('[DesktopBridge] WinBridge native helper connected');

    ws.on('message', (data, isBinary) => {
      if (isBinary) {
        const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
        if (buf.length < 2) return;

        if (buf[0] === 0x10) {
          this.framesInWindow++;
          const now = Date.now();
          const elapsed = now - this.fpsWindowStart;
          if (elapsed >= 1000) {
            this.fps = Number(((this.framesInWindow * 1000) / elapsed).toFixed(1));
            this.framesInWindow = 0;
            this.fpsWindowStart = now;
          }

          const jpeg = buf.subarray(1);
          for (const client of this.desktopClients) {
            if (client.readyState !== WebSocket.OPEN) continue;
            if (client.__controlOnly || client.__isH264) continue;
            if (client.bufferedAmount < 256 * 1024) {
              client.send(jpeg);
            }
          }
          return;
        }

        if (buf[0] === 0x11 && this.pcAudioEnabled && buf.length > 9) {
          for (const client of this.desktopClients) {
            if (client.readyState !== WebSocket.OPEN) continue;
            if (!client.__wantsAudio) continue;
            if (client.bufferedAmount < 64 * 1024) {
              client.send(buf);
            }
          }
          this.pcAudioPacketsForwarded++;
          return;
        }
        return;
      }

      try {
        const msg = JSON.parse(data.toString('utf8'));
        if (msg.type === 'hello') {
          this.monitors = Array.isArray(msg.monitors) ? msg.monitors : [];
          this.audioDevices = Array.isArray(msg.audioDevices) ? msg.audioDevices : [];
          this.selectedAudioDevice = typeof msg.selectedAudioDevice === 'number' ? msg.selectedAudioDevice : -1;
          this.#syncAudioFields(msg);
          if (typeof msg.monitorSleeping === 'boolean') this.monitorSleeping = msg.monitorSleeping;
          this.#reconcileJpegCapture();
          this.sendToWinBridge({
            type: 'pcAudio.config',
            enabled: this.pcAudioEnabled,
            renderDeviceId: this.selectedRenderDeviceId,
            routeWindowsToQuest: this.routeWindowsToQuest
          });
          this.broadcastJson({ type: 'desktop.hello', ...this.getStatus() });
        } else if (msg.type === 'monitors.status') {
          if (Array.isArray(msg.monitors)) {
            this.monitors = msg.monitors;
            this.broadcastJson({
              type: 'monitors.status',
              monitors: this.monitors,
              virtualDisplayDriver: getVirtualDisplayStatus()
            });
            this.emit('monitors.changed', this.monitors);
          }
        } else if (msg.type === 'monitor.status') {
          if (typeof msg.monitorSleeping === 'boolean') {
            this.monitorSleeping = msg.monitorSleeping;
          }
          this.broadcastJson({ type: 'monitor.status', monitorSleeping: this.monitorSleeping, ok: Boolean(msg.ok) });
        } else if (msg.type === 'audio.status') {
          if (typeof msg.selectedAudioDevice === 'number') {
            this.selectedAudioDevice = msg.selectedAudioDevice;
          }
          this.#syncAudioFields(msg);
          this.broadcastJson({
            type: 'audio.status',
            ...this.getStatus(),
            ok: Boolean(msg.ok)
          });
        }
      } catch {
        // ignore malformed json
      }
    });

    ws.on('close', () => {
      if (this.winSocket === ws) {
        this.winSocket = null;
        this.fps = 0;
      }
    });
  }

  #parseWsQuery(req) {
    const url = new URL(req?.url || '/', `http://localhost:${this.port}`);
    const monRaw = parseInt(url.searchParams.get('monitor') || '0', 10);
    const monitorIndex = Number.isFinite(monRaw) ? Math.max(0, monRaw) : 0;
    const widthRaw = parseInt(url.searchParams.get('width') || '', 10);
    const heightRaw = parseInt(url.searchParams.get('height') || '', 10);
    const fpsRaw = parseInt(url.searchParams.get('fps') || '', 10);
    const bitrateRaw = parseInt(url.searchParams.get('bitrate') || '', 10);
    const controlOnly = url.searchParams.get('controlOnly') === '1';
    const wantsAudio = url.searchParams.has('audio')
      ? url.searchParams.get('audio') === '1'
      : (monitorIndex === 0);

    return {
      monitorIndex,
      controlOnly,
      wantsAudio,
      width: Number.isFinite(widthRaw) ? Math.max(640, Math.min(2560, widthRaw)) : null,
      height: Number.isFinite(heightRaw) ? Math.max(360, Math.min(1440, heightRaw)) : null,
      fps: Number.isFinite(fpsRaw) ? Math.max(15, Math.min(120, fpsRaw)) : null,
      bitrateMbps: Number.isFinite(bitrateRaw) ? Math.max(2, Math.min(40, bitrateRaw)) : null
    };
  }

  handleDesktopClient(ws, req = null) {
    const q = this.#parseWsQuery(req);
    ws.__monitorIndex = q.monitorIndex;
    ws.__controlOnly = q.controlOnly;
    ws.__wantsAudio = q.wantsAudio;
    ws.__isH264 = false;
    ws.__isNative = false;
    ws.__streamMonitor = null;

    this.desktopClients.add(ws);
    this.ensureRunning();

    ws.send(JSON.stringify({ type: 'desktop.hello', ...this.getStatus(), assignedMonitor: q.monitorIndex }));

    ws.on('message', (raw, isBinary) => {
      if (isBinary) return;
      this.#handleClientCommand(ws, raw.toString('utf8'));
    });

    ws.on('close', () => {
      this.desktopClients.delete(ws);
      this.#detachClientFromStream(ws);
      this.#reconcileJpegCapture();
    });
  }

  handleNativeVideoClient(ws, req = null) {
    const q = this.#parseWsQuery(req);
    ws.__monitorIndex = q.monitorIndex;
    ws.__controlOnly = false;
    ws.__wantsAudio = false;
    ws.__isH264 = true;
    ws.__isNative = true;
    ws.__streamMonitor = null;

    this.nativeClients.add(ws);
    this.ensureRunning();

    if (MODERN_FFMPEG) {
      const cfgPatch = {};
      if (q.width !== null) cfgPatch.width = q.width;
      if (q.height !== null) cfgPatch.height = q.height;
      if (q.fps !== null) cfgPatch.fps = q.fps;
      if (q.bitrateMbps !== null) cfgPatch.bitrateMbps = q.bitrateMbps;
      this.#attachClientToStream(ws, q.monitorIndex, cfgPatch);
    }

    ws.on('message', (raw, isBinary) => {
      if (isBinary) return;
      this.#handleClientCommand(ws, raw.toString('utf8'));
    });

    ws.on('close', () => {
      this.nativeClients.delete(ws);
      this.#detachClientFromStream(ws);
      this.#reconcileJpegCapture();
    });
  }

  #handleClientCommand(ws, text) {
    let msg;
    try {
      msg = JSON.parse(text);
    } catch {
      return;
    }

    if (msg.type === 'mic.toggle') {
      const next = typeof msg.enabled === 'boolean' ? msg.enabled : !this.micPassthroughEnabled;
      this.emit('desktop.micToggle', { enabled: next });
      return;
    }

    if (msg.type === 'monitors.refresh') {
      this.sendToWinBridge({ type: 'monitors.refresh' });
      return;
    }

    if (msg.type === 'client.caps') {
      const targetMon = typeof msg.monitorIndex === 'number'
        ? Math.max(0, msg.monitorIndex)
        : (ws.__monitorIndex ?? 0);
      ws.__monitorIndex = targetMon;

      if (msg.h264 && !ws.__controlOnly && MODERN_FFMPEG) {
        ws.__isH264 = true;
        this.#attachClientToStream(ws, targetMon, {
          width: msg.width,
          height: msg.height,
          fps: msg.fps,
          bitrateMbps: msg.bitrateMbps
        });
      } else {
        ws.__isH264 = false;
        this.#detachClientFromStream(ws);
      }
      this.#reconcileJpegCapture();
      return;
    }

    if (msg.type === 'video.config') {
      const targetMon = typeof msg.monitorIndex === 'number'
        ? Math.max(0, msg.monitorIndex)
        : (ws.__monitorIndex ?? 0);
      ws.__monitorIndex = targetMon;

      if (msg.mode === 'jpeg' || !MODERN_FFMPEG) {
        if (!ws.__isNative) {
          ws.__isH264 = false;
          this.#detachClientFromStream(ws);
          if (this.desktopClients.size <= 1) {
            this.videoMode = 'jpeg';
          }
        }
        this.#reconcileJpegCapture();
        this.broadcastJson({ type: 'video.status', ...this.getStatus() });
        return;
      }

      if (!ws.__controlOnly) {
        this.videoMode = 'h264';
        ws.__isH264 = true;
        this.#attachClientToStream(ws, targetMon, {
          width: msg.width,
          height: msg.height,
          fps: msg.fps,
          bitrateMbps: msg.bitrateMbps
        });
      }
      this.#reconcileJpegCapture();
      this.broadcastJson({ type: 'video.status', ...this.getStatus() });
      return;
    }

    if (msg.type === 'pcAudio.config') {
      if (typeof msg.enabled === 'boolean') this.pcAudioEnabled = msg.enabled;
      if (typeof msg.routeWindowsToQuest === 'boolean') {
        this.routeWindowsToQuest = msg.routeWindowsToQuest;
        this.selectedRenderDeviceId = 'default';
      }
      if (typeof msg.renderDeviceId === 'string') {
        this.selectedRenderDeviceId = msg.renderDeviceId;
      }
      this.sendToWinBridge({
        type: 'pcAudio.config',
        enabled: this.pcAudioEnabled,
        routeWindowsToQuest: this.routeWindowsToQuest,
        renderDeviceId: this.selectedRenderDeviceId
      });
      return;
    }

    if (msg.type === 'capture.config') {
      this.captureConfig = {
        enabled: msg.enabled ?? this.captureConfig.enabled,
        monitorIndex: msg.monitorIndex ?? this.captureConfig.monitorIndex,
        maxWidth: msg.maxWidth ?? this.captureConfig.maxWidth,
        quality: msg.quality ?? this.captureConfig.quality,
        fps: msg.fps ?? this.captureConfig.fps
      };
      this.sendToWinBridge(this.captureConfig);
      return;
    }

    // Preserve per-screen monitorIndex on mouse commands so multi-screen input hits the exact Windows monitor
    if (msg.type && msg.type.startsWith('mouse.') && typeof msg.monitorIndex !== 'number') {
      msg = { ...msg, monitorIndex: ws.__monitorIndex ?? 0 };
    }
    this.sendToWinBridge(msg);
  }

  #getOrCreateStream(monitorIndex) {
    let stream = this.streams.get(monitorIndex);
    if (!stream) {
      stream = {
        monitorIndex,
        clients: new Set(),
        config: { ...this.defaultStreamConfig },
        captureBackend: 'ddagrab',
        proc: null,
        buffer: Buffer.alloc(0),
        lastAvcC: null,
        lastKeyframe: null,
        framesSent: 0,
        framesInSession: 0,
        framesInWindow: 0,
        fpsWindowStart: Date.now(),
        fps: 0,
        startedAtMs: 0,
        restartTimer: null,
        stderrTail: ''
      };
      this.streams.set(monitorIndex, stream);
    }
    return stream;
  }

  #attachClientToStream(ws, monitorIndex, cfgPatch = {}) {
    if (ws.__streamMonitor !== null && ws.__streamMonitor !== monitorIndex) {
      this.#detachClientFromStream(ws);
    }
    const stream = this.#getOrCreateStream(monitorIndex);
    ws.__streamMonitor = monitorIndex;
    stream.clients.add(ws);

    const prev = stream.config;
    const nextCfg = {
      width: typeof cfgPatch.width === 'number' ? Math.max(640, Math.min(2560, cfgPatch.width)) : prev.width,
      height: typeof cfgPatch.height === 'number' ? Math.max(360, Math.min(1440, cfgPatch.height)) : prev.height,
      fps: typeof cfgPatch.fps === 'number' ? Math.max(15, Math.min(120, cfgPatch.fps)) : prev.fps,
      bitrateMbps: typeof cfgPatch.bitrateMbps === 'number' ? Math.max(2, Math.min(40, cfgPatch.bitrateMbps)) : prev.bitrateMbps
    };
    const cfgChanged = nextCfg.width !== prev.width || nextCfg.height !== prev.height ||
      nextCfg.fps !== prev.fps || nextCfg.bitrateMbps !== prev.bitrateMbps;
    stream.config = nextCfg;

    if (cfgChanged && stream.proc) {
      this.#stopStreamEncoder(stream);
    }

    if (ws.readyState === WebSocket.OPEN && !cfgChanged) {
      if (stream.lastAvcC) ws.send(stream.lastAvcC);
      if (stream.lastKeyframe) ws.send(stream.lastKeyframe);
    }

    this.#ensureStreamEncoderRunning(stream);
  }

  #detachClientFromStream(ws) {
    const mon = ws.__streamMonitor;
    if (mon === null || mon === undefined) return;
    ws.__streamMonitor = null;
    const stream = this.streams.get(mon);
    if (!stream) return;
    stream.clients.delete(ws);
    if (stream.clients.size === 0) {
      this.#stopStreamEncoder(stream);
      stream.fps = 0;
    }
  }

  #reconcileJpegCapture() {
    let needJpeg = false;
    let jpegMonitor = this.captureConfig.monitorIndex;
    for (const c of this.desktopClients) {
      if (c.readyState === WebSocket.OPEN && !c.__controlOnly && !c.__isH264) {
        needJpeg = true;
        jpegMonitor = c.__monitorIndex ?? jpegMonitor;
        break;
      }
    }
    this.sendToWinBridge({
      type: 'capture.config',
      ...this.captureConfig,
      monitorIndex: jpegMonitor,
      enabled: needJpeg && this.captureConfig.enabled
    });
  }

  #resolveMonitorBounds(monitorIndex) {
    const list = this.monitors;
    if (Array.isArray(list) && list.length > 0) {
      const idx = Math.max(0, Math.min(monitorIndex, list.length - 1));
      const m = list[idx];
      if (m && Number.isFinite(m.width) && Number.isFinite(m.height)) {
        return {
          x: m.x || 0,
          y: m.y || 0,
          width: Math.max(16, m.width),
          height: Math.max(16, m.height),
          hasExactMonitor: idx === monitorIndex
        };
      }
    }
    return { x: 0, y: 0, width: 1920, height: 1080, hasExactMonitor: monitorIndex === 0 };
  }

  #ensureStreamEncoderRunning(stream) {
    if (!MODERN_FFMPEG || stream.clients.size === 0) return false;
    if (stream.proc && !stream.proc.killed && stream.proc.exitCode === null) return true;
    if (stream.restartTimer) {
      clearTimeout(stream.restartTimer);
      stream.restartTimer = null;
    }

    const { width, height, fps, bitrateMbps } = stream.config;
    const monIdx = stream.monitorIndex;
    const monBounds = this.#resolveMonitorBounds(monIdx);
    const args = [
      '-hide_banner',
      '-loglevel', 'warning',
      '-probesize', '32',
      '-analyzeduration', '0',
      '-fflags', 'nobuffer',
      '-flags', 'low_delay'
    ];

    if (stream.captureBackend === 'gdigrab') {
      const gdiFps = Math.min(fps, 60);
      args.push(
        '-f', 'gdigrab',
        '-framerate', String(gdiFps),
        '-offset_x', String(monBounds.x),
        '-offset_y', String(monBounds.y),
        '-video_size', `${monBounds.width}x${monBounds.height}`,
        '-draw_mouse', '1',
        '-i', 'desktop'
      );
      if (width !== monBounds.width || height !== monBounds.height) {
        args.push('-vf', `scale=${width}:${height},format=nv12`);
      } else {
        args.push('-vf', 'format=nv12');
      }
    } else {
      args.push(
        '-f', 'lavfi',
        '-i', `ddagrab=output_idx=${monIdx}:framerate=${fps}:draw_mouse=1`
      );
      if (width !== monBounds.width || height !== monBounds.height) {
        args.push('-vf', `hwdownload,format=bgra,scale=${width}:${height},format=nv12`);
      }
    }

    args.push(
      '-c:v', 'h264_nvenc',
      '-preset', 'p1',
      '-tune', 'ull',
      '-zerolatency', '1',
      '-profile:v', 'baseline',
      '-rc', 'cbr',
      '-rc-lookahead', '0',
      '-delay', '0',
      '-no-scenecut', '1',
      '-bf', '0',
      '-g', String(fps),
      '-forced-idr', '1',
      '-b:v', `${bitrateMbps}M`,
      '-maxrate', `${bitrateMbps}M`,
      '-bufsize', `${Math.max(1, Math.round(bitrateMbps / 6))}M`,
      '-muxdelay', '0',
      '-muxpreload', '0',
      '-max_interleave_delta', '0',
      '-avioflags', 'direct',
      '-flush_packets', '1',
      '-f', 'flv',
      'pipe:1'
    );

    stream.buffer = Buffer.alloc(0);
    stream.lastAvcC = null;
    stream.lastKeyframe = null;
    stream.framesInSession = 0;
    stream.startedAtMs = Date.now();
    stream.stderrTail = '';

    const proc = spawn(MODERN_FFMPEG, args, { windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
    proc.__intentionalStop = false;
    proc.__flvHeaderSkipped = false;
    stream.proc = proc;
    console.log(
      `[DesktopBridge] Started monitor[${monIdx}] ${stream.captureBackend}->NVENC H.264 ` +
      `(${width}x${height} @ ${stream.captureBackend === 'gdigrab' ? Math.min(fps, 60) : fps}fps, ${bitrateMbps}Mbps)`
    );

    proc.stdout.on('data', (chunk) => {
      if (stream.proc !== proc) return;
      stream.buffer = Buffer.concat([stream.buffer, chunk]);

      let off = 0;
      if (!proc.__flvHeaderSkipped) {
        if (stream.buffer.length < 13) return;
        proc.__flvHeaderSkipped = true;
        off = 13;
      }

      const buf = stream.buffer;
      while (buf.length - off >= 15) {
        const tagType = buf[off];
        const dataSize = (buf[off + 1] << 16) | (buf[off + 2] << 8) | buf[off + 3];
        const totalLen = 11 + dataSize + 4;
        if (buf.length - off < totalLen) break;

        if (tagType === 0x09 && dataSize >= 5) {
          const body = buf.subarray(off + 11, off + 11 + dataSize);
          const codecId = body[0] & 0x0f;
          const frameType = (body[0] >> 4) & 0x0f;
          const avcPacketType = body[1];
          if (codecId === 7) {
            if (avcPacketType === 0) {
              this.#dispatchAvcC(stream, body.subarray(5), width, height);
            } else if (avcPacketType === 1) {
              this.#dispatchAvcFrame(stream, body.subarray(5), frameType === 1, width, height);
            }
          }
        }
        off += totalLen;
      }

      stream.buffer = off > 0 ? Buffer.from(buf.subarray(off)) : buf;
    });

    proc.stderr?.on('data', (d) => {
      const msg = d.toString('utf8').trim();
      if (msg) {
        stream.stderrTail = (stream.stderrTail + '\n' + msg).slice(-600);
        console.error(`[NVENC mon=${monIdx}] ${msg}`);
      }
    });

    proc.on('exit', (code) => {
      if (stream.proc !== proc) return;
      stream.proc = null;
      stream.buffer = Buffer.alloc(0);
      const ranMs = Date.now() - stream.startedAtMs;
      console.log(`[DesktopBridge] Stream monitor[${monIdx}] (${stream.captureBackend}) stopped (${code}) after ${ranMs}ms`);

      if (proc.__intentionalStop || stream.clients.size === 0) {
        return;
      }

      const ddaFailed = stream.captureBackend === 'ddagrab' && (
        (stream.framesInSession === 0 && ranMs < 4000) ||
        /Invalid output index|Failed to duplicate|Could not find|Error initializing|Generic error/i.test(stream.stderrTail)
      );
      if (ddaFailed) {
        console.warn(`[DesktopBridge] Switching monitor[${monIdx}] from ddagrab to gdigrab fallback for virtual/indirect display`);
        stream.captureBackend = 'gdigrab';
      }

      const delay = ddaFailed ? 100 : (stream.framesInSession === 0 ? 1200 : 250);
      stream.restartTimer = setTimeout(() => {
        stream.restartTimer = null;
        this.#ensureStreamEncoderRunning(stream);
      }, delay);
    });
    return true;
  }

  #dispatchAvcC(stream, avcC, width, height) {
    if (!avcC.length) return;
    const hdr = Buffer.alloc(5);
    hdr[0] = 0x13;
    hdr.writeUInt16LE(width, 1);
    hdr.writeUInt16LE(height, 3);
    const pkt = Buffer.concat([hdr, avcC]);
    stream.lastAvcC = pkt;
    for (const c of stream.clients) {
      if (c.readyState === WebSocket.OPEN) {
        c.send(pkt);
      }
    }
  }

  #dispatchAvcFrame(stream, avccPayload, isKey, width, height) {
    if (!avccPayload.length) return;
    stream.framesSent++;
    stream.framesInSession++;
    stream.framesInWindow++;
    this.h264FramesSent++;

    const now = Date.now();
    const elapsed = now - stream.fpsWindowStart;
    if (elapsed >= 1000) {
      stream.fps = Number(((stream.framesInWindow * 1000) / elapsed).toFixed(1));
      stream.framesInWindow = 0;
      stream.fpsWindowStart = now;
      if (stream.monitorIndex === 0 || this.streams.size === 1) {
        this.fps = stream.fps;
      }
      this.broadcastJson({
        type: 'video.fps',
        monitorIndex: stream.monitorIndex,
        fps: stream.fps,
        framesSent: stream.framesSent,
        backend: stream.captureBackend,
        width,
        height
      });
    }

    const hdr = Buffer.alloc(6);
    hdr[0] = 0x12;
    hdr[1] = isKey ? 1 : 0;
    hdr.writeUInt16LE(width, 2);
    hdr.writeUInt16LE(height, 4);
    const pkt = Buffer.concat([hdr, avccPayload]);

    if (isKey) stream.lastKeyframe = pkt;

    for (const c of stream.clients) {
      if (c.readyState !== WebSocket.OPEN) continue;
      if (!isKey && c.bufferedAmount > 128 * 1024) continue;
      c.send(pkt);
    }
  }

  #stopStreamEncoder(stream) {
    if (stream.restartTimer) {
      clearTimeout(stream.restartTimer);
      stream.restartTimer = null;
    }
    if (stream.proc) {
      stream.proc.__intentionalStop = true;
      try { stream.proc.kill('SIGKILL'); } catch {}
      stream.proc = null;
    }
    stream.buffer = Buffer.alloc(0);
    stream.lastAvcC = null;
    stream.lastKeyframe = null;
  }

  sendToWinBridge(obj) {
    if (this.winSocket && this.winSocket.readyState === WebSocket.OPEN) {
      this.winSocket.send(JSON.stringify(obj));
      return true;
    }
    return false;
  }

  broadcastJson(obj) {
    if (this.desktopClients.size === 0) return;
    const raw = JSON.stringify(obj);
    for (const c of this.desktopClients) {
      if (c.readyState === WebSocket.OPEN) {
        c.send(raw);
      }
    }
  }

  setMicPassthrough(enabled) {
    this.micPassthroughEnabled = Boolean(enabled);
    if (this.micPassthroughEnabled) {
      this.ensureRunning();
    }
    this.broadcastJson({ type: 'mic.state', active: this.micPassthroughEnabled });
  }

  forwardQuestMicPcm(pcmBuffer) {
    if (!this.micPassthroughEnabled || !pcmBuffer?.length) return;
    if (this.winSocket && this.winSocket.readyState === WebSocket.OPEN) {
      const header = Buffer.from([0x01]);
      this.winSocket.send(Buffer.concat([header, pcmBuffer]));
      this.pcmChunksForwarded++;
    }

    const now = Date.now();
    if (now - this.lastLevelBroadcastMs >= 80 && this.desktopClients.size > 0) {
      this.lastLevelBroadcastMs = now;
      const rms = computePcm16Rms(pcmBuffer);
      this.broadcastJson({ type: 'mic.level', rms, active: true });
    }
  }

  #syncAudioFields(msg) {
    if (Array.isArray(msg.renderDevices)) this.renderDevices = msg.renderDevices;
    if (Array.isArray(msg.captureDevices)) this.captureDevices = msg.captureDevices;
    if (typeof msg.pcAudioEnabled === 'boolean') this.pcAudioEnabled = msg.pcAudioEnabled;
    if (typeof msg.routeWindowsToQuest === 'boolean') this.routeWindowsToQuest = msg.routeWindowsToQuest;
    if (typeof msg.selectedRenderDeviceId === 'string') this.selectedRenderDeviceId = msg.selectedRenderDeviceId;
    if (typeof msg.defaultRenderName === 'string') this.defaultRenderName = msg.defaultRenderName;
    if (typeof msg.defaultCaptureName === 'string') this.defaultCaptureName = msg.defaultCaptureName;
    if (typeof msg.questMicRoutedToWindows === 'boolean') this.questMicRoutedToWindows = msg.questMicRoutedToWindows;
  }

  getStatus() {
    const activeStreams = [];
    let anyActive = false;
    let totalFps = 0;
    let primaryCfg = this.defaultStreamConfig;

    for (const s of this.streams.values()) {
      const active = Boolean(s.proc && !s.proc.killed && s.proc.exitCode === null);
      if (active) anyActive = true;
      if (s.monitorIndex === 0) primaryCfg = s.config;
      if (s.fps > totalFps) totalFps = s.fps;
      activeStreams.push({
        monitorIndex: s.monitorIndex,
        active,
        backend: s.captureBackend,
        clients: s.clients.size,
        fps: s.fps,
        framesSent: s.framesSent,
        config: s.config
      });
    }

    return {
      winBridgeConnected: Boolean(this.winSocket && this.winSocket.readyState === WebSocket.OPEN),
      desktopClients: this.desktopClients.size,
      nativeClients: this.nativeClients.size,
      monitors: this.monitors,
      virtualDisplayDriver: getVirtualDisplayStatus(),
      streams: activeStreams,
      audioDevices: this.audioDevices,
      selectedAudioDevice: this.selectedAudioDevice,
      renderDevices: this.renderDevices,
      captureDevices: this.captureDevices,
      pcAudioEnabled: this.pcAudioEnabled,
      routeWindowsToQuest: this.routeWindowsToQuest,
      selectedRenderDeviceId: this.selectedRenderDeviceId,
      defaultRenderName: this.defaultRenderName,
      defaultCaptureName: this.defaultCaptureName,
      questMicRoutedToWindows: this.questMicRoutedToWindows,
      monitorSleeping: this.monitorSleeping,
      videoMode: this.videoMode,
      h264Supported: Boolean(MODERN_FFMPEG),
      h264Active: anyActive,
      h264Config: primaryCfg,
      h264FramesSent: this.h264FramesSent,
      captureConfig: this.captureConfig,
      micPassthroughEnabled: this.micPassthroughEnabled,
      fps: this.fps || totalFps,
      pcmChunksForwarded: this.pcmChunksForwarded,
      pcAudioPacketsForwarded: this.pcAudioPacketsForwarded
    };
  }

  stop() {
    for (const s of this.streams.values()) {
      this.#stopStreamEncoder(s);
      s.clients.clear();
    }
    this.streams.clear();
    for (const c of this.nativeClients) {
      try { c.close(); } catch {}
    }
    this.nativeClients.clear();
    for (const c of this.desktopClients) {
      try { c.close(); } catch {}
    }
    this.desktopClients.clear();
    if (this.winSocket) {
      try { this.winSocket.close(); } catch {}
      this.winSocket = null;
    }
    if (this.proc) {
      try { this.proc.kill(); } catch {}
      this.proc = null;
    }
  }
}

function computePcm16Rms(buf) {
  const samples = Math.floor(buf.length / 2);
  if (samples === 0) return 0;
  let sumSq = 0;
  for (let i = 0; i + 1 < buf.length; i += 2) {
    const v = buf.readInt16LE(i) / 32768;
    sumSq += v * v;
  }
  return Math.sqrt(sumSq / samples);
}
