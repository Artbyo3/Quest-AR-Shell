# App Capsule Contract (`APP_CONTRACT.md`)

Read **this file only** when building or updating an app under `apps/<name>/`. You never need to read other apps' folders.

## 1. Self-Contained Capsule Layout
Every app lives **100% inside `apps/<name>/`**:
- `manifest.json` — metadata, semantic tags, World Bus topics, and any unavoidable OS dependencies.
- `app.mjs` — exports `meta`, `async start(sdk, ctx)`, and optional `async stop(sdk)`.
- `panel.html` — UI served at `/apps/<name>/panel.html`.
- `assets/` — app-owned `.glb`, images, audio served via `sdk.appAssetUrl('file.glb')` (uploaded via `POST /api/apps/<name>/assets/upload?path=...`).
- `data/` — app-owned JSON state via `sdk.persistence.load()/save()` (`apps/<name>/data/state.json`, gitignored).

**Hard Rules:**
1. **Zero cross-app imports:** Never import files from another `apps/*/` folder.
2. **Delete = Gone:** Never write files outside `apps/<name>/`. Any rare external OS requirement (e.g., virtual display driver) must be listed in `manifest.json` `osRequirements`.
3. **GitHub Safe:** Never hardcode user directories, device serials, private LAN IPs, or personal identifiers.

---

## 2. Automatic Scoping & Shared Hardware Broker (Provided by Kernel)
All open apps share one physical Quest 3 room safely:
- **Scoped IDs:** Every ID passed to `sdk.entity`, `sdk.panel`, `sdk.video`, `sdk.light`, and `sdk.physics` is automatically prefixed with `<name>:`. Stopping or calling `sdk.entity.clear()` cleans **only** your app's objects.
- **Scoped Events:** `panel.message`, `entity.pointer`, and `video.state` only deliver events belonging to your app, with local IDs unprefixed.
- **Shared Room Cache:** Use `await sdk.room.getColliders()` (or `sdk.room.query()`) instead of forcing repeated scans.
- **Ref-Counted Sensors:** `telemetry.configure`, `env.setDepthMode`, `room.setProceduralMesh`, `sensors.start`, `mic.start`, and `body.configure` stay dormant until ≥1 app leases them and auto-sleep when the last leasing app stops.
- **Stacked Globals:** `env.setPassthrough`, `env.setSkybox`, `env.setPassthroughLut`, `env.setLighting`, and `physics.configure` restore automatically when your app stops.

---

## 3. Cross-App Interaction (`sdk.world`) Without Coupling
To make your app interact physically and logically with any other app in the room:

**Tag spawned physics objects** using common vocabulary:
- `planet`, `celestial`, `gravity-well`, `projectile`, `heat-source`, `plant`, `water-source`, `light-source`, `clock`, `screen`, `breakable`, `grabbable`.

**Publish/Listen on standard `sdk.world` methods:**
- `sdk.world.emit(topic, payload)` / `sdk.world.on(topic, fn)` — standard topics: `world.impact`, `audio.beat`, `media.nowPlaying`, `weather.wind`, `mood.changed`, `asset.created`.
- `sdk.world.onImpact(fn)` — fires when any of your physics bodies (`enableCollisionEvents: true`) collides with another app's body (`otherApp`, `otherTags`, `otherPose`, `impulse`, `point`, `normal`) or the physical room (`otherApp === 'room'`).
- `sdk.world.query({ tag, near, radius })` — discover nearby tagged objects from any open app.
- `sdk.world.setState(key, val)` / `sdk.world.getState(key)` — share lightweight global state (e.g., `'gravityWells'`).

### Example: Meteor Hitting a Solar System App
```js
// In apps/meteor/app.mjs (knows NOTHING about apps/solar-system/)
const rock = await sdk.entity.spawn({
  id: 'meteor-1', type: 'sphere', radius: 0.08, pose, grabbable: true,
  tags: ['projectile', 'meteor', 'heat-source']
});
await sdk.physics.setBody({
  id: rock.id, state: 'dynamic', shape: 'sphere', dimensions: [0.16, 0.16, 0.16],
  enableCollisionEvents: true
});

sdk.world.onImpact(({ otherTags, point, impulse }) => {
  if (otherTags.includes('planet') && impulse > 0.5) {
    sdk.haptics.trigger({ hand: 'both', amplitude: 0.8, durationMs: 80 });
  }
});
```
Meanwhile, `apps/solar-system/` registers Mars with `tags: ['planet', 'celestial']` + `enableCollisionEvents: true` and reacts in its own `sdk.world.onImpact()` when hit by `'projectile'` or `'heat-source'`.

---

## 4. Complete `sdk` API Quick Reference

