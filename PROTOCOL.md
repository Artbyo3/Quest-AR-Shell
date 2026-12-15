# Quest Shell Wire Protocol (`v1`)

This document defines the versioned JSON + binary WebSocket/HTTP protocol between:
- **Quest 3 Native Shell** (`quest-shell/`, WebSocket client connecting to `ws://localhost:8765/ws/quest`)
- **PC Live Controller & App Host** (`pc-controller/`, HTTP + WebSocket server on port `8765`)

All traffic shares **TCP port `8765`**, bridged over USB via `adb reverse tcp:8765 tcp:8765`.

---

## 1. Transport Endpoints

- **Quest Shell WebSocket:** `ws://localhost:8765/ws/quest`
- **External Controller WebSocket Relay:** `ws://localhost:8765/ws/control`
- **Asset HTTP Server:** `http://localhost:8765/assets/<path>` (supports `Range` requests for video/audio streaming)
- **App Panel HTTP Server:** `http://localhost:8765/apps/<appName>/<path>`
- **PC REST Control API:** `http://localhost:8765/api/...`

---

## 2. Text JSON Frame Envelopes

Every text frame on `/ws/quest` is a UTF-8 JSON object with `"v": 1`.

### 2.1 Command (`PC -> Quest`)
```json
{
  "v": 1,
  "type": "cmd",
  "id": "req-104",
  "action": "entity.spawn",
  "params": { ... }
}
```

### 2.2 Response (`Quest -> PC`)
```json
{
  "v": 1,
  "type": "res",
  "id": "req-104",
  "ok": true,
  "data": { ... },
  "error": null
}
```
On failure:
```json
{
  "v": 1,
  "type": "res",
  "id": "req-104",
  "ok": false,
  "data": null,
  "error": {
    "code": "NOT_FOUND",
    "message": "Entity 'box-1' does not exist"
  }
}
```

### 2.3 Event (`Quest -> PC`)
```json
{
  "v": 1,
  "type": "evt",
  "event": "telemetry.frame",
  "ts": 1734130000123,
  "data": { ... }
}
```

---

## 3. Binary WebSocket Frames (`Quest -> PC`)

Binary frames carry high-throughput sensor streams with a 9-byte big-endian header:

| Offset | Size | Type | Description |
|--------|------|------|-------------|
| `0` | 1 byte | `uint8` | Stream type: `0x01` = Mic PCM16 mono, `0x02` = Passthrough Camera JPEG |
| `1` | 8 bytes | `uint64` | Big-endian epoch timestamp in milliseconds |
| `9` | `N` bytes | `bytes` | Raw payload (PCM16 LE samples or JPEG image bytes) |

---

## 4. Common Data Types

### `Pose`
Coordinates use Meta Spatial SDK meters (`+Y` is up, `+Z` is forward when facing origin).
```json
{
  "position": [0.0, 1.35, 1.5],
  "rotation": [0.0, 0.0, 0.0, 1.0]
}
```
- `position`: `[x, y, z]` in meters.
- `rotation`: Quaternion `[x, y, z, w]` (optional; defaults to `[0, 0, 0, 1]`). You may also pass `"euler": [pitchDeg, yawDeg, rollDeg]` in commands as a convenience.

### `Scale`
Either a uniform number (`1.0`) or `[sx, sy, sz]`.

### `Color`
Hex string `"#RRGGBB"` / `"#AARRGGBB"` or `[r, g, b, a]` (0..1 floats).

---

## 5. Command Action Catalog

