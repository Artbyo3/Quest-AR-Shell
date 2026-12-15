import { ButtonBits } from '../../pc-controller/src/sdk/room-physics.mjs';

export const meta = {
  name: 'launcher',
  title: 'Quest-AR-Shell Launcher',
  description: 'Multi-app dock for running multiple isolated XR apps simultaneously inside your shared room.'
};

export async function start(sdk, { appHost } = {}) {
  await sdk.env.setPassthrough(true);
  await sdk.grab.configure({ enabled: true }).catch(() => {});
  await sdk.telemetry.configure({ rateHz: 20, head: true, controllers: true, inputEvents: true }).catch(() => {});

  const roomEnv = await sdk.room.getColliders({ load: false }).catch(() => null);
  let visible = true;
  let statusText = 'Spatial Kernel active — run multiple apps together in one room.';

  const dockPose = () => sdk.safePoseInFrontOfHead(0.76, -0.10, {
    roomEnv,
    leftOffset: 0.44,
    margin: 0.25
  });

  await sdk.panel.create({
    id: 'dock',
    url: sdk.appUrl('panel.html'),
    width: 0.88,
    height: 0.62,
    pose: await dockPose(),
    transparent: true,
    grabbable: true,
    grabMode: 'universal',
    resizable: true
  });

  const pushState = async () => {
    if (!appHost) return;
    const apps = await appHost.listApps().catch(() => []);
    const usage = appHost.broker?.getUsage() || {};
    const worldSnap = appHost.worldBus?.getSnapshot() || { objects: [], topics: [] };
    const payload = {
      apps,
      usage,
      world: {
        objectCount: worldSnap.objects.length,
        topicCount: worldSnap.topics.length
      },
      status: statusText
    };
    await sdk.panel.evalJs('dock', `window.onLauncherState && window.onLauncherState(${JSON.stringify(payload)})`).catch(() => {});
  };

  sdk.on('panel.message', async ({ panelId, payload }) => {
    if (panelId !== 'dock' || !payload?.action || !appHost) return;
    try {
      switch (payload.action) {
        case 'ready':
          await pushState();
          break;
        case 'toggle_app': {
          const name = payload.name;
          if (!name || name === 'launcher') break;
          if (appHost.runningApps.has(name)) {
            await appHost.stop(name);
            statusText = `Closed ${name}.`;
          } else {
            await appHost.start(name);
            statusText = `Launched ${name} in shared space.`;
          }
          await pushState();
          break;
        }
        case 'reload_app': {
          const name = payload.name;
          if (!name || name === 'launcher') break;
          await appHost.reload(name);
          statusText = `Hot-reloaded ${name}.`;
          await pushState();
          break;
        }
        case 'stop_all': {
          for (const entry of appHost.listRunning()) {
            if (entry.name !== 'launcher') {
              await appHost.stop(entry.name);
            }
          }
          statusText = 'Closed all open workspace apps.';
          await pushState();
          break;
        }
        case 'recenter':
          visible = true;
          await sdk.panel.update({ id: 'dock', visible: true, pose: await dockPose(), smoothMs: 220 }).catch(() => {});
          statusText = 'Brought Launcher dock here.';
          await pushState();
          break;
        case 'hide':
          visible = false;
          await sdk.panel.update({ id: 'dock', visible: false }).catch(() => {});
          break;
      }
    } catch (err) {
      statusText = `Error: ${err.message}`;
      await pushState();
    }
  });

  const onAppsChanged = () => {
    pushState().catch(() => {});
  };
  appHost?.on('apps.changed', onAppsChanged);

  // Press Left X or Right B anytime to summon/show Launcher right in front of you
  let prevX = false;
  let prevB = false;
  let lastPushMs = 0;
  sdk.on('telemetry.frame', async (frame) => {
    const lc = frame?.controllers?.left;
    const rc = frame?.controllers?.right;
    const xDown = Boolean((lc?.buttonState ?? lc?.buttons ?? 0) & ButtonBits.X);
    const bDown = Boolean((rc?.buttonState ?? rc?.buttons ?? 0) & ButtonBits.B);
    if ((xDown && !prevX) || (bDown && !prevB)) {
      visible = true;
      await sdk.panel.update({ id: 'dock', visible: true, pose: await dockPose(), smoothMs: 220 }).catch(() => {});
    }
    prevX = xDown;
    prevB = bDown;

    const now = Date.now();
    if (visible && now - lastPushMs > 1200) {
      lastPushMs = now;
      pushState().catch(() => {});
    }
  });

  await pushState();

  return {
    stop: async () => {
      appHost?.off('apps.changed', onAppsChanged);
    }
  };
}
