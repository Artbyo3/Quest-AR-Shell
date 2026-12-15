# AI Agent Guide — Quest-AR-Shell (Quest 3 + Windows PC)

This repository ([Quest-AR-Shell](https://github.com/Artbyo3/Quest-AR-Shell)) runs a **PC-Side Mixed Reality Micro-Kernel** on top of the permanent native Quest 3 shell:

1. **`quest-shell/`** — Compiled Kotlin + Meta Spatial SDK `.apk` exposing passthrough, 90 Hz `.glb` rendering, OpenXR H.264 video surfaces, WebView panels, Jolt physics, MRUK room geometry, persistent anchors, spatial audio, telemetry, sensors, and camera over `port 8765`. **Do not modify `quest-shell/`** unless explicitly asked for native Android work.
2. **`pc-controller/`** — Node.js Spatial Micro-Kernel:
   - `src/host/app-host.mjs`: Runs **multiple isolated apps simultaneously** in one shared room.
   - `src/kernel/world-bus.mjs`: Pub/sub topics, spatial tag queries, shared state, and cross-app `physics.collision` -> `world.impact` routing.
   - `src/kernel/resource-broker.mjs`: Cached MRUK room, ref-counted sensors/telemetry/mic/depth, stacked room atmosphere, and slot budget tracking (`16` WebView panels, `8` video surfaces).
3. **`apps/<app-name>/`** — Self-contained app capsules (start from `apps/_template/`).

> **Token-efficiency rule for AI agents:** Read [`APP_CONTRACT.md`](APP_CONTRACT.md) (1 page) + `apps/_template/` and work strictly inside `apps/<your-app>/`. Never read unrelated apps unless asked to modify them.

## Running & Managing Open Apps

From `pc-controller/`:
- Launch with Launcher + Desktop: `node src/index.mjs --apps=launcher,windows-desktop`
- Interactive CLI (`npm start`):
  - `apps` — List all app capsules and running status
  - `run <app>` — Launch an app alongside already-open apps (`run <app> --exclusive` to isolate)
  - `reload [app]` — Hot-reload one app without disturbing others
  - `stop [app]` — Close one app cleanly (or all if omitted)
  - `running` / `world` — Inspect slot usage, ref-counted sensor leases, and World Bus objects
- HTTP API: `POST /api/apps/<name>/start`, `POST /api/apps/<name>/stop`, `POST /api/apps/<name>/reload`, `GET /api/world/status`