### 5.1 `system`
- **`system.ping`** -> `{ ts, uptimeMs }`
- **`system.info`** -> Device model, Android/Horizon OS version, Wi-Fi IPv4, battery, permissions map, active capabilities manifest (`v2.0.0`), scene stats.
- **`system.requestPermissions`** `{ permissions: string[] }` -> Prompts user for runtime Android/HorizonOS permissions (e.g. `android.permission.RECORD_AUDIO`, `com.oculus.permission.USE_SCENE`, `horizonos.permission.HEADSET_CAMERA`, `com.oculus.permission.BODY_TRACKING`).
- **`system.setPerformanceLevel`** `{ level: "sustained_low" | "sustained_high" | "boost_hint" }`
- **`system.setVolume`** `{ volume: number }` (0.0..1.0 media stream volume)

### 5.2 `env`, `light`, & `debug`
- **`env.setPassthrough`** `{ enabled: boolean }` -> Enables/disables color passthrough.
- **`env.setDepthOcclusion`** `{ enabled: boolean }` -> Enables/disables environment depth occlusion.
- **`env.setDepthMode`** `{ mode: "off" | "occlusion" | "texture_only" }` -> Sets `EnvironmentDepthMode`.
- **`env.setPassthroughLut`** `{ enabled: boolean, tint?: [r,g,b], brightness?: number, contrast?: number }` -> Applies/resets a 3D color LUT on the passthrough camera layer.
- **`env.setIbl`** `{ path: string }` -> Updates IBL environment lighting.
- **`env.setLighting`** `{ ambientColor?, sunColor?, sunDirection?, environmentIntensity? }` -> Adjusts scene lighting / IBL.
- **`env.setSkybox`** `{ color?, textureUrl?, radius?, clear? }` -> Sets or clears VR skybox sphere/background color when passthrough is disabled.
- **`env.setViewOrigin`** `{ position: [x,y,z], yawDeg?: number }` -> Moves the local floor reference origin / teleports viewer.
- **`light.create`** `{ id?, type: "point" | "spot", position, direction?, range?, color?, intensity?, spotOuterAngle?, spotInnerAngle?, castsShadow? }`
- **`light.update`** `{ id, position?, direction?, range?, color?, intensity?, enabled?, castsShadow? }`
- **`light.destroy`** `{ id }` / **`light.clearAll`** `{}`
- **`debug.drawLine`** `{ from: [x,y,z], to: [x,y,z], color?, frames? }`

### 5.3 `telemetry` & `input`
- **`telemetry.configure`** `{ rateHz?: number, head?: boolean, controllers?: boolean, hands?: boolean, physicsBodies?: boolean, trackers?: boolean, inputEvents?: boolean }`
  - Configures periodic `telemetry.frame` stream rate (`0` disables periodic frames, default `20`, max `90`).
- **`input.configure`** `{ captureKeysAndGamepad?: boolean }` -> Enables forwarding Bluetooth keyboard & gamepad events (`input.key`, `input.gamepad`).

### 5.4 `entity`, `physics`, & `scene`
- **`entity.spawn`**
  ```json
  {
    "id": "optional-id",
    "type": "glb | box | sphere | cylinder | plane | quad",
    "url": "http://localhost:8765/assets/model.glb",
    "size": [1, 1, 1],
    "radius": 0.5,
    "height": 1.0,
    "pose": { "position": [0, 1.35, 1.5], "rotation": [0, 0, 0, 1] },
    "scale": [1, 1, 1],
    "parentId": "optional-parent-entity-or-anchor-id",
    "visible": true,
    "grabbable": true,
    "interactive": false,
    "material": {
      "color": "#38bdf8",
      "roughness": 0.4,
      "metallic": 0.1,
      "textureUrl": "http://localhost:8765/assets/photo.png",
      "unlit": false,
      "alphaMode": "opaque | mask | blend"
    },
    "animate": { "playing": true, "loop": true, "clip": 0 }
  }
  ```
