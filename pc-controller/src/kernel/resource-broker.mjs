import { buildRoomColliders } from '../sdk/room-physics.mjs';

const NEUTRAL_LUT = { enabled: false, tint: [1, 1, 1], brightness: 1.0, contrast: 1.0 };
const DEFAULT_LIGHTING = {
  sunDirection: [0.45, -0.78, 0.42],
  sunColor: [1.0, 0.96, 0.90],
  sunIntensity: 2.8,
  ambientColor: [0.68, 0.76, 0.85],
  ambientIntensity: 0.72
};
const EARTH_GRAVITY = [0, -9.81, 0];

/**
 * Arbitrates shared Quest 3 hardware APIs across coexisting PC apps:
 * - Caches MRUK room scans once on PC
 * - Ref-counts telemetry, depth, room mesh, sensors, mic, body tracking, locomotion & input
 * - Stacks room-wide environment settings so closing an app restores cleanly
 * - Tracks live panel (16) and video surface (8) slot budgets
 */
export class ResourceBroker {
  constructor({ bridge, maxPanels = 16, maxVideos = 8 } = {}) {
    this.bridge = bridge;
    this.maxPanels = maxPanels;
    this.maxVideos = maxVideos;

    this.roomCache = null; // { raw, colliders, loadedAt }
    this.roomLoadPromise = null;

    this.telemetryLeases = new Map();
    this.depthLeases = new Map();
    this.roomMeshLeases = new Map();
    this.sensorLeases = new Map();
    this.micLeases = new Map();
    this.bodyLeases = new Map();
    this.locomotionLeases = new Map();
    this.inputLeases = new Map();

    // appName -> { seq, passthrough, skybox, passthroughLut, lighting, gravity, debugLines }
    this.envStack = new Map();
    this._envSeq = 0;

    // App SDK registry (for live panel/video/entity counts)
    this._appSdks = new Map();

    // Last applied hardware signatures (deduplicate redundant shell RPCs)
    this._applied = {
      telemetrySig: null,
      depthMode: 'off',
      roomMeshSig: null,
      sensorsSig: null,
      micActive: false,
      bodyActive: false,
      locomotion: true,
      inputSig: null,
      passthrough: true,
      skyboxActive: false,
      lutActive: false,
      lightingDirty: false,
      gravitySig: null
    };

    if (this.bridge) {
      this.bridge.on('quest.disconnected', () => {
        this.roomCache = null;
        this.roomLoadPromise = null;
        this.#resetAppliedSignatures();
      });
    }
  }

  registerSdk(appName, sdk) {
    if (appName && sdk) this._appSdks.set(appName, sdk);
  }

  unregisterSdk(appName) {
    if (appName) this._appSdks.delete(appName);
  }

