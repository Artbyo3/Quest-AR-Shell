export const meta = {
  name: 'template',
  title: 'Template Spatial App',
  description: 'Self-contained v2 starter app with scoped IDs, physics tags, and World Bus support.'
};

export async function start(sdk) {
  await sdk.env.setPassthrough(true);
  const roomEnv = await sdk.room.getColliders({ load: true }).catch(() => null);
  const pose = await sdk.safePoseInFrontOfHead(1.2, 0.0, { roomEnv });

  await sdk.panel.create({
    id: 'main-panel',
    url: sdk.appUrl('panel.html'),
    width: 0.9,
    height: 0.55,
    pose,
    transparent: true,
    grabbable: true,
    grabMode: 'universal'
  });

  let seq = 0;
  sdk.on('panel.message', async ({ panelId, payload }) => {
    if (panelId !== 'main-panel' || payload?.action !== 'spawn_cube') return;
    const id = `cube-${++seq}`;
    const cubePose = await sdk.safePoseInFrontOfHead(0.95, -0.1, { roomEnv });
    await sdk.entity.spawn({
      id,
      type: 'box',
      size: [0.18, 0.18, 0.18],
      pose: cubePose,
      grabbable: true,
      tags: ['grabbable', 'projectile'],
      material: { color: '#38bdf8', roughness: 0.3 }
    });
    await sdk.physics.setBody({
      id,
      state: 'dynamic',
      shape: 'box',
      dimensions: [0.18, 0.18, 0.18],
      enableCollisionEvents: true
    }).catch(() => {});
  });

  sdk.world.onImpact(({ otherTags, impulse }) => {
    if (impulse > 0.4) {
      sdk.panel.evalJs('main-panel', `console.log('Impact with:', ${JSON.stringify(otherTags)})`).catch(() => {});
    }
  });
}

export async function stop() {
  // Kernel automatically cleans owned entities/panels/lights and releases shared leases
}