Coordinates are in **Meta Spatial SDK meters** (`+Y` up, `+Z` forward, `+X` right). `Pose` = `{ position: [x, y, z], rotation: [x, y, z, w] }` (or `euler: [pitchDeg, yawDeg, rollDeg]`). `Scale` = uniform number or `[sx, sy, sz]`. `Color` = `"#RRGGBB"` / `"#AARRGGBB"` or `[r, g, b, a]`.

### Core, Poses, URLs & Storage
- `sdk.isConnected()` -> `boolean`
- `sdk.latestTelemetry()` -> latest `{ ts, head, controllers: { left, right }, hands: { left, right }, physicsBodies, trackers }`
- `sdk.appUrl(relPath)` / `sdk.appAssetUrl(relPath)` -> HTTP URL served from `apps/<name>/` or `apps/<name>/assets/`
- `sdk.poseInFrontOfHead(distanceMeters = 1.5, yOffset = 0.0)` -> `Promise<Pose>`
- `sdk.safePoseInFrontOfHead(distanceMeters = 1.15, yOffset = 0.0, { roomEnv, leftOffset, margin })` -> wall-clamped `Promise<Pose>`
- `sdk.poseLookingAt(pos, targetPos)` -> `Pose`
- `await sdk.persistence.load(defaultValue = {})` / `.save(data)` / `.update(fn, defaultValue)`

### 3D Entities & Articulation (`sdk.entity`)
- `await sdk.entity.spawn({ id?, type: 'glb'|'box'|'sphere'|'cylinder'|'plane'|'quad', url?, size?, radius?, height?, pose?, scale?, parentId?, visible?, grabbable?, interactive?, material?: { color?, roughness?, metallic?, textureUrl?, unlit?, alphaMode? }, animate?: { playing?, loop?, clip? }, tags?: string[] })`
- `await sdk.entity.spawnMesh({ id?, positions: float[], normals?, uvs?, indices: int[], pose?, scale?, material?, grabbable?, interactive?, visible?, parentId?, tags? })`
- `sdk.entity.update({ id, pose?, scale?, visible?, grabbable?, interactive?, parentId?, material?, noReply? })`
- `sdk.entity.batchUpdate(updates, opts?)`
- `sdk.entity.setMotion({ id, ... })` / `clearMotion(id)` / `animate({ id, playing?, loop?, clip?, speed? })`
- `sdk.entity.setNodePose(id, nodeNameOrIndex, pose)` / `setNodePoses(id, nodes, { noReply? })` / `getNodePoses(id, nodes?)` / `listNodes(id)`
- `sdk.entity.destroy(id)` / `list()` / `clear({ keepPanels?, keepVideos?, keepLights? })`

### Physics (`sdk.physics`)
- `sdk.physics.configure({ gravity?: [x,y,z], debugLines?: boolean })` *(broker-stacked)*
- `sdk.physics.setBody({ id, state?: 'dynamic'|'static'|'kinematic', shape?: 'box'|'sphere'|'capsule'|'cylinder', collisionShapeType?: 'primitive'|'convex_hull'|'triangle_mesh'|'convex_decomposition'|'compound', dimensions?: [x,y,z], density?, restitution?, friction?, linearDamping?, angularDamping?, allowSleeping?, linearVelocity?, angularVelocity?, applyForce?, enableCollisionEvents?: boolean })`
- `sdk.physics.removeBody(id)`
- `await sdk.physics.addConstraint({ id?, type: 'fixed'|'hinge'|'ball_socket'|'spring', entityA, entityB, anchorA?, anchorB?, axis?, stiffness?, damping?, restLength?, breakForce?, breakTorque? })`
- `sdk.physics.removeConstraint(id)` / `clearConstraints()`

### Interactive WebView Panels (`sdk.panel`)
- `await sdk.panel.create({ id?, url?, html?, width?, height?, curved?, curveRadius?, pose?, scale?, transparent?, grabbable?, grabMode?, visible?, parentId?, tags? })`
- `sdk.panel.update({ id, url?, html?, evalJs?, pose?, scale?, visible?, grabbable?, grabMode?, parentId? })`
- `sdk.panel.resize(id, width, height, extra?)` / `evalJs(id, js)` / `destroy(id)` / `list()`
- **Panel HTML -> App JS:** call `window.QuestPanel?.postMessage(JSON.stringify({ ... }))` inside `panel.html`, receive via `sdk.on('panel.message', ({ panelId, payload }) => ...)`.

### Video (`sdk.video`)
- `await sdk.video.create({ id?, url, width?, height?, curved?, curveRadius?, stereoMode?: 'none'|'left_right'|'top_bottom'|'mono_left'|'mono_up', pose?, autoplay?, loop?, volume?, grabbable?, grabMode?, parentId?, tags? })`
- `sdk.video.update({ id, ... })` / `control({ id, action: 'play'|'pause'|'stop'|'seek', positionMs?, volume?, loop?, speed? })` / `list()` / `destroy(id)`

