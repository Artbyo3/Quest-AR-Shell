import { EventEmitter } from 'node:events';

function splitGlobalId(id) {
  if (typeof id !== 'string') return { ownerApp: null, localId: String(id || '') };
  const idx = id.indexOf(':');
  if (idx <= 0) return { ownerApp: null, localId: id };
  return { ownerApp: id.slice(0, idx), localId: id.slice(idx + 1) };
}

/**
 * Decoupled pub/sub Event Bus, Spatial Object Tag Registry, Shared World State,
 * and cross-app `physics.collision` -> `world.impact` router.
 */
export class WorldBus extends EventEmitter {
  constructor() {
    super();
    this.objects = new Map(); // globalId -> { id, localId, ownerApp, kind, tags: Set<string>, pose, metadata }
    this.states = new Map(); // key -> { value, ownerApp, updatedAt }
    this.topicListeners = new Map(); // topic -> Set<{ ownerApp, handler }>
    this.impactListeners = new Map(); // ownerApp -> Set<handler>
    this._attachedBridge = null;
    this._onCollision = (evt) => this.#handleCollision(evt);
  }

  attachBridge(bridge) {
    if (this._attachedBridge === bridge) return;
    if (this._attachedBridge) {
      this._attachedBridge.off('physics.collision', this._onCollision);
    }
    this._attachedBridge = bridge;
    if (bridge) {
      bridge.on('physics.collision', this._onCollision);
    }
  }

  registerObject({ globalId, localId = null, ownerApp, kind = 'entity', tags = [], pose = null, metadata = {} }) {
    if (!globalId || !ownerApp) return null;
    const resolvedLocal = localId || splitGlobalId(globalId).localId;
    const tagSet = new Set(Array.isArray(tags) ? tags.map((t) => String(t).trim()).filter(Boolean) : []);
    const rec = {
      id: globalId,
      localId: resolvedLocal,
      ownerApp,
      kind,
      tags: tagSet,
      pose: pose || null,
      metadata: metadata || {},
      updatedAt: Date.now()
    };
    this.objects.set(globalId, rec);
    return rec;
  }

  updateObjectPose(globalId, pose) {
    const rec = this.objects.get(globalId);
    if (!rec || !pose) return;
    rec.pose = {
      position: Array.isArray(pose.position) ? [...pose.position] : rec.pose?.position,
      rotation: Array.isArray(pose.rotation) ? [...pose.rotation] : rec.pose?.rotation
    };
    rec.updatedAt = Date.now();
  }

  updateObjectTags(globalId, tags = []) {
    const rec = this.objects.get(globalId);
    if (!rec) return null;
    rec.tags = new Set(Array.isArray(tags) ? tags.map((t) => String(t).trim()).filter(Boolean) : []);
    rec.updatedAt = Date.now();
    return rec;
  }

  unregisterObject(globalId) {
    return this.objects.delete(globalId);
  }

  getObject(globalId) {
    const rec = this.objects.get(globalId);
    return rec ? this.#serializeObject(rec) : null;
  }

  query({ tag = null, tags = null, kind = null, ownerApp = null, near = null, radius = null } = {}) {
    const requiredTags = [];
    if (tag) requiredTags.push(String(tag));
    if (Array.isArray(tags)) {
      for (const t of tags) {
        if (t) requiredTags.push(String(t));
      }
    }

    const hasNear = Array.isArray(near) && near.length >= 3;
    const maxDist = typeof radius === 'number' && Number.isFinite(radius) ? radius : Infinity;
    const matches = [];

    for (const rec of this.objects.values()) {
      if (kind && rec.kind !== kind) continue;
      if (ownerApp && rec.ownerApp !== ownerApp) continue;
      if (requiredTags.length > 0 && !requiredTags.every((t) => rec.tags.has(t))) continue;

      let distance = null;
      if (hasNear) {
        const pos = rec.pose?.position;
        if (!Array.isArray(pos) || pos.length < 3) continue;
        distance = Math.hypot(pos[0] - near[0], pos[1] - near[1], pos[2] - near[2]);
        if (distance > maxDist) continue;
      }

      const item = this.#serializeObject(rec);
      if (distance !== null) item.distance = Number(distance.toFixed(4));
      matches.push(item);
    }

    if (hasNear) {
      matches.sort((a, b) => (a.distance ?? Infinity) - (b.distance ?? Infinity));
    }
    return matches;
  }

  onTopic(topic, handler, { ownerApp = 'global' } = {}) {
    if (!topic || typeof handler !== 'function') return () => {};
    let set = this.topicListeners.get(topic);
    if (!set) {
      set = new Set();
      this.topicListeners.set(topic, set);
    }
    const entry = { ownerApp, handler };
    set.add(entry);
    return () => {
      set.delete(entry);
      if (set.size === 0) this.topicListeners.delete(topic);
    };
  }

  emitTopic(topic, payload = {}, { sourceApp = 'kernel' } = {}) {
    if (!topic) return 0;
    const envelope = {
      topic,
      sourceApp,
      ts: Date.now(),
      payload
    };
    const set = this.topicListeners.get(topic);
    let delivered = 0;
    if (set) {
      for (const { ownerApp, handler } of [...set]) {
        try {
          handler(payload, envelope);
          delivered++;
        } catch (err) {
          console.error(`[WorldBus] Listener error in ${ownerApp} (${topic}):`, err.message);
        }
      }
    }
    super.emit('world.event', envelope);
    return delivered;
  }

