import path from 'node:path';
import { AppPersistence } from './persistence.mjs';
import { ButtonBits, clampToRoom, getRoomWalls, quatFromForward, vecDot, vecScale, vecSub } from './room-physics.mjs';

export { ButtonBits };

/**
 * Ergonomic PC-side SDK exposing every native Quest 3 shell capability to modular apps,
 * with automatic per-app ID scoping, self-contained app assets/data paths,
 * shared hardware brokering, and decoupled `sdk.world` cross-app events.
 */
export class QuestSdk {
  constructor({
    bridge,
    assetWatcher,
    dataDir,
    assetsDir = null,
    appName = 'global',
    appDir = null,
    persistenceFile = null,
    kernel = null,
    scoped = Boolean(kernel)
  }) {
    this.bridge = bridge;
    this.assetWatcher = assetWatcher;
    this.dataDir = dataDir;
    this.assetsDir = assetsDir;
    this.appName = appName;
    this.appDir = appDir ? path.resolve(appDir) : null;
    this.appDataDir = this.appDir ? path.join(this.appDir, 'data') : dataDir;
    this.appAssetsDir = this.appDir ? path.join(this.appDir, 'assets') : assetsDir;
    this.kernel = kernel;
    this.scoped = Boolean(scoped);

    const resolvedPersistence = persistenceFile || (this.appDir ? path.join(this.appDir, 'data', 'state.json') : null);
    this.persistence = new AppPersistence(
      dataDir,
      appName,
      resolvedPersistence
    );

    this._listeners = [];
    this._idSeq = 0;
    this._owned = {
      entities: new Set(),
      panels: new Set(),
      videos: new Set(),
      lights: new Set(),
      constraints: new Set()
    };

    if (this.kernel?.broker && this.scoped) {
      this.kernel.broker.registerSdk(this.appName, this);
    }
  }

  cmd(action, params = {}, timeoutMs = 15000) {
    return this.bridge.sendCommand(action, params, timeoutMs);
  }