- **`entity.spawnMesh`** `{ id?, positions: float[], normals?: float[], uvs?: float[], indices: int[], pose?, scale?, material?, grabbable?, interactive?, visible?, parentId? }` -> Streams raw custom triangle meshes without `.glb` files.
- **`entity.update`** `{ id, pose?, scale?, visible?, grabbable?, interactive?, parentId?, material? }`
- **`entity.animate`** `{ id, playing?: boolean, loop?: boolean, clip?: number|string, speed?: number }`
- **`entity.setNodePose`** `{ id, nodeName?, nodeIndex?, pose: Pose }` -> Articulates individual glTF hierarchy nodes/bones.
- **`entity.listNodes`** `{ id }` -> Lists glTF node names and animation tracks.
- **`entity.destroy`** `{ id }`
- **`entity.list`** `{}` -> Lists tracked entities and current poses.
- **`scene.clear`** `{ keepPanels?: boolean, keepVideos?: boolean, keepLights?: boolean, keepRoomMesh?: boolean }` -> Clears dynamic scene objects.
- **`physics.configure`** `{ gravity?: [x,y,z], debugLines?: boolean, sleepLinear?: number, sleepAngular?: number }`
- **`physics.setBody`** `{ id, state?: "dynamic"|"static"|"kinematic", shape?: "box"|"sphere"|"capsule"|"cylinder", collisionShapeType?: "primitive"|"convex_hull"|"triangle_mesh"|"convex_decomposition"|"compound", dimensions?: [x,y,z], density?, restitution?, friction?, linearDamping?, angularDamping?, allowSleeping?, linearVelocity?, angularVelocity?, applyForce?, enableCollisionEvents?: boolean }`
- **`physics.removeBody`** `{ id }`
- **`physics.addConstraint`** `{ id?, type: "fixed"|"hinge"|"ball_socket"|"spring", entityA, entityB, anchorA?, anchorB?, axis?, stiffness?, damping?, restLength?, breakForce?, breakTorque? }`
- **`physics.removeConstraint`** `{ id }` / **`physics.clearConstraints`** `{}`

### 5.5 `panel` (Interactive Spatial WebView Panels)
- **`panel.create`** `{ id?, url?, html?, width?, height?, curved?, curveRadius?, pose?, scale?, transparent?, grabbable?, visible?, parentId? }`
- **`panel.update`** `{ id, url?, html?, evalJs?, pose?, scale?, visible?, grabbable?, parentId? }`
- **`panel.resize`** `{ id, width, height, curved?, curveRadius? }`
- **`panel.destroy`** `{ id }` / **`panel.list`** `{}`
- Inside panel HTML/JS, `window.QuestPanel.postMessage(jsonOrString)` sends a `panel.message` event back to the PC!

### 5.6 `video` (Hardware-Accelerated Media3 Video Panels)
- **`video.create`** `{ id?, url, width?, height?, curved?, curveRadius?, stereoMode?: "none"|"left_right"|"top_bottom"|"mono_left"|"mono_up", pose?, autoplay?, loop?, volume?, grabbable?, parentId? }`
- **`video.control`** `{ id, action: "play" | "pause" | "stop" | "seek", positionMs?, volume?, loop?, speed? }`
- **`video.destroy`** `{ id }`

### 5.7 `audio`, `tts`, & `stt`
- **`audio.play`** `{ id?, url, spatial?: boolean, position?: [x,y,z], entityId?: string, volume?: number, loop?: boolean }`
- **`audio.control`** `{ id, action: "pause" | "resume" | "stop" | "seek", positionMs?, volume?, position?: [x,y,z] }`
- **`audio.stopAll`** `{}`
- **`tts.speak`** `{ text, rate?: number, pitch?: number, queue?: boolean }`
- **`stt.start`** `{ language?, partialResults?: boolean }` / **`stt.stop`** `{}`