### Environment, Lighting, Motion & Debug (`sdk.env`, `sdk.light`, `sdk.motion`, `sdk.debug`)
- `sdk.env.setPassthrough(enabled)` / `setDepthOcclusion(enabled)` / `setDepthMode('off'|'occlusion'|'texture_only')` *(brokered)*
- `sdk.env.setPassthroughLut({ enabled, tint?, brightness?, contrast? })` / `setLighting(opts)` / `setSkybox({ color?, textureUrl?, radius?, clear? })` *(broker-stacked)*
- `sdk.env.setIbl(path)` / `setViewOrigin(position, yawDeg = 0)`
- `await sdk.light.create({ id?, type: 'point'|'spot', position, direction?, range?, color?, intensity?, spotOuterAngle?, spotInnerAngle?, castsShadow? })` / `update` / `setMotion` / `clearMotion` / `destroy` / `clearAll`
- `sdk.motion.setTimeScale(scale)` / `sdk.debug.drawLine(from, to, color?, frames?)`

### Audio, Speech & Haptics (`sdk.audio`, `sdk.tts`, `sdk.stt`, `sdk.haptics`)
- `sdk.audio.play({ id?, url, spatial?, position?, entityId?, volume?, loop? })` / `control({ id, action: 'pause'|'resume'|'stop'|'seek', positionMs?, volume?, position? })` / `stopAll()`
- `sdk.tts.speak(text, { rate?, pitch?, queue? })`
- `sdk.stt.start({ language?, partialResults? })` / `stop()`
- `sdk.haptics.trigger({ hand: 'left'|'right'|'both', amplitude?, durationMs?, frequencyHz? })`

### Room, Anchors & Trackers (`sdk.room`, `sdk.anchor`, `sdk.tracker`)
- `sdk.room.load({ force? })` / `query({ load?, force? })` / `getColliders({ load?, force? })` *(cached in kernel)*
- `sdk.room.raycast(origin, direction, maxDistance = 10)` / `requestCapture()` / `setProceduralMesh({ enabled, mode?: 'occlusion'|'physics_only'|'tinted', labels?, color?, physics?, cutHoles? })`
- `sdk.room.enableEnvironmentRaycaster(enabled)` / `raycastEnvironment(origin, direction, maxDistance = 10)` / `isPointInRoom(position, testVertical = true)`
- `sdk.anchor.create({ id?, pose, label?, persist? })` / `list()` / `loadAll()` / `erase(id)` / `attach({ targetType, targetId, anchorId, localPose? })`
- `sdk.tracker.configure({ qrCode?, keyboard? })` / `list()`

### Sensors, Telemetry, Mic, Camera, System & Grab
- `sdk.telemetry.configure({ rateHz?, head?, controllers?, hands?, physicsBodies?, trackers?, inputEvents? })` *(ref-counted)*
- `sdk.input.configure({ captureKeysAndGamepad? })` / `sdk.sensors.list()` / `start({ types?, rateHz? })` / `stop()` *(ref-counted)*
- `sdk.body.configure({ enabled, jointSet?, fidelity?, rateHz? })` / `sdk.mic.start({ sampleRate?, chunkMs?, vadThreshold? })` / `stop()` *(ref-counted)*
- `sdk.camera.list()` / `snapshot({ cameraId?, quality?, includeBase64? })` / `streamStart({ cameraId?, fps?, quality? })` / `streamStop()`
- `sdk.system.info()` / `requestPermissions(permissions)` / `setPerformanceLevel(level)` / `setVolume(vol)` / `setLocomotion(bool)` / `configureIsdk(opts)` / `sdk.grab.configure(opts)`

### Events & Live HTTP Control
- Subscribe in JS with `const unsub = sdk.on(eventName, handler)` (`telemetry.frame`, `input.button`, `input.key`, `input.gamepad`, `panel.message`, `physics.collision`, `entity.click`, `entity.hoverStart`, `entity.hoverStop`, `entity.drag`, `video.state`, `sensors.data`, `body.frame`, `stt.partial`, `stt.result`, `mic.audio`, `room.updated`).
- Launch / hot-reload / stop without restarting the server:
  - `POST http://127.0.0.1:8765/api/apps/<name>/start`
  - `POST http://127.0.0.1:8765/api/apps/<name>/reload`
  - `POST http://127.0.0.1:8765/api/apps/<name>/stop`
  - `POST http://127.0.0.1:8765/api/apps/<name>/assets/upload?path=model.glb`
  - `GET http://127.0.0.1:8765/api/apps` and `GET http://127.0.0.1:8765/api/world/status`
