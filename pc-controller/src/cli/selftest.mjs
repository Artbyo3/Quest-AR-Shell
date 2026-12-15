import { QuestSdk } from '../sdk/quest-sdk.mjs';

function fmtVec(v) {
  if (!Array.isArray(v)) return 'n/a';
  return `[${v.map((n) => Number(n).toFixed(2)).join(', ')}]`;
}

/**
 * Runs a live end-to-end verification against the connected Quest 3 shell.
 */
export async function runSelfTest({ bridge, assetWatcher, dataDir, durationMs = 4000 }) {
  if (!bridge.isQuestConnected()) {
    throw new Error('Quest 3 shell is not connected on ws://localhost:8765/ws/quest');
  }

  const sdk = new QuestSdk({ bridge, assetWatcher, dataDir, appName: 'selftest' });
  const results = [];

  try {
    console.log('\n[selftest] 1/6 Querying system.info...');
    const info = await sdk.system.info();
    results.push({ step: 'system.info', ok: true, detail: `${info.model || 'Quest'} OS ${info.androidRelease || ''}` });

    console.log('[selftest] 2/6 Enabling color passthrough...');
    await sdk.env.setPassthrough(true);
    results.push({ step: 'env.setPassthrough', ok: true });

    console.log('[selftest] 3/6 Computing pose in front of head & creating anchor...');
    const pose = await sdk.poseInFrontOfHead(1.5, -0.05);
    const anchor = await sdk.anchor.create({ pose, label: 'selftest-anchor', persist: false });
    results.push({ step: 'anchor.create', ok: true, detail: anchor.id });

    console.log('[selftest] 4/6 Spawning test 3D cube + live status panel...');
    await sdk.entity.spawn({
      id: 'selftest-cube',
      type: 'box',
      size: [0.22, 0.22, 0.22],
      pose,
      grabbable: true,
      material: { color: '#38bdf8', roughness: 0.25, metallic: 0.4 }
    });
    await sdk.anchor.attach({ targetType: 'entity', targetId: 'selftest-cube', anchorId: anchor.id });

    const panelPose = {
      position: [pose.position[0], pose.position[1] + 0.35, pose.position[2]],
      rotation: pose.rotation
    };
    await sdk.panel.create({
      id: 'selftest-panel',
      html: `<!doctype html><html><body style="margin:0;background:rgba(12,18,32,0.9);color:#e2e8f0;font-family:sans-serif;display:flex;flex-direction:column;justify-content:center;align-items:center;height:100vh;border:2px solid #38bdf8;border-radius:18px;box-sizing:border-box;padding:16px;">
        <h2 style="margin:0 0 8px 0;color:#38bdf8;">Quest Shell Self-Test OK</h2>
        <p style="margin:0;font-size:15px;">Connected to Windows PC on port 8765</p>
        <p id="t" style="margin:10px 0 0 0;font-size:13px;color:#94a3b8;">Streaming 6DoF telemetry...</p>
      </body></html>`,
      width: 0.7,
      height: 0.35,
      pose: panelPose,
      transparent: true,
      grabbable: true
    });
    results.push({ step: 'spawn+panel', ok: true });

    console.log('[selftest] 5/6 Triggering controller haptic pulse...');
    await sdk.haptics.trigger({ hand: 'both', amplitude: 0.35, durationMs: 60, frequencyHz: 160 });
    results.push({ step: 'haptics.trigger', ok: true });

    console.log(`[selftest] 6/6 Listening for live telemetry (${durationMs / 1000}s)...`);
    await sdk.telemetry.configure({ rateHz: 20, head: true, controllers: true, hands: true, inputEvents: true });

    let frameCount = 0;
    const unsub = sdk.on('telemetry.frame', (frame) => {
      frameCount++;
      if (frameCount === 1 || frameCount % 20 === 0) {
        const hPos = fmtVec(frame?.head?.position);
        const lPos = fmtVec(frame?.controllers?.left?.position);
        const rPos = fmtVec(frame?.controllers?.right?.position);
        console.log(`  telemetry #${frameCount}: head=${hPos} left=${lPos} right=${rPos}`);
      }
    });

    await new Promise((r) => setTimeout(r, durationMs));
    unsub();
    results.push({ step: 'telemetry.frame', ok: frameCount > 0, detail: `${frameCount} frames` });

    console.log('\n=== SELF-TEST SUMMARY ===');
    for (const r of results) {
      console.log(`  [${r.ok ? 'PASS' : 'FAIL'}] ${r.step}${r.detail ? ` (${r.detail})` : ''}`);
    }
    return { ok: results.every((r) => r.ok), results };
  } finally {
    sdk.disposeListeners();
  }
}
