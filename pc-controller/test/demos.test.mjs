import assert from 'node:assert/strict';
import { buildDemoModelsMap } from '../src/sdk/glb-builder.mjs';
import { buildDemoTexturesMap } from '../src/sdk/texture-builder.mjs';
import { buildRoomColliders, stepPhysicsBody } from '../src/sdk/room-physics.mjs';

function testGlbBuilder() {
  const models = buildDemoModelsMap();
  const expected = [
    'rock.glb',
    'campfire.glb',
    'pine-tree.glb',
    'lantern.glb',
    'mushroom.glb',
    'target-ring.glb',
    'crystal.glb',
    'wall-mark.glb',
    'saturn-ring.glb',
    'gyro-ring.glb'
  ];
  for (const name of expected) {
    const buf = models[name];
    assert.ok(Buffer.isBuffer(buf), `${name} should be a Buffer`);
    assert.equal(buf.readUInt32LE(0), 0x46546c67, `${name} GLB magic`);
    assert.equal(buf.readUInt32LE(4), 2, `${name} glTF version 2`);
    assert.equal(buf.readUInt32LE(8), buf.length, `${name} total length matches`);
    const jsonLen = buf.readUInt32LE(12);
    assert.equal(buf.readUInt32LE(16), 0x4e4f534a, `${name} JSON chunk`);
    const gltf = JSON.parse(buf.subarray(20, 20 + jsonLen).toString('utf8'));
    assert.equal(gltf.asset.version, '2.0');
    assert.ok(gltf.meshes[0].primitives.length >= 1);
    const binOffset = 20 + jsonLen;
    assert.equal(buf.readUInt32LE(binOffset + 4), 0x004e4942, `${name} BIN chunk`);
  }
  console.log(`GLB BUILDER TEST PASSED (${expected.length} models)`);
}

function testTextureBuilder() {
  const textures = buildDemoTexturesMap();
  const expected = {
    'sun.png': [256, 128],
    'earth.png': [256, 128],
    'mars.png': [256, 128],
    'jupiter.png': [256, 128],
    'saturn.png': [256, 128],
    'moon.png': [128, 64],
    'neon-cube.png': [128, 128],
    'energy-orb.png': [128, 128]
  };
  const pngMagic = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]);
  for (const [name, [w, h]] of Object.entries(expected)) {
    const buf = textures[name];
    assert.ok(Buffer.isBuffer(buf), `${name} should be a Buffer`);
    assert.ok(buf.subarray(0, 8).equals(pngMagic), `${name} PNG magic`);
    assert.equal(buf.subarray(12, 16).toString('ascii'), 'IHDR', `${name} IHDR chunk`);
    assert.equal(buf.readUInt32BE(16), w, `${name} width`);
    assert.equal(buf.readUInt32BE(20), h, `${name} height`);
  }
  console.log(`TEXTURE BUILDER TEST PASSED (${Object.keys(expected).length} PNGs)`);
}