### 5.8 `room` & `tracker` (MRUK Scene Understanding, Occlusion, & Trackers)
- **`room.load`** `{ requestCaptureIfMissing?: boolean }` -> Triggers `mrukFeature.loadSceneFromDevice()`.
- **`room.query`** `{}` -> Returns all rooms, semantic anchors (`WALL_FACE`, `FLOOR`, `CEILING`, `TABLE`, `COUCH`, etc.), poses, 2D plane bounds, and 3D volume bounds.
- **`room.raycast`** `{ origin: [x,y,z], direction: [x,y,z], maxDistance?: number }` -> Raycasts against scanned room surfaces.
- **`room.requestCapture`** `{}` -> Launches Horizon OS Space Setup room capture.
- **`room.setProceduralMesh`** `{ enabled: boolean, mode?: "occlusion"|"physics_only"|"tinted", labels?: string[], color?, physics?: boolean, cutHoles?: boolean }` -> Spawns invisible depth-occlusion and/or Jolt physics collider meshes on real walls/floors/furniture.
- **`room.enableEnvironmentRaycaster`** `{ enabled: boolean }` / **`room.raycastEnvironment`** `{ origin, direction, maxDistance? }` -> Raycasts against real-time depth map (works even on unscanned objects/hands).
- **`room.isPointInRoom`** `{ position: [x,y,z], testVertical?: boolean }`
- **`room.exportJson`** `{}` / **`room.importJson`** `{ json, clearRooms?: boolean }`
- **`tracker.configure`** `{ qrCode?: boolean, keyboard?: boolean }` / **`tracker.list`** `{}`

### 5.9 `anchor` (Persistent Spatial Anchors)
- **`anchor.create`** `{ id?, pose: Pose, label?: string, persist?: boolean }`
- **`anchor.list`** `{}` / **`anchor.loadAll`** `{}` / **`anchor.erase`** `{ id }`
- **`anchor.attach`** `{ targetType: "entity" | "panel" | "video", targetId: string, anchorId: string, localPose?: Pose }`

### 5.10 `sensors`, `body`, `haptics`, `mic`, `camera`
- **`sensors.list`** `{}` / **`sensors.start`** `{ types?: string[], rateHz?: number }` / **`sensors.stop`** `{}`
- **`body.configure`** `{ enabled: boolean, jointSet?: "default"|"full_body", fidelity?: "low"|"high", rateHz?: number }`
- **`haptics.trigger`** `{ hand: "left" | "right" | "both", amplitude?: number, durationMs?: number, frequencyHz?: number }`
- **`mic.start`** `{ sampleRate?: number, chunkMs?: number, vadThreshold?: number }` / **`mic.stop`** `{}`
- **`camera.list`** `{}` / **`camera.snapshot`** `{ cameraId?, quality?, includeBase64? }` / **`camera.streamStart`** `{ cameraId?, fps?, quality? }` / **`camera.streamStop`** `{}`

---

## 6. Event Catalog (`Quest -> PC`)

- `system.ready` — Sent once WebSocket is connected and Spatial SDK scene is ready; includes full `capabilities` manifest.
- `system.lifecycle` — `{ state: "vr_ready"|"vr_pause"|"hmd_mounted"|"hmd_unmounted"|"recenter"|... }`.
- `telemetry.frame` — Periodic 6DoF poses: `head`, `controllers.left`, `controllers.right`, `hands.left`, `hands.right`, plus optional `physicsBodies` and `trackers`.
- `input.button` / `input.key` / `input.gamepad` — Controller button changes, Bluetooth keyboard, and gamepad events.
- `physics.collision` — `{ id, collidedId, position, normal, impulse }` from Jolt Physics when `enableCollisionEvents` is set.
- `entity.click` / `entity.hoverStart` / `entity.hoverStop` / `entity.drag` — Native pointer events when `interactive: true`.
- `panel.message` — `{ panelId, payload }` emitted by `window.QuestPanel.postMessage(...)`.
- `video.state` — `{ id, state, positionMs, durationMs, error? }`.
- `room.updated` / `anchor.created` / `anchor.erased`.
- `sensors.data` / `body.frame` / `stt.partial` / `stt.result` / `stt.error` / `mic.vad`.