  #scopeId(rawId, fallbackPrefix = 'obj') {
    const cleanRaw = rawId !== undefined && rawId !== null && String(rawId).trim() !== ''
      ? String(rawId).trim()
      : `${fallbackPrefix}-${++this._idSeq}`;
    if (!this.scoped) return cleanRaw;
    const prefix = `${this.appName}:`;
    return cleanRaw.startsWith(prefix) ? cleanRaw : `${prefix}${cleanRaw}`;
  }

  #scopeOptional(rawId) {
    if (rawId === undefined || rawId === null || String(rawId).trim() === '') return rawId;
    return this.#scopeId(String(rawId).trim());
  }

  #unscopeId(globalId) {
    if (!this.scoped || typeof globalId !== 'string') return globalId;
    const prefix = `${this.appName}:`;
    return globalId.startsWith(prefix) ? globalId.slice(prefix.length) : globalId;
  }

  getOwnedCounts() {
    return {
      entities: this._owned.entities.size,
      panels: this._owned.panels.size,
      videos: this._owned.videos.size,
      lights: this._owned.lights.size,
      constraints: this._owned.constraints.size
    };
  }

  on(eventName, handler) {
    let wrapped = handler;
    if (this.scoped && (eventName === 'panel.message' || eventName === 'entity.pointer' || eventName === 'video.state')) {
      const prefix = `${this.appName}:`;
      wrapped = (data, ts) => {
        if (!data || typeof data !== 'object') return;
        if (eventName === 'panel.message') {
          if (typeof data.panelId !== 'string' || !data.panelId.startsWith(prefix)) return;
          handler({ ...data, panelId: this.#unscopeId(data.panelId), globalPanelId: data.panelId }, ts);
          return;
        }
        if (typeof data.id === 'string') {
          if (!data.id.startsWith(prefix)) return;
          handler({ ...data, id: this.#unscopeId(data.id), globalId: data.id }, ts);
          return;
        }
        handler(data, ts);
      };
    }

    this.bridge.on(eventName, wrapped);
    this._listeners.push({ eventName, handler: wrapped, original: handler });
    return () => this.off(eventName, handler);
  }

  off(eventName, handler) {
    for (let i = this._listeners.length - 1; i >= 0; i--) {
      const item = this._listeners[i];
      if (item.eventName === eventName && (item.original === handler || item.handler === handler)) {
        this.bridge.off(eventName, item.handler);
        this._listeners.splice(i, 1);
      }
    }
  }

  disposeListeners() {
    for (const { eventName, handler } of this._listeners) {
      this.bridge.off(eventName, handler);
    }
    this._listeners = [];
  }

  async cleanupOwned() {
    this.disposeListeners();
    this.kernel?.worldBus?.removeOwner(this.appName);

    if (this.bridge.isQuestConnected()) {
      for (const id of [...this._owned.constraints]) {
        await this.cmd('physics.removeConstraint', { id }).catch(() => {});
      }
      for (const id of [...this._owned.entities]) {
        await this.cmd('entity.destroy', { id }).catch(() => {});
      }
      for (const id of [...this._owned.lights]) {
        await this.cmd('light.destroy', { id }).catch(() => {});
      }
      for (const id of [...this._owned.panels]) {
        await this.cmd('panel.destroy', { id }).catch(() => {});
      }
      for (const id of [...this._owned.videos]) {
        await this.cmd('video.destroy', { id }).catch(() => {});
      }
    }

    this._owned.constraints.clear();
    this._owned.entities.clear();
    this._owned.lights.clear();
    this._owned.panels.clear();
    this._owned.videos.clear();

    if (this.kernel?.broker && this.scoped) {
      await this.kernel.broker.releaseApp(this.appName).catch(() => {});
    }
  }

  isConnected() {
    return this.bridge.isQuestConnected();
  }

  latestTelemetry() {
    return this.bridge.latestTelemetry;
  }

  #encodeRelUrlPath(relPath) {
    const raw = String(relPath).replace(/^\/+/, '');
    const suffixIdx = raw.search(/[?#]/);
    const pathname = suffixIdx >= 0 ? raw.slice(0, suffixIdx) : raw;
    const suffix = suffixIdx >= 0 ? raw.slice(suffixIdx) : '';
    const encodedPath = pathname.split('/').map(encodeURIComponent).join('/');
    return `${encodedPath}${suffix}`;
  }

  assetUrl(relPath) {
    return `http://localhost:${this.bridge.port}/assets/${this.#encodeRelUrlPath(relPath)}`;
  }

  appUrl(relPath) {
    return `http://localhost:${this.bridge.port}/apps/${encodeURIComponent(this.appName)}/${this.#encodeRelUrlPath(relPath)}`;
  }

  appAssetUrl(relPath) {
    const clean = String(relPath).replace(/^\/+/, '');
    return this.appUrl(clean.startsWith('assets/') ? clean : `assets/${clean}`);
  }

  listAssets() {
    return this.assetWatcher ? this.assetWatcher.list() : [];
  }

  /**
   * Computes a world pose `distanceMeters` directly in front of the current head pose (level yaw).
   * Meta Spatial SDK uses +Z as Forward, +Y as Up, +X as Right.
   */
  async poseInFrontOfHead(distanceMeters = 1.5, yOffset = 0.0) {
    let head = this.bridge.latestTelemetry?.head;
    if (!head && this.isConnected()) {
      try {
        const info = await this.system.info();
        head = info?.headPose;
      } catch {}
    }

    const validHead = Boolean(
      head &&
      Array.isArray(head.position) &&
      Array.isArray(head.rotation) &&
      !(Math.hypot(head.position[0], head.position[2]) < 0.001 && Math.abs(head.position[1]) < 0.05)
    );

    if (!validHead) {
      return {
        position: [0, Number((1.35 + yOffset).toFixed(4)), distanceMeters],
        rotation: [0, 0, 0, 1]
      };
    }

    const [px, py, pz] = head.position;
    const [qx, qy, qz, qw] = head.rotation;

    const fx = 2 * (qx * qz + qw * qy);
    const fz = 1 - 2 * (qx * qx + qy * qy);
    const len = Math.hypot(fx, fz) || 1;
    const nx = fx / len;
    const nz = fz / len;

    const yaw = Math.atan2(nx, nz);
    const half = yaw * 0.5;
    return {
      position: [
        Number((px + nx * distanceMeters).toFixed(4)),
        Number((py + yOffset).toFixed(4)),
        Number((pz + nz * distanceMeters).toFixed(4))
      ],
      rotation: [0, Number(Math.sin(half).toFixed(5)), 0, Number(Math.cos(half).toFixed(5))]
    };
  }

  /**
   * Like poseInFrontOfHead(), but ray-clamps distance and position against MRUK room walls so
   * panels and screens never spawn behind walls or outside room bounds.
   */
  async safePoseInFrontOfHead(distanceMeters = 1.15, yOffset = 0.0, { roomEnv = null, leftOffset = 0.0, margin = 0.30 } = {}) {
    let head = this.bridge.latestTelemetry?.head;
    if (!head && this.isConnected()) {
      try {
        const info = await this.system.info();
        head = info?.headPose;
      } catch {}
    }

    const validHead = Boolean(
      head &&
      Array.isArray(head.position) &&
      Array.isArray(head.rotation) &&
      !(Math.hypot(head.position[0], head.position[2]) < 0.001 && Math.abs(head.position[1]) < 0.05)
    );

    const [px, py, pz] = validHead ? head.position : [0, 1.35, 0];
    const [qx, qy, qz, qw] = validHead ? head.rotation : [0, 0, 0, 1];
    const fx = 2 * (qx * qz + qw * qy);
    const fz = 1 - 2 * (qx * qx + qy * qy);
    const len = Math.hypot(fx, fz) || 1;
    const nx = fx / len;
    const nz = fz / len;
    const leftX = -nz;
    const leftZ = nx;

    let safeDist = distanceMeters;
    if (roomEnv) {
      let minWallDist = Infinity;
      for (const w of getRoomWalls(roomEnv)) {
        const toHead = vecSub([px, py, pz], w.position);
        const wn = vecDot(w.normal, toHead) >= 0 ? w.normal : vecScale(w.normal, -1);
        const denom = nx * wn[0] + nz * wn[2];
        if (denom < -1e-4) {
          const t = ((w.position[0] - px) * wn[0] + (w.position[2] - pz) * wn[2]) / denom;
          if (t > 0.1) {
            const hx = px + nx * t;
            const hz = pz + nz * t;
            const distFromWallCenter = Math.hypot(hx - w.position[0], hz - w.position[2]);
            if (distFromWallCenter <= w.width * 0.5 + 0.35 && t < minWallDist) {
              minWallDist = t;
            }
          }
        }
      }
      if (Number.isFinite(minWallDist)) {
        safeDist = Math.max(0.62, Math.min(distanceMeters, minWallDist - margin));
      }
    }

    const floorY = roomEnv?.floorY ?? 0.0;
    let pos = [
      px + nx * safeDist + leftX * leftOffset,
      Math.max(floorY + 0.65, py + yOffset),
      pz + nz * safeDist + leftZ * leftOffset
    ];
    if (roomEnv) {
      pos = clampToRoom(pos, roomEnv, Math.min(0.24, margin));
      pos[1] = Math.max(floorY + 0.65, pos[1]);
    }

    const yaw = Math.atan2(nx, nz);
    const half = yaw * 0.5;
    return {
      position: pos.map((n) => Number(n.toFixed(4))),
      rotation: [0, Number(Math.sin(half).toFixed(5)), 0, Number(Math.cos(half).toFixed(5))]
    };
  }

  poseLookingAt(pos, targetPos) {
    const dir = vecSub(targetPos, pos);
    dir[1] = 0;
    return {
      position: pos.map((n) => Number(n.toFixed(4))),
      rotation: quatFromForward(dir)
    };
  }

  // ---------------- System ----------------
  system = {
    ping: () => this.cmd('system.ping'),
    info: () => this.cmd('system.info'),
    requestPermissions: (permissions) => this.cmd('system.requestPermissions', { permissions }),
    setPerformanceLevel: (level = 'sustained_high') => this.cmd('system.setPerformanceLevel', { level }),
    setVolume: (volume = 0.7) => this.cmd('system.setVolume', { volume }),
    setLocomotion: (enabled = true) => this.kernel?.broker
      ? this.kernel.broker.setLocomotion(this.appName, enabled)
      : this.cmd('system.setLocomotion', { enabled: Boolean(enabled) }),
    configureIsdk: (opts) => this.cmd('system.configureIsdk', opts)
  };

  grab = {
    configure: (opts) => this.cmd('grab.configure', opts)
  };

  env = {
    setPassthrough: (enabled) => this.kernel?.broker
      ? this.kernel.broker.setPassthrough(this.appName, enabled)
      : this.cmd('env.setPassthrough', { enabled: Boolean(enabled) }),
    setDepthOcclusion: (enabled) => this.kernel?.broker
      ? this.kernel.broker.setDepthMode(this.appName, enabled ? 'occlusion' : 'off')
      : this.cmd('env.setDepthOcclusion', { enabled: Boolean(enabled) }),
    setDepthMode: (mode = 'occlusion') => this.kernel?.broker
      ? this.kernel.broker.setDepthMode(this.appName, mode)
      : this.cmd('env.setDepthMode', { mode }),
    setPassthroughLut: (opts) => this.kernel?.broker
      ? this.kernel.broker.setPassthroughLut(this.appName, opts)
      : this.cmd('env.setPassthroughLut', opts),
    setIbl: (p) => this.cmd('env.setIbl', { path: p }),
    setLighting: (opts) => this.kernel?.broker
      ? this.kernel.broker.setLighting(this.appName, opts)
      : this.cmd('env.setLighting', opts),
    setSkybox: (opts) => this.kernel?.broker
      ? this.kernel.broker.setSkybox(this.appName, opts)
      : this.cmd('env.setSkybox', opts),
    setViewOrigin: (position, yawDeg = 0) => this.cmd('env.setViewOrigin', { position, yawDeg })
  };

  light = {
    create: async (opts) => {
      const id = this.#scopeId(opts?.id, 'light');
      const payload = { ...opts, id };
      if (payload.followId) payload.followId = this.#scopeOptional(payload.followId);
      const res = await this.cmd('light.create', payload);
      this._owned.lights.add(id);
      return { ...res, id: this.#unscopeId(id), globalId: id };
    },
    update: (opts) => this.cmd('light.update', { ...opts, id: this.#scopeOptional(opts?.id) }),
    setMotion: (opts) => {
      const payload = { ...opts, id: this.#scopeOptional(opts?.id) };
      if (payload.followId) payload.followId = this.#scopeOptional(payload.followId);
      return this.cmd('light.setMotion', payload);
    },
    clearMotion: (id) => this.cmd('light.clearMotion', { id: this.#scopeOptional(id) }),
    destroy: async (id) => {
      const gid = this.#scopeOptional(id);
      const res = await this.cmd('light.destroy', { id: gid });
      this._owned.lights.delete(gid);
      return res;
    },
    clearAll: async () => {
      if (!this.scoped) return this.cmd('light.clearAll', {});
      let cleared = 0;
      for (const id of [...this._owned.lights]) {
        await this.cmd('light.destroy', { id }).catch(() => {});
        this._owned.lights.delete(id);
        cleared++;
      }
      return { clearedLights: cleared };
    }
  };

  motion = {
    setTimeScale: (scale = 1.0) => this.cmd('motion.setTimeScale', { scale })
  };

  debug = {
    drawLine: (from, to, color = '#38bdf8', frames = 30) =>
      this.cmd('debug.drawLine', { from, to, color, frames })
  };

  telemetry = {
    configure: (opts) => this.kernel?.broker
      ? this.kernel.broker.configureTelemetry(this.appName, opts)
      : this.cmd('telemetry.configure', opts)
  };

  input = {
    configure: (opts) => this.kernel?.broker
      ? this.kernel.broker.configureInputCapture(this.appName, opts)
      : this.cmd('input.configure', opts)
  };

  entity = {
    spawn: async (opts) => {
      const globalId = this.#scopeId(opts?.id, 'ent');
      const localId = this.#unscopeId(globalId);
      const { tags, ...rest } = opts || {};
      const payload = {
        ...rest,
        id: globalId,
        ...(rest.parentId ? { parentId: this.#scopeOptional(rest.parentId) } : {})
      };
      const res = await this.cmd('entity.spawn', payload);
      this._owned.entities.add(globalId);
      this.kernel?.worldBus?.registerObject({
        globalId,
        localId,
        ownerApp: this.appName,
        kind: 'entity',
        tags: tags || [],
        pose: opts?.pose || null
      });
      return { ...res, id: this.scoped ? localId : globalId, globalId };
    },
    spawnMesh: async (opts) => {
      const globalId = this.#scopeId(opts?.id, 'mesh');
      const localId = this.#unscopeId(globalId);
      const { tags, ...rest } = opts || {};
      const payload = {
        ...rest,
        id: globalId,
        ...(rest.parentId ? { parentId: this.#scopeOptional(rest.parentId) } : {})
      };
      const res = await this.cmd('entity.spawnMesh', payload);
      this._owned.entities.add(globalId);
      this.kernel?.worldBus?.registerObject({
        globalId,
        localId,
        ownerApp: this.appName,
        kind: 'entity',
        tags: tags || [],
        pose: opts?.pose || null
      });
      return { ...res, id: this.scoped ? localId : globalId, globalId };
    },
    update: (opts) => {
      const globalId = this.#scopeOptional(opts?.id);
      const payload = {
        ...opts,
        id: globalId,
        ...(opts?.parentId ? { parentId: this.#scopeOptional(opts.parentId) } : {})
      };
      if (opts?.pose && globalId) {
        this.kernel?.worldBus?.updateObjectPose(globalId, opts.pose);
      }
      if (opts?.noReply) {
        const ws = this.bridge.questSocket;
        if (ws && ws.readyState === 1) {
          ws.send(JSON.stringify({ v: 1, type: 'cmd', id: '', action: 'entity.update', params: payload }));
        }
        return Promise.resolve({ id: this.#unscopeId(globalId), queued: true });
      }
      return this.cmd('entity.update', payload);
    },
    batchUpdate: (updates, opts = {}) => {
      const scopedUpdates = Array.isArray(updates)
        ? updates.map((u) => {
          const gid = this.#scopeOptional(u?.id);
          if (u?.pose && gid) this.kernel?.worldBus?.updateObjectPose(gid, u.pose);
          return {
            ...u,
            id: gid,
            ...(u?.parentId ? { parentId: this.#scopeOptional(u.parentId) } : {})
          };
        })
        : [];
      return this.cmd('entity.batchUpdate', { updates: scopedUpdates, ...opts });
    },
    setMotion: (opts) => {
      const payload = { ...opts, id: this.#scopeOptional(opts?.id) };
      if (payload.orbit?.centerId) {
        payload.orbit = { ...payload.orbit, centerId: this.#scopeOptional(payload.orbit.centerId) };
      }
      return this.cmd('entity.setMotion', payload);
    },
    clearMotion: (id) => this.cmd('entity.clearMotion', { id: this.#scopeOptional(id) }),
    animate: (opts) => this.cmd('entity.animate', { ...opts, id: this.#scopeOptional(opts?.id) }),
    setNodePose: (id, nodeNameOrIndex, pose) => {
      const gid = this.#scopeOptional(id);
      return this.cmd('entity.setNodePose', typeof nodeNameOrIndex === 'number'
        ? { id: gid, nodeIndex: nodeNameOrIndex, pose }
        : { id: gid, nodeName: nodeNameOrIndex, pose });
    },
    setNodePoses: (id, nodes, opts = {}) => {
      const payload = { id: this.#scopeOptional(id), nodes, ...opts };
      if (opts.noReply) {
        const ws = this.bridge.questSocket;
        if (ws && ws.readyState === 1) {
          ws.send(JSON.stringify({ v: 1, type: 'cmd', id: '', action: 'entity.setNodePoses', params: payload }));
        }
        return Promise.resolve({ id: this.#unscopeId(payload.id), applied: nodes.length, queued: true });
      }
      return this.cmd('entity.setNodePoses', payload);
    },
    getNodePoses: (id, nodes) => this.cmd('entity.getNodePoses', { id: this.#scopeOptional(id), ...(nodes ? { nodes } : {}) }),
    listNodes: (id) => this.cmd('entity.listNodes', { id: this.#scopeOptional(id) }),
    destroy: async (id) => {
      const gid = this.#scopeOptional(id);
      const res = await this.cmd('entity.destroy', { id: gid });
      this._owned.entities.delete(gid);
      this.kernel?.worldBus?.unregisterObject(gid);
      return res;
    },
    list: async () => {
      const res = await this.cmd('entity.list');
      if (!this.scoped || !Array.isArray(res?.entities)) return res;
      const prefix = `${this.appName}:`;
      return {
        ...res,
        entities: res.entities
          .filter((e) => typeof e.id === 'string' && e.id.startsWith(prefix))
          .map((e) => ({ ...e, id: this.#unscopeId(e.id), globalId: e.id }))
      };
    },
    clear: async (opts = {}) => {
      if (!this.scoped) return this.cmd('scene.clear', opts);
      let clearedEntities = 0;
      let clearedPanels = 0;
      let clearedVideos = 0;
      let clearedLights = 0;

      for (const id of [...this._owned.constraints]) {
        await this.cmd('physics.removeConstraint', { id }).catch(() => {});
        this._owned.constraints.delete(id);
      }
      for (const id of [...this._owned.entities]) {
        await this.cmd('entity.destroy', { id }).catch(() => {});
        this._owned.entities.delete(id);
        this.kernel?.worldBus?.unregisterObject(id);
        clearedEntities++;
      }
      if (!opts.keepPanels) {
        for (const id of [...this._owned.panels]) {
          await this.cmd('panel.destroy', { id }).catch(() => {});
          this._owned.panels.delete(id);
          this.kernel?.worldBus?.unregisterObject(id);
          clearedPanels++;
        }
      }
      if (!opts.keepVideos) {
        for (const id of [...this._owned.videos]) {
          await this.cmd('video.destroy', { id }).catch(() => {});
          this._owned.videos.delete(id);
          this.kernel?.worldBus?.unregisterObject(id);
          clearedVideos++;
        }
      }
      if (!opts.keepLights) {
        for (const id of [...this._owned.lights]) {
          await this.cmd('light.destroy', { id }).catch(() => {});
          this._owned.lights.delete(id);
          clearedLights++;
        }
      }
      return { clearedEntities, clearedPanels, clearedVideos, clearedLights };
    }
  };

  physics = {
    configure: (opts) => this.kernel?.broker
      ? this.kernel.broker.configurePhysics(this.appName, opts)
      : this.cmd('physics.configure', opts),
    setBody: (opts) => this.cmd('physics.setBody', { ...opts, id: this.#scopeOptional(opts?.id) }),
    removeBody: (id) => this.cmd('physics.removeBody', { id: this.#scopeOptional(id) }),
    addConstraint: async (opts) => {
      const id = this.#scopeId(opts?.id, 'cst');
      const payload = {
        ...opts,
        id,
        entityA: this.#scopeOptional(opts?.entityA),
        entityB: this.#scopeOptional(opts?.entityB)
      };
      const res = await this.cmd('physics.addConstraint', payload);
      this._owned.constraints.add(id);
      return { ...res, id: this.#unscopeId(id), globalId: id };
    },
    removeConstraint: async (id) => {
      const gid = this.#scopeOptional(id);
      const res = await this.cmd('physics.removeConstraint', { id: gid });
      this._owned.constraints.delete(gid);
      return res;
    },
    clearConstraints: async () => {
      if (!this.scoped) return this.cmd('physics.clearConstraints', {});
      let cleared = 0;
      for (const id of [...this._owned.constraints]) {
        await this.cmd('physics.removeConstraint', { id }).catch(() => {});
        this._owned.constraints.delete(id);
        cleared++;
      }
      return { cleared };
    }
  };

  panel = {
    create: async (opts) => {
      const globalId = this.#scopeId(opts?.id, 'panel');
      const localId = this.#unscopeId(globalId);
      const { tags, ...rest } = opts || {};
      const payload = {
        ...rest,
        id: globalId,
        ...(rest.parentId ? { parentId: this.#scopeOptional(rest.parentId) } : {})
      };
      const res = await this.cmd('panel.create', payload);
      this._owned.panels.add(globalId);
      this.kernel?.worldBus?.registerObject({
        globalId,
        localId,
        ownerApp: this.appName,
        kind: 'panel',
        tags: tags || [],
        pose: opts?.pose || null
      });
      return { ...res, id: this.scoped ? localId : globalId, globalId };
    },
    update: (opts) => {
      const globalId = this.#scopeOptional(opts?.id);
      const payload = {
        ...opts,
        id: globalId,
        ...(opts?.parentId ? { parentId: this.#scopeOptional(opts.parentId) } : {})
      };
      if (opts?.pose && globalId) {
        this.kernel?.worldBus?.updateObjectPose(globalId, opts.pose);
      }
      return this.cmd('panel.update', payload);
    },
    resize: (id, width, height, extra = {}) =>
      this.cmd('panel.resize', { id: this.#scopeOptional(id), width, height, ...extra }),
    evalJs: (id, evalJs) => this.cmd('panel.update', { id: this.#scopeOptional(id), evalJs }),
    destroy: async (id) => {
      const gid = this.#scopeOptional(id);
      const res = await this.cmd('panel.destroy', { id: gid });
      this._owned.panels.delete(gid);
      this.kernel?.worldBus?.unregisterObject(gid);
      return res;
    },
    list: async () => {
      const res = await this.cmd('panel.list');
      if (!this.scoped || !Array.isArray(res?.panels)) return res;
      const prefix = `${this.appName}:`;
      return {
        ...res,
        panels: res.panels
          .filter((p) => typeof p.id === 'string' && p.id.startsWith(prefix))
          .map((p) => ({ ...p, id: this.#unscopeId(p.id), globalId: p.id }))
      };
    }
  };

  video = {
    create: async (opts) => {
      const globalId = this.#scopeId(opts?.id, 'video');
      const localId = this.#unscopeId(globalId);
      const { tags, ...rest } = opts || {};
      const payload = {
        ...rest,
        id: globalId,
        ...(rest.parentId ? { parentId: this.#scopeOptional(rest.parentId) } : {})
      };
      const res = await this.cmd('video.create', payload);
      this._owned.videos.add(globalId);
      this.kernel?.worldBus?.registerObject({
        globalId,
        localId,
        ownerApp: this.appName,
        kind: 'video',
        tags: tags || [],
        pose: opts?.pose || null
      });
      return { ...res, id: this.scoped ? localId : globalId, globalId };
    },
    update: (opts) => {
      const globalId = this.#scopeOptional(opts?.id);
      const payload = {
        ...opts,
        id: globalId,
        ...(opts?.parentId ? { parentId: this.#scopeOptional(opts.parentId) } : {})
      };
      if (opts?.pose && globalId) {
        this.kernel?.worldBus?.updateObjectPose(globalId, opts.pose);
      }
      return this.cmd('video.update', payload);
    },
    list: async () => {
      const res = await this.cmd('video.list');
      if (!this.scoped || !Array.isArray(res?.videos)) return res;
      const prefix = `${this.appName}:`;
      return {
        ...res,
        videos: res.videos
          .filter((v) => typeof v.id === 'string' && v.id.startsWith(prefix))
          .map((v) => ({ ...v, id: this.#unscopeId(v.id), globalId: v.id }))
      };
    },
    control: (opts) => this.cmd('video.control', { ...opts, id: this.#scopeOptional(opts?.id) }),
    destroy: async (id) => {
      const gid = this.#scopeOptional(id);
      const res = await this.cmd('video.destroy', { id: gid });
      this._owned.videos.delete(gid);
      this.kernel?.worldBus?.unregisterObject(gid);
      return res;
    }
  };

  audio = {
    play: (opts) => this.cmd('audio.play', opts),
    control: (opts) => this.cmd('audio.control', opts),
    stopAll: () => this.cmd('audio.stopAll', {})
  };

  tts = {
    speak: (text, opts = {}) => this.cmd('tts.speak', { text, ...opts })
  };

  stt = {
    start: (opts = {}) => this.cmd('stt.start', opts),
    stop: () => this.cmd('stt.stop', {})
  };

  room = {
    load: (opts = {}) => this.kernel?.broker
      ? this.kernel.broker.getRoom(this.appName, { load: true, forceReload: Boolean(opts?.force) })
      : this.cmd('room.load', {}, 25000),
    query: (opts = {}) => this.kernel?.broker
      ? this.kernel.broker.getRoom(this.appName, { load: Boolean(opts?.load), forceReload: Boolean(opts?.force) })
      : this.cmd('room.query', {}),
    getColliders: async (opts = {}) => {
      const r = await this.room.query({ load: opts.load !== false, force: Boolean(opts.force) });
      return r?.colliders || null;
    },
    raycast: (origin, direction, maxDistance = 10.0) =>
      this.cmd('room.raycast', { origin, direction, maxDistance }),
    requestCapture: () => this.cmd('room.requestCapture', {}, 60000),
    setProceduralMesh: (opts) => this.kernel?.broker
      ? this.kernel.broker.setRoomMesh(this.appName, opts)
      : this.cmd('room.setProceduralMesh', opts),
    enableEnvironmentRaycaster: (enabled) => this.cmd('room.enableEnvironmentRaycaster', { enabled }),
    raycastEnvironment: (origin, direction, maxDistance = 10.0) =>
      this.cmd('room.raycastEnvironment', { origin, direction, maxDistance }),
    isPointInRoom: (position, testVertical = true) =>
      this.cmd('room.isPointInRoom', { position, testVertical }),
    exportJson: () => this.cmd('room.exportJson', {}),
    importJson: (json, clearRooms = true) => this.cmd('room.importJson', { json, clearRooms })
  };

  tracker = {
    configure: (opts) => this.cmd('tracker.configure', opts),
    list: () => this.cmd('tracker.list', {})
  };

  sensors = {
    list: () => this.cmd('sensors.list', {}),
    start: (opts = {}) => this.kernel?.broker
      ? this.kernel.broker.startSensors(this.appName, opts)
      : this.cmd('sensors.start', opts),
    stop: () => this.kernel?.broker
      ? this.kernel.broker.stopSensors(this.appName)
      : this.cmd('sensors.stop', {})
  };

  body = {
    configure: (opts) => this.kernel?.broker
      ? this.kernel.broker.configureBodyTracking(this.appName, opts)
      : this.cmd('body.configure', opts)
  };

  anchor = {
    create: (opts) => this.cmd('anchor.create', opts),
    list: () => this.cmd('anchor.list', {}),
    loadAll: () => this.cmd('anchor.loadAll', {}, 25000),
    erase: (id) => this.cmd('anchor.erase', { id }),
    attach: (opts) => this.cmd('anchor.attach', { ...opts, targetId: this.#scopeOptional(opts?.targetId) })
  };

  haptics = {
    trigger: (opts) => this.cmd('haptics.trigger', opts)
  };

  mic = {
    start: (opts = {}) => this.kernel?.broker
      ? this.kernel.broker.startMic(this.appName, opts)
      : this.cmd('mic.start', opts),
    stop: () => this.kernel?.broker
      ? this.kernel.broker.stopMic(this.appName)
      : this.cmd('mic.stop', {})
  };

  camera = {
    list: () => this.cmd('camera.list', {}),
    snapshot: (opts = {}) => this.cmd('camera.snapshot', opts),
    streamStart: (opts = {}) => this.cmd('camera.streamStart', opts),
    streamStop: () => this.cmd('camera.streamStop', {})
  };

  // ---------------- Shared Spatial World Bus ----------------
  world = {
    emit: (topic, payload = {}) => {
      if (!this.kernel?.worldBus) return 0;
      return this.kernel.worldBus.emitTopic(topic, payload, { sourceApp: this.appName });
    },
    on: (topic, handler) => {
      if (!this.kernel?.worldBus) return () => {};
      return this.kernel.worldBus.onTopic(topic, handler, { ownerApp: this.appName });
    },
    onImpact: (handler) => {
      if (!this.kernel?.worldBus) return () => {};
      return this.kernel.worldBus.onImpact(this.appName, handler);
    },
    setState: (key, value) => {
      if (!this.kernel?.worldBus) return null;
      return this.kernel.worldBus.setState(key, value, { ownerApp: this.appName });
    },
    getState: (key, defaultValue = undefined) => {
      if (!this.kernel?.worldBus) return defaultValue;
      return this.kernel.worldBus.getState(key, defaultValue);
    },
    getAllState: () => this.kernel?.worldBus?.getAllState() || {},
    query: (filter = {}) => {
      if (!this.kernel?.worldBus) return [];
      return this.kernel.worldBus.query(filter);
    },
    setTags: (localId, tags = []) => {
      if (!this.kernel?.worldBus) return null;
      return this.kernel.worldBus.updateObjectTags(this.#scopeOptional(localId), tags);
    }
  };
}
