# Quest-AR-Shell — Quest 3 Universal Mixed Reality Shell + Micro-Kernel

A two-part **Mixed Reality Micro-Kernel** ([Quest-AR-Shell](https://github.com/Artbyo3/Quest-AR-Shell)) for **Meta Quest 3 (Horizon OS)** and **Windows PC**:

1. **`quest-shell/`** — Permanent native Horizon OS `.apk` installed once on Quest 3. All heavy sensors and features stay dormant until an app needs them, and expose raw capabilities over a local WebSocket (`port 8765`).
2. **`pc-controller/` + `apps/`** — PC-side Spatial Micro-Kernel where self-contained modular apps coexist inside the same physical room:
   - **Capsule isolation:** Every app lives inside `apps/<name>/` (UI, logic, assets, saved state). Deleting the folder removes the app cleanly.
   - **Shared hardware broker:** Caches room geometry once, ref-counts telemetry/mic/IMU/depth so hardware auto-sleeps when unused, and tracks Quest panel/video slot budgets.
   - **Decoupled cross-app physics & events:** Apps tag objects (`planet`, `projectile`, `plant`, `light-source`, etc.) and react to `world.impact` collisions or `sdk.world` pub/sub topics without importing one another.

---

## Included System Apps (`apps/`)

- [`apps/launcher/`](apps/launcher/) — Multi-app Quest-AR-Shell dock to toggle apps on/off simultaneously, hot-reload individual apps, and inspect live Quest slot/sensor usage.
- [`apps/windows-desktop/`](apps/windows-desktop/) — Standalone Native OpenXR 90 Hz Multi-Screen Windows Desktop & two-way PC audio/mic app.

---

## Quick Start

### 1. Quest 3 USB Connection & Shell APK
Enable Developer Mode on Quest 3, connect via USB-C (or LAN), accept USB debugging, then run:
```powershell
.\quest-shell\build-and-install.ps1
```

### 2. Start the PC Spatial Kernel
```powershell
cd pc-controller
npm install
npm test
node src/index.mjs --apps=launcher,windows-desktop
```

### 3. Build New Apps With Any AI Agent
Point any AI agent at [`APP_CONTRACT.md`](APP_CONTRACT.md) and ask for any tool, toy, widget, or scene in `apps/<your-app>/`.
