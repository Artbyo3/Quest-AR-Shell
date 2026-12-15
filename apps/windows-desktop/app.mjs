import {
  ButtonBits,
  quatFromForward,
  vecNorm
} from '../../pc-controller/src/sdk/room-physics.mjs';

export const meta = {
  name: 'windows-desktop',
  title: 'Windows PC Multi-Screen',
  description: 'Low-latency Native OpenXR 90 Hz Windows Desktop screens + two-way audio in your shared MR room.'
};

const MAX_SCREENS = 4;

export async function start(sdk, { appHost } = {}) {
  await sdk.system.setPerformanceLevel('sustained_high').catch(() => {});
  await sdk.system.setLocomotion(false).catch(() => {});
  await sdk.grab.configure({ enabled: true }).catch(() => {});
  await sdk.telemetry.configure({
    rateHz: 60,
    head: true,
    controllers: true,
    hands: true,
    inputEvents: true
  }).catch(() => {});

  const roomEnv = await sdk.room.getColliders({ load: false }).catch(() => null);
  const screens = new Map();
  let defaultMode = 'native';

  const supportsNativeSurface = () => sdk.bridge.questInfo?.capabilities?.nativeH264Surface !== false;
  const headOrDefault = () => sdk.latestTelemetry()?.head || { position: [0, 1.45, 0], rotation: [0, 0, 0, 1] };

  const computeSlotPose = async (slotIdx = 0) => {
    const configs = [
      { dist: 0.94, y: 0.04, leftOffset: 0.0 },
      { dist: 1.06, y: 0.04, leftOffset: -1.42 },
      { dist: 1.06, y: 0.04, leftOffset: 1.42 },
      { dist: 0.96, y: 0.78, leftOffset: 0.0 }
    ];
    const cfg = configs[slotIdx] || configs[0];
    const safe = await sdk.safePoseInFrontOfHead(cfg.dist, cfg.y, {
      roomEnv,
      leftOffset: cfg.leftOffset,
      margin: 0.24
    });
    const hp = headOrDefault();
    const outDir = vecNorm([safe.position[0] - hp.position[0], 0, safe.position[2] - hp.position[2]]);
    return {
      position: safe.position,
      rotation: Math.hypot(outDir[0], outDir[2]) > 1e-4 ? quatFromForward(outDir) : safe.rotation
    };
  };

  const destroyScreenEntities = async (screenId) => {
    await sdk.panel.destroy(`${screenId}-bar`).catch(() => {});
    await sdk.video.destroy(screenId).catch(() => {});
    await sdk.panel.destroy(screenId).catch(() => {});
  };

  const getLivePoseAndScale = async (screen) => {
    let pose = screen.pose;
    let scale = screen.scale || 1.0;
    try {
      if (screen.mode === 'native') {
        const res = await sdk.video.list();
        const found = res?.videos?.find((v) => v.id === screen.id);
        if (found?.pose) pose = found.pose;
        if (Array.isArray(found?.scale)) scale = Number(found.scale[0] || 1.0);
      } else {
        const res = await sdk.panel.list();
        const found = res?.panels?.find((p) => p.id === screen.id);
        if (found?.pose) pose = found.pose;
      }
    } catch {}
    screen.pose = pose;
    screen.scale = scale;
    return { pose, scale };
  };

  const spawnScreen = async ({
    id,
    slotIdx = 0,
    monitorIndex = 0,
    mode = defaultMode,
    pose = null,
    scale = 1.0,
    primary = null
  }) => {
    sdk.bridge.desktopBridge?.ensureRunning();
    await destroyScreenEntities(id);

    const hasPrimary = Array.from(screens.values()).some((s) => s.primary && s.id !== id);
    const isPrimary = primary !== null ? Boolean(primary) : !hasPrimary;
    const actualMode = (mode === 'native' && supportsNativeSurface()) ? 'native' : 'webview';
    const spawnPose = pose || await computeSlotPose(slotIdx);

    if (actualMode === 'native') {
      await sdk.video.create({
        id,
        mode: 'h264_stream',
        url: `ws://localhost:${sdk.bridge.port}/ws/native-video?monitor=${monitorIndex}&fps=90&bitrate=14`,
        width: 1.44,
        height: 0.81,
        pixelWidth: 1920,
        pixelHeight: 1080,
        curved: false,
        pose: spawnPose,
        scale,
        grabbable: true,
        grabMode: 'universal',
        pointerInput: true,
        monitorIndex,
        fps: 90,
        bitrateMbps: 14,
        tags: ['screen']
      });
      await sdk.panel.create({
        id: `${id}-bar`,
        parentId: id,
        url: sdk.appUrl(
          `desktop-bar.html?screenId=${encodeURIComponent(id)}&monitor=${monitorIndex}` +
          `&audio=${isPrimary ? 1 : 0}&primary=${isPrimary ? 1 : 0}`
        ),
        width: 1.44,
        height: isPrimary ? 0.14 : 0.105,
        pose: { position: [0, isPrimary ? -0.495 : -0.475, -0.012], rotation: [0, 0, 0, 1] },
        curved: false,
        transparent: true,
        grabbable: false,
        grabMode: 'none',
        resizable: false
      });
    } else {
      await sdk.panel.create({
        id,
        url: sdk.appUrl(`desktop.html?screenId=${encodeURIComponent(id)}&monitor=${monitorIndex}&audio=${isPrimary ? 1 : 0}`),
        width: 1.38,
        height: 0.85,
        curved: false,
        pose: spawnPose,
        scale,
        transparent: false,
        grabbable: true,
        grabMode: 'universal',
        resizable: true,
        tags: ['screen']
      });
    }

    const entry = { id, slotIdx, monitorIndex, mode: actualMode, pose: spawnPose, scale, primary: isPrimary };
    screens.set(id, entry);
    sdk.world.emit('desktop.screensChanged', { count: screens.size });
    return entry;
  };

  const addScreen = async () => {
    if (screens.size >= MAX_SCREENS) return;
    const usedSlots = new Set(Array.from(screens.values()).map((s) => s.slotIdx));
    let freeSlot = -1;
    for (let i = 0; i < MAX_SCREENS; i++) {
      if (!usedSlots.has(i)) { freeSlot = i; break; }
    }
    if (freeSlot < 0) return;

    const monitors = sdk.bridge.desktopBridge?.monitors || [];
    const usedMonitors = new Set(Array.from(screens.values()).map((s) => s.monitorIndex));
    let monIdx = 0;
    for (let i = 0; i < monitors.length; i++) {
      if (!usedMonitors.has(i)) { monIdx = i; break; }
    }
    await spawnScreen({
      id: `win-screen-${freeSlot}`,
      slotIdx: freeSlot,
      monitorIndex: monIdx,
      mode: defaultMode,
      primary: false
    });
  };

  const recenterScreens = async (onlyScreenId = null) => {
    for (const s of screens.values()) {
      if (onlyScreenId && s.id !== onlyScreenId) continue;
      const pose = await computeSlotPose(onlyScreenId ? 0 : s.slotIdx);
      s.pose = pose;
      if (s.mode === 'native') {
        await sdk.video.update({ id: s.id, pose, scale: s.scale, smoothMs: 220 }).catch(() => {});
      } else {
        await sdk.panel.update({ id: s.id, pose, scale: s.scale, smoothMs: 220 }).catch(() => {});
      }
    }
  };

  const closeScreen = async (screenId) => {
    const existing = screens.get(screenId);
    if (!existing) return;
    screens.delete(screenId);
    await destroyScreenEntities(screenId);

    if (screens.size === 0) {
      if (appHost) {
        appHost.stop('windows-desktop').catch(() => {});
      }
      return;
    }

    if (existing.primary) {
      const nextPrimary = Array.from(screens.values()).sort((a, b) => a.slotIdx - b.slotIdx)[0];
      nextPrimary.primary = true;
      const { pose, scale } = await getLivePoseAndScale(nextPrimary);
      await spawnScreen({ ...nextPrimary, pose, scale, primary: true });
    }
    sdk.world.emit('desktop.screensChanged', { count: screens.size });
  };

  sdk.on('panel.message', async ({ panelId, payload }) => {
    if (!payload?.action) return;
    const screenId = payload.screenId || (panelId.endsWith('-bar') ? panelId.slice(0, -4) : panelId);

    switch (payload.action) {
      case 'add_screen':
        await addScreen();
        break;
      case 'toggle_screen_mode': {
        const s = screens.get(screenId);
        if (!s) break;
        const target = s.mode === 'native' ? 'webview' : 'native';
        if (target === 'native' && !supportsNativeSurface()) break;
        const { pose, scale } = await getLivePoseAndScale(s);
        const updated = await spawnScreen({ ...s, mode: target, pose, scale });
        if (s.primary) defaultMode = updated.mode;
        break;
      }
      case 'set_screen_monitor': {
        const s = screens.get(screenId);
        if (!s) break;
        const monCount = Math.max(1, sdk.bridge.desktopBridge?.monitors?.length || 1);
        const nextMon = Math.max(0, Math.min(Number(payload.monitorIndex) || 0, monCount - 1));
        s.monitorIndex = nextMon;
        if (s.mode === 'native') {
          await sdk.video.update({ id: screenId, monitorIndex: nextMon }).catch(() => {});
          await sdk.video.control({ id: screenId, action: 'client.caps', monitorIndex: nextMon }).catch(() => {});
        }
        break;
      }
      case 'recenter_screen':
        await recenterScreens(screenId);
        break;
      case 'recenter_desktop':
        await recenterScreens(null);
        break;
      case 'close_screen':
        await closeScreen(screenId);
        break;
      case 'close_desktop':
        if (appHost) appHost.stop('windows-desktop').catch(() => {});
        break;
    }
  });

  // Launch primary Windows screen right in front of the user
  await spawnScreen({
    id: 'win-screen-0',
    slotIdx: 0,
    monitorIndex: 0,
    mode: defaultMode,
    primary: true
  });

  // Right Thumbstick click brings Windows screen(s) directly in front of user
  let prevRStick = false;
  sdk.on('telemetry.frame', async (frame) => {
    const rc = frame?.controllers?.right;
    const click = Boolean((rc?.buttonState ?? rc?.buttons ?? 0) & ButtonBits.ThumbRClick);
    if (click && !prevRStick) {
      await recenterScreens(null).catch(() => {});
    }
    prevRStick = click;
  });

  return {
    stop: async () => {
      screens.clear();
    }
  };
}

export async function stop(sdk) {
  // Restore PC speaker/mic defaults & physical monitor only if windows-desktop is stopping
  sdk.bridge?.desktopBridge?.sendToWinBridge({ type: 'monitor.sleep', sleep: false });
  sdk.bridge?.setQuestMicEnabled?.(false).catch(() => {});
}