function testRoomPhysics() {
  // Mock MRUK room: floor at y=0, wall at z=2 facing -Z (normal [0,0,-1] -> yaw=PI -> [0,1,0,0])
  const roomData = {
    rooms: [{ uuid: 'r1', bounds: { min: [-3, 0, -3], max: [3, 2.5, 2] } }],
    anchors: [
      {
        uuid: 'floor-1',
        labels: ['FLOOR'],
        pose: { position: [0, 0, 0], rotation: [-0.7071068, 0, 0, 0.7071068] },
        plane2D: { min: [-3, -3], max: [3, 3] }
      },
      {
        uuid: 'wall-1',
        labels: ['WALL_FACE'],
        pose: { position: [0, 1.25, 2.0], rotation: [0, 1, 0, 0] },
        plane2D: { min: [-3, -1.25], max: [3, 1.25] }
      }
    ]
  };
  const roomEnv = buildRoomColliders(roomData);
  const body = {
    position: [0, 1.2, 1.9],
    rotation: [0, 0, 0, 1],
    velocity: [0, 0, 5.0], // thrown straight into wall at z=2.0
    angVel: [1, 0, 0],
    radius: 0.07,
    held: false,
    sleeping: false
  };

  let wallHit = null;
  for (let i = 0; i < 10; i++) {
    stepPhysicsBody(body, 0.016, roomEnv, {
      onImpact: (evt) => {
        if (evt.collider?.label === 'WALL_FACE') wallHit = evt;
      }
    });
  }

  assert.ok(wallHit, 'Expected rock to hit WALL_FACE');
  assert.ok(body.velocity[2] < 0, `Expected Z velocity to bounce negative, got ${body.velocity[2]}`);

  // Now test floor bounce & sleep
  const dropBody = {
    position: [0, 0.3, 0],
    rotation: [0, 0, 0, 1],
    velocity: [0, -2.5, 0],
    angVel: [0, 0, 0],
    radius: 0.07,
    held: false,
    sleeping: false
  };
  let floorHits = 0;
  for (let i = 0; i < 200; i++) {
    stepPhysicsBody(dropBody, 0.016, roomEnv, {
      onImpact: (evt) => {
        if (evt.collider?.label === 'FLOOR') floorHits++;
      }
    });
  }
  assert.ok(floorHits >= 1, 'Expected floor impact');
  assert.ok(dropBody.position[1] >= 0.069, `Expected body to rest above floor, got ${dropBody.position[1]}`);
  console.log('ROOM PHYSICS TEST PASSED');
}

async function testAppCapsules() {
  const fs = await import('node:fs/promises');
  const path = await import('node:path');
  const { fileURLToPath } = await import('node:url');

  const here = path.dirname(fileURLToPath(import.meta.url));
  const appsDir = path.resolve(here, '../../apps');
  const entries = (await fs.readdir(appsDir, { withFileTypes: true })).filter((e) => e.isDirectory()).map((e) => e.name).sort();
  assert.deepEqual(entries, ['_template', 'launcher', 'windows-desktop'], 'Expected only _template, launcher, and windows-desktop in apps/');

  for (const name of entries) {
    const capDir = path.join(appsDir, name);
    const manifest = JSON.parse(await fs.readFile(path.join(capDir, 'manifest.json'), 'utf8'));
    assert.equal(typeof manifest.title, 'string');
    assert.equal(typeof manifest.description, 'string');
    assert.ok(Array.isArray(manifest.tags));
    assert.ok(manifest.topics && Array.isArray(manifest.topics.emits) && Array.isArray(manifest.topics.listens));
    await fs.access(path.join(capDir, 'app.mjs'));
  }

  console.log(`APP CAPSULES TEST PASSED (${entries.join(', ')})`);
}

async function testLanDiscovery() {
  const dgram = await import('node:dgram');
  const { LanDiscoveryBroadcaster } = await import('../src/server/discovery.mjs');
  const broadcaster = new LanDiscoveryBroadcaster({ port: 18765, discoveryPort: 18766, name: 'TestHost' });
  await broadcaster.start();
  try {
    const reply = await new Promise((resolve, reject) => {
      const cli = dgram.createSocket('udp4');
      const timer = setTimeout(() => {
        try { cli.close(); } catch {}
        reject(new Error('LAN discovery probe timed out'));
      }, 2000);
      cli.on('message', (buf) => {
        clearTimeout(timer);
        try { cli.close(); } catch {}
        resolve(JSON.parse(buf.toString('utf8')));
      });
      const probe = Buffer.from(JSON.stringify({ discover: 'quest-spatial-bridge' }));
      cli.send(probe, 0, probe.length, 18766, '127.0.0.1');
    });
    assert.equal(reply.service, 'quest-spatial-bridge');
    assert.equal(reply.name, 'TestHost');
    assert.equal(reply.port, 18765);
    assert.ok(Array.isArray(reply.ips));
    console.log('LAN DISCOVERY TEST PASSED');
  } finally {
    await broadcaster.stop();
  }
}

testGlbBuilder();
testTextureBuilder();
testRoomPhysics();
await testAppCapsules();
await testLanDiscovery();