  #resetAppliedSignatures() {
    this._applied.telemetrySig = null;
    this._applied.depthMode = 'off';
    this._applied.roomMeshSig = null;
    this._applied.sensorsSig = null;
    this._applied.micActive = false;
    this._applied.bodyActive = false;
    this._applied.locomotion = true;
    this._applied.inputSig = null;
    this._applied.skyboxActive = false;
    this._applied.lutActive = false;
    this._applied.lightingDirty = false;
    this._applied.gravitySig = null;
  }

  #send(action, params = {}, timeoutMs = 15000) {
    if (!this.bridge || !this.bridge.isQuestConnected()) {
      return Promise.resolve({ skipped: true, offline: true });
    }
    return this.bridge.sendCommand(action, params, timeoutMs).catch(() => ({ ok: false }));
  }

  // ---------------- Room Cache ----------------
  async getRoom(appName, { load = false, forceReload = false } = {}) {
    if (!forceReload && this.roomCache) {
      if (!load || this.roomCache.raw?.rooms?.length > 0) {
        return { ...this.roomCache.raw, colliders: this.roomCache.colliders, cached: true };
      }
    }
    if (!forceReload && this.roomLoadPromise) {
      const res = await this.roomLoadPromise;
      return { ...res.raw, colliders: res.colliders, cached: true };
    }

    this.roomLoadPromise = (async () => {
      let raw = await this.bridge.sendCommand('room.query', {}, 20000).catch(() => ({ rooms: [], anchors: [] }));
      if ((load || forceReload) && (!raw?.rooms?.length || forceReload)) {
        const loaded = await this.bridge.sendCommand('room.load', {}, 25000).catch(() => null);
        if (loaded) raw = loaded;
      }
      const colliders = buildRoomColliders(raw);
      this.roomCache = { raw, colliders, loadedAt: Date.now() };
      return this.roomCache;
    })();

    try {
      const entry = await this.roomLoadPromise;
      return { ...entry.raw, colliders: entry.colliders, cached: false };
    } finally {
      this.roomLoadPromise = null;
    }
  }

  invalidateRoomCache() {
    this.roomCache = null;
  }

  // ---------------- Ref-Counted Telemetry ----------------
  async configureTelemetry(appName, opts = {}) {
    const patch = {
      rateHz: typeof opts.rateHz === 'number' ? Math.max(0, Math.min(90, opts.rateHz)) : 20,
      head: opts.head ?? true,
      controllers: opts.controllers ?? true,
      hands: opts.hands ?? false,
      physicsBodies: opts.physicsBodies ?? false,
      trackers: opts.trackers ?? false,
      inputEvents: opts.inputEvents ?? true
    };
    if (patch.rateHz === 0) {
      this.telemetryLeases.delete(appName);
    } else {
      this.telemetryLeases.set(appName, patch);
    }
    return this.#reconcileTelemetry();
  }

  async #reconcileTelemetry() {
    let eff;
    if (this.telemetryLeases.size === 0) {
      eff = { rateHz: 15, head: true, controllers: true, hands: false, physicsBodies: false, trackers: false, inputEvents: true };
    } else {
      eff = { rateHz: 0, head: false, controllers: false, hands: false, physicsBodies: false, trackers: false, inputEvents: false };
      for (const l of this.telemetryLeases.values()) {
        eff.rateHz = Math.max(eff.rateHz, l.rateHz);
        eff.head = eff.head || l.head;
        eff.controllers = eff.controllers || l.controllers;
        eff.hands = eff.hands || l.hands;
        eff.physicsBodies = eff.physicsBodies || l.physicsBodies;
        eff.trackers = eff.trackers || l.trackers;
        eff.inputEvents = eff.inputEvents || l.inputEvents;
      }
    }
    const sig = JSON.stringify(eff);
    if (sig === this._applied.telemetrySig) return eff;
    this._applied.telemetrySig = sig;
    await this.#send('telemetry.configure', eff);
    return eff;
  }

  // ---------------- Depth & Room Procedural Mesh ----------------
  async setDepthMode(appName, mode = 'off') {
    const clean = (mode === 'occlusion' || mode === 'texture_only') ? mode : 'off';
    if (clean === 'off') {
      this.depthLeases.delete(appName);
    } else {
      this.depthLeases.set(appName, clean);
    }
    return this.#reconcileDepth();
  }

  async #reconcileDepth() {
    let next = 'off';
    for (const m of this.depthLeases.values()) {
      if (m === 'occlusion') { next = 'occlusion'; break; }
      if (m === 'texture_only') next = 'texture_only';
    }
    if (next === this._applied.depthMode) return { mode: next };
    this._applied.depthMode = next;
    return this.#send('env.setDepthMode', { mode: next });
  }

  async setRoomMesh(appName, opts = {}) {
    if (opts.enabled === false) {
      this.roomMeshLeases.delete(appName);
    } else {
      this.roomMeshLeases.set(appName, {
        enabled: true,
        mode: opts.mode || 'occlusion',
        physics: opts.physics !== false,
        cutHoles: opts.cutHoles !== false,
        color: opts.color || null
      });
    }
    return this.#reconcileRoomMesh();
  }

  async #reconcileRoomMesh() {
    let eff;
    if (this.roomMeshLeases.size === 0) {
      eff = { enabled: false };
    } else {
      let mode = 'occlusion';
      let physics = false;
      let cutHoles = false;
      let color = null;
      for (const l of this.roomMeshLeases.values()) {
        if (l.mode === 'tinted') { mode = 'tinted'; if (l.color) color = l.color; }
        else if (l.mode === 'physics_only' && mode === 'occlusion') { mode = 'physics_only'; }
        physics = physics || Boolean(l.physics);
        cutHoles = cutHoles || Boolean(l.cutHoles);
      }
      eff = { enabled: true, mode, physics, cutHoles, ...(color ? { color } : {}) };
    }
    const sig = JSON.stringify(eff);
    if (sig === this._applied.roomMeshSig) return eff;
    this._applied.roomMeshSig = sig;
    return this.#send('room.setProceduralMesh', eff);
  }

  // ---------------- Ref-Counted Sensors / Mic / Body / Locomotion / Input ----------------
  async startSensors(appName, opts = {}) {
    const types = Array.isArray(opts.types) && opts.types.length ? opts.types : ['accelerometer', 'gyroscope'];
    const rateHz = typeof opts.rateHz === 'number' ? Math.max(1, Math.min(100, opts.rateHz)) : 20;
    this.sensorLeases.set(appName, { types, rateHz });
    return this.#reconcileSensors();
  }

  async stopSensors(appName) {
    this.sensorLeases.delete(appName);
    return this.#reconcileSensors();
  }

  async #reconcileSensors() {
    if (this.sensorLeases.size === 0) {
      if (this._applied.sensorsSig === 'off') return { streaming: false };
      this._applied.sensorsSig = 'off';
      return this.#send('sensors.stop', {});
    }
    const types = new Set();
    let maxRate = 1;
    for (const s of this.sensorLeases.values()) {
      for (const t of s.types) types.add(t);
      maxRate = Math.max(maxRate, s.rateHz);
    }
    const cfg = { types: [...types], rateHz: maxRate };
    const sig = JSON.stringify(cfg);
    if (sig === this._applied.sensorsSig) return cfg;
    this._applied.sensorsSig = sig;
    return this.#send('sensors.start', cfg);
  }

  async startMic(appName, opts = {}) {
    this.micLeases.set(appName, { sampleRate: opts.sampleRate || 16000, chunkMs: opts.chunkMs || 40 });
    return this.#reconcileMic();
  }

  async stopMic(appName) {
    this.micLeases.delete(appName);
    return this.#reconcileMic();
  }

  async #reconcileMic() {
    const desktopMicOn = Boolean(this.bridge?.desktopBridge?.micPassthroughEnabled);
    if (this.micLeases.size === 0 && !desktopMicOn) {
      if (!this._applied.micActive) return { streaming: false };
      this._applied.micActive = false;
      return this.#send('mic.stop', {});
    }
    if (this._applied.micActive) return { streaming: true };
    let sampleRate = 16000;
    let chunkMs = 40;
    for (const m of this.micLeases.values()) {
      sampleRate = Math.max(sampleRate, m.sampleRate || 16000);
      chunkMs = Math.min(chunkMs, m.chunkMs || 40);
    }
    if (desktopMicOn) sampleRate = 48000;
    this._applied.micActive = true;
    return this.#send('mic.start', { sampleRate, chunkMs });
  }

  async configureBodyTracking(appName, opts = {}) {
    if (opts.enabled === false) {
      this.bodyLeases.delete(appName);
    } else {
      this.bodyLeases.set(appName, opts);
    }
    const want = this.bodyLeases.size > 0;
    if (want === this._applied.bodyActive) return { enabled: want };
    this._applied.bodyActive = want;
    return this.#send('body.configure', want ? [...this.bodyLeases.values()][0] : { enabled: false });
  }

  async setLocomotion(appName, enabled = true) {
    this.locomotionLeases.set(appName, Boolean(enabled));
    return this.#reconcileLocomotion();
  }

  async #reconcileLocomotion() {
    const want = !Array.from(this.locomotionLeases.values()).some((v) => v === false);
    if (want === this._applied.locomotion) return { enabled: want };
    this._applied.locomotion = want;
    return this.#send('system.setLocomotion', { enabled: want });
  }

  async configureInputCapture(appName, opts = {}) {
    if (opts.captureKeysAndGamepad === false) {
      this.inputLeases.delete(appName);
    } else {
      this.inputLeases.set(appName, true);
    }
    const want = this.inputLeases.size > 0;
    const sig = String(want);
    if (sig === this._applied.inputSig) return { captureKeysAndGamepad: want };
    this._applied.inputSig = sig;
    return this.#send('input.configure', { captureKeysAndGamepad: want });
  }

  // ---------------- Stacked Environment & Global Physics ----------------
  #getOrCreateEnvEntry(appName) {
    let e = this.envStack.get(appName);
    if (!e) {
      e = { seq: ++this._envSeq };
      this.envStack.set(appName, e);
    }
    return e;
  }

  async setPassthrough(appName, enabled) {
    const e = this.#getOrCreateEnvEntry(appName);
    e.seq = ++this._envSeq;
    e.passthrough = Boolean(enabled);
    return this.#reconcileEnvironment('passthrough');
  }

  async setSkybox(appName, opts = {}) {
    const e = this.#getOrCreateEnvEntry(appName);
    e.seq = ++this._envSeq;
    e.skybox = opts?.clear ? null : opts;
    return this.#reconcileEnvironment('skybox');
  }

  async setPassthroughLut(appName, opts = {}) {
    const e = this.#getOrCreateEnvEntry(appName);
    e.seq = ++this._envSeq;
    e.passthroughLut = opts?.enabled === false ? null : opts;
    return this.#reconcileEnvironment('passthroughLut');
  }

  async setLighting(appName, opts = {}) {
    const e = this.#getOrCreateEnvEntry(appName);
    e.seq = ++this._envSeq;
    e.lighting = opts;
    return this.#reconcileEnvironment('lighting');
  }

  async configurePhysics(appName, opts = {}) {
    const e = this.#getOrCreateEnvEntry(appName);
    e.seq = ++this._envSeq;
    e.gravity = opts.gravity || EARTH_GRAVITY;
    e.debugLines = Boolean(opts.debugLines);
    return this.#reconcileEnvironment('physics');
  }

  async #reconcileEnvironment(onlyField = null) {
    const ordered = [...this.envStack.values()].sort((a, b) => b.seq - a.seq);
    const pick = (key) => {
      for (const e of ordered) {
        if (key in e && e[key] !== undefined) return e[key];
      }
      return undefined;
    };

    const res = {};
    if (!onlyField || onlyField === 'passthrough') {
      const pt = pick('passthrough');
      const nextPt = pt !== undefined ? pt : true;
      if (nextPt !== this._applied.passthrough || onlyField === 'passthrough') {
        this._applied.passthrough = nextPt;
        res.passthrough = await this.#send('env.setPassthrough', { enabled: nextPt });
      }
    }

    if (!onlyField || onlyField === 'skybox') {
      const sb = pick('skybox');
      if (sb) {
        this._applied.skyboxActive = true;
        res.skybox = await this.#send('env.setSkybox', sb);
      } else if (this._applied.skyboxActive || onlyField === 'skybox') {
        this._applied.skyboxActive = false;
        res.skybox = await this.#send('env.setSkybox', { clear: true });
      }
    }

    if (!onlyField || onlyField === 'passthroughLut') {
      const lut = pick('passthroughLut');
      if (lut) {
        this._applied.lutActive = true;
        res.passthroughLut = await this.#send('env.setPassthroughLut', lut);
      } else if (this._applied.lutActive || onlyField === 'passthroughLut') {
        this._applied.lutActive = false;
        res.passthroughLut = await this.#send('env.setPassthroughLut', NEUTRAL_LUT);
      }
    }

    if (!onlyField || onlyField === 'lighting') {
      const lighting = pick('lighting');
      if (lighting) {
        this._applied.lightingDirty = true;
        res.lighting = await this.#send('env.setLighting', lighting);
      } else if (this._applied.lightingDirty) {
        this._applied.lightingDirty = false;
        res.lighting = await this.#send('env.setLighting', DEFAULT_LIGHTING);
      }
    }

    if (!onlyField || onlyField === 'physics') {
      const grav = pick('gravity');
      const dbg = pick('debugLines');
      const cfg = grav ? { gravity: grav, debugLines: Boolean(dbg) } : (this._applied.gravitySig ? { gravity: EARTH_GRAVITY, debugLines: false } : null);
      if (cfg) {
        const sig = JSON.stringify(cfg);
        if (sig !== this._applied.gravitySig || onlyField === 'physics') {
          this._applied.gravitySig = sig;
          res.physics = await this.#send('physics.configure', cfg);
        }
      }
    }
    return res;
  }

  // ---------------- Cleanup & Diagnostics ----------------
  async releaseApp(appName) {
    this.telemetryLeases.delete(appName);
    this.depthLeases.delete(appName);
    this.roomMeshLeases.delete(appName);
    this.sensorLeases.delete(appName);
    this.micLeases.delete(appName);
    this.bodyLeases.delete(appName);
    this.locomotionLeases.delete(appName);
    this.inputLeases.delete(appName);
    this.envStack.delete(appName);
    this._appSdks.delete(appName);

    await Promise.all([
      this.#reconcileTelemetry(),
      this.#reconcileDepth(),
      this.#reconcileRoomMesh(),
      this.#reconcileSensors(),
      this.#reconcileMic(),
      this.#reconcileLocomotion(),
      this.#reconcileEnvironment(),
      this.bodyLeases.size === 0 && this._applied.bodyActive
        ? (() => { this._applied.bodyActive = false; return this.#send('body.configure', { enabled: false }); })()
        : Promise.resolve()
    ]).catch(() => {});
  }

  getUsage() {
    let panelsUsed = 0;
    let videosUsed = 0;
    let entitiesUsed = 0;
    let lightsUsed = 0;
    const perApp = {};

    for (const [name, sdk] of this._appSdks.entries()) {
      const o = sdk.getOwnedCounts?.() || { entities: 0, panels: 0, videos: 0, lights: 0 };
      panelsUsed += o.panels;
      videosUsed += o.videos;
      entitiesUsed += o.entities;
      lightsUsed += o.lights;
      perApp[name] = o;
    }

    return {
      panelsUsed,
      maxPanels: this.maxPanels,
      videosUsed,
      maxVideos: this.maxVideos,
      entitiesUsed,
      lightsUsed,
      telemetryHz: this._applied.telemetrySig ? JSON.parse(this._applied.telemetrySig).rateHz : 15,
      depthMode: this._applied.depthMode,
      roomCached: Boolean(this.roomCache),
      sensorsActive: this.sensorLeases.size > 0,
      micLeases: this.micLeases.size,
      bodyTrackingActive: this._applied.bodyActive,
      locomotionEnabled: this._applied.locomotion,
      envOwners: [...this.envStack.keys()],
      perApp
    };
  }
}