  onImpact(ownerApp, handler) {
    if (!ownerApp || typeof handler !== 'function') return () => {};
    let set = this.impactListeners.get(ownerApp);
    if (!set) {
      set = new Set();
      this.impactListeners.set(ownerApp, set);
    }
    set.add(handler);
    return () => {
      set.delete(handler);
      if (set.size === 0) this.impactListeners.delete(ownerApp);
    };
  }

  setState(key, value, { ownerApp = 'global' } = {}) {
    if (!key) return null;
    const entry = { value, ownerApp, updatedAt: Date.now() };
    if (value === undefined || value === null) {
      this.states.delete(key);
    } else {
      this.states.set(key, entry);
    }
    this.emitTopic('world.stateChanged', { key, value: value ?? null, ownerApp }, { sourceApp: ownerApp });
    return value ?? null;
  }

  getState(key, defaultValue = undefined) {
    return this.states.has(key) ? this.states.get(key).value : defaultValue;
  }

  getAllState() {
    const out = {};
    for (const [k, v] of this.states.entries()) {
      out[k] = v.value;
    }
    return out;
  }

  removeOwner(ownerApp) {
    if (!ownerApp) return;

    for (const [id, rec] of this.objects.entries()) {
      if (rec.ownerApp === ownerApp) {
        this.objects.delete(id);
      }
    }

    for (const [key, entry] of this.states.entries()) {
      if (entry.ownerApp === ownerApp) {
        this.states.delete(key);
        this.emitTopic('world.stateChanged', { key, value: null, ownerApp }, { sourceApp: 'kernel' });
      }
    }

    for (const [topic, set] of this.topicListeners.entries()) {
      for (const sub of [...set]) {
        if (sub.ownerApp === ownerApp) set.delete(sub);
      }
      if (set.size === 0) this.topicListeners.delete(topic);
    }

    this.impactListeners.delete(ownerApp);
  }

  getSnapshot() {
    const objects = [];
    for (const rec of this.objects.values()) {
      objects.push(this.#serializeObject(rec));
    }
    let listenerCount = 0;
    for (const set of this.topicListeners.values()) listenerCount += set.size;
    let impactListenerCount = 0;
    for (const set of this.impactListeners.values()) impactListenerCount += set.size;

    return {
      objects,
      state: this.getAllState(),
      topics: [...this.topicListeners.keys()],
      listenerCount,
      impactListenerCount
    };
  }

  #handleCollision(evt) {
    if (!evt) return;
    const idA = evt.id || evt.entityId || evt.entityA;
    const idB = evt.collidedId || evt.otherId || evt.entityB;
    if (!idA || !idB) return;

    const recA = this.objects.get(idA);
    const recB = this.objects.get(idB);
    const splitA = splitGlobalId(idA);
    const splitB = splitGlobalId(idB);

    const appA = recA?.ownerApp || splitA.ownerApp || 'room';
    const appB = recB?.ownerApp || splitB.ownerApp || 'room';
    const localA = recA?.localId || splitA.localId;
    const localB = recB?.localId || splitB.localId;
    const tagsA = recA ? [...recA.tags] : (appA === 'room' ? ['environment'] : []);
    const tagsB = recB ? [...recB.tags] : (appB === 'room' ? ['environment'] : []);

    const ts = evt.ts || Date.now();
    const impulse = evt.impulse ?? evt.relativeSpeed ?? null;
    const point = evt.position || evt.point || evt.contactPoint || null;
    const normal = evt.normal || evt.contactNormal || null;

    const dispatch = (targetApp, payload) => {
      const listeners = this.impactListeners.get(targetApp);
      if (!listeners) return;
      for (const fn of [...listeners]) {
        try {
          fn(payload);
        } catch (err) {
          console.error(`[WorldBus] Impact listener error in ${targetApp}:`, err.message);
        }
      }
    };

    if (appA !== 'room') {
      dispatch(appA, {
        selfId: idA,
        selfLocalId: localA,
        selfTags: tagsA,
        selfPose: recA?.pose || null,
        otherId: idB,
        otherLocalId: localB,
        otherApp: appB,
        otherTags: tagsB,
        otherPose: recB?.pose || null,
        point,
        normal,
        impulse,
        ts
      });
    }

    if (appB !== 'room') {
      dispatch(appB, {
        selfId: idB,
        selfLocalId: localB,
        selfTags: tagsB,
        selfPose: recB?.pose || null,
        otherId: idA,
        otherLocalId: localA,
        otherApp: appA,
        otherTags: tagsA,
        otherPose: recA?.pose || null,
        point,
        normal,
        impulse,
        ts
      });
    }

    this.emitTopic('world.impact', {
      a: { id: idA, localId: localA, ownerApp: appA, tags: tagsA },
      b: { id: idB, localId: localB, ownerApp: appB, tags: tagsB },
      point,
      normal,
      impulse
    }, { sourceApp: 'kernel' });
  }

  #serializeObject(rec) {
    return {
      id: rec.id,
      localId: rec.localId,
      ownerApp: rec.ownerApp,
      kind: rec.kind,
      tags: [...rec.tags],
      pose: rec.pose,
      metadata: rec.metadata
    };
  }
}
