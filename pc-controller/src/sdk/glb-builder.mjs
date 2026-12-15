import fs from 'node:fs/promises';
import path from 'node:path';

/**
 * Pure-Node procedural glTF 2.0 binary (.glb) builder for stylized Mixed Reality 3D assets.
 * Generates flat-shaded low-poly meshes with PBR materials (zero external dependencies).
 */

function sub(a, b) {
  return [a[0] - b[0], a[1] - b[1], a[2] - b[2]];
}
function cross(a, b) {
  return [
    a[1] * b[2] - a[2] * b[1],
    a[2] * b[0] - a[0] * b[2],
    a[0] * b[1] - a[1] * b[0]
  ];
}
function norm(v) {
  const l = Math.hypot(v[0], v[1], v[2]) || 1;
  return [v[0] / l, v[1] / l, v[2] / l];
}

class MeshBuilder {
  constructor() {
    this.positions = [];
    this.normals = [];
    this.indices = [];
  }

  addTri(a, b, c) {
    const n = norm(cross(sub(b, a), sub(c, a)));
    const base = this.positions.length / 3;
    this.positions.push(...a, ...b, ...c);
    this.normals.push(...n, ...n, ...n);
    this.indices.push(base, base + 1, base + 2);
  }

  addQuad(a, b, c, d) {
    this.addTri(a, b, c);
    this.addTri(a, c, d);
  }

  addBox(cx, cy, cz, sx, sy, sz) {
    const hx = sx * 0.5, hy = sy * 0.5, hz = sz * 0.5;
    const p = [
      [cx - hx, cy - hy, cz + hz], [cx + hx, cy - hy, cz + hz],
      [cx + hx, cy + hy, cz + hz], [cx - hx, cy + hy, cz + hz],
      [cx - hx, cy - hy, cz - hz], [cx + hx, cy - hy, cz - hz],
      [cx + hx, cy + hy, cz - hz], [cx - hx, cy + hy, cz - hz]
    ];
    this.addQuad(p[0], p[1], p[2], p[3]); // +Z
    this.addQuad(p[5], p[4], p[7], p[6]); // -Z
    this.addQuad(p[1], p[5], p[6], p[2]); // +X
    this.addQuad(p[4], p[0], p[3], p[7]); // -X
    this.addQuad(p[3], p[2], p[6], p[7]); // +Y
    this.addQuad(p[4], p[5], p[1], p[0]); // -Y
  }

  addCone(cx, baseY, cz, radiusBottom, radiusTop, height, segments = 8, capBottom = true, capTop = true) {
    const topY = baseY + height;
    const bot = [];
    const top = [];
    for (let i = 0; i < segments; i++) {
      const a = (i / segments) * Math.PI * 2;
      const cos = Math.cos(a), sin = Math.sin(a);
      bot.push([cx + cos * radiusBottom, baseY, cz + sin * radiusBottom]);
      top.push([cx + cos * radiusTop, topY, cz + sin * radiusTop]);
    }
    for (let i = 0; i < segments; i++) {
      const next = (i + 1) % segments;
      if (radiusTop > 1e-4) {
        this.addQuad(bot[i], top[i], top[next], bot[next]);
      } else {
        this.addTri(bot[i], [cx, topY, cz], bot[next]);
      }
      if (capBottom && radiusBottom > 1e-4) {
        this.addTri([cx, baseY, cz], bot[i], bot[next]);
      }
      if (capTop && radiusTop > 1e-4) {
        this.addTri([cx, topY, cz], top[next], top[i]);
      }
    }
  }

  addDisplacedSphere(radius = 0.08, latSteps = 5, lonSteps = 8, seed = 1337, jitter = 0.24) {
    const hash = (i, j) => {
      const x = Math.sin((i + 1) * 127.1 + (j + 1) * 311.7 + seed * 74.7) * 43758.5453;
      return (x - Math.floor(x)) * 2 - 1;
    };
    const ring = (latIdx) => {
      const phi = (latIdx / latSteps) * Math.PI;
      const y = Math.cos(phi);
      const r = Math.sin(phi);
      const pts = [];
      for (let j = 0; j < lonSteps; j++) {
        const theta = (j / lonSteps) * Math.PI * 2;
        const jMod = (latIdx === 0 || latIdx === latSteps) ? hash(latIdx, 0) : hash(latIdx, j);
        const rad = radius * (1 + jMod * jitter);
        pts.push([r * Math.cos(theta) * rad, y * rad, r * Math.sin(theta) * rad]);
      }
      return pts;
    };
    const rings = [];
    for (let i = 0; i <= latSteps; i++) rings.push(ring(i));
    for (let i = 0; i < latSteps; i++) {
      for (let j = 0; j < lonSteps; j++) {
        const nj = (j + 1) % lonSteps;
        if (i === 0) {
          this.addTri(rings[0][0], rings[1][nj], rings[1][j]);
        } else if (i === latSteps - 1) {
          this.addTri(rings[i][j], rings[i][nj], rings[i + 1][0]);
        } else {
          this.addQuad(rings[i][j], rings[i][nj], rings[i + 1][nj], rings[i + 1][j]);
        }
      }
    }
  }

  addDiscRing(innerR, outerR, thickness, segments = 20, axis = 'z') {
    const halfT = thickness * 0.5;
    const mk = (r, zOff, angle) => {
      const x = Math.cos(angle) * r;
      const y = Math.sin(angle) * r;
      return axis === 'z' ? [x, y, zOff] : [x, zOff, y];
    };
    for (let i = 0; i < segments; i++) {
      const a0 = (i / segments) * Math.PI * 2;
      const a1 = ((i + 1) / segments) * Math.PI * 2;
      const fIn0 = mk(innerR, halfT, a0), fIn1 = mk(innerR, halfT, a1);
      const fOut0 = mk(outerR, halfT, a0), fOut1 = mk(outerR, halfT, a1);
      const bIn0 = mk(innerR, -halfT, a0), bIn1 = mk(innerR, -halfT, a1);
      const bOut0 = mk(outerR, -halfT, a0), bOut1 = mk(outerR, -halfT, a1);

      this.addQuad(fIn0, fOut0, fOut1, fIn1);
      this.addQuad(bOut0, bIn0, bIn1, bOut1);
      this.addQuad(fOut0, bOut0, bOut1, fOut1);
      if (innerR > 1e-4) {
        this.addQuad(bIn0, fIn0, fIn1, bIn1);
      }
    }
  }

  computeBounds() {
    let minX = Infinity, minY = Infinity, minZ = Infinity;
    let maxX = -Infinity, maxY = -Infinity, maxZ = -Infinity;
    for (let i = 0; i < this.positions.length; i += 3) {
      const x = this.positions[i], y = this.positions[i + 1], z = this.positions[i + 2];
      if (x < minX) minX = x; if (y < minY) minY = y; if (z < minZ) minZ = z;
      if (x > maxX) maxX = x; if (y > maxY) maxY = y; if (z > maxZ) maxZ = z;
    }
    return { min: [minX, minY, minZ], max: [maxX, maxY, maxZ] };
  }
}

/**
 * Packs an array of { mesh: MeshBuilder, material: { name, baseColor, roughness, metallic, emissive } } into a .glb Buffer.
 */
export function buildGlbBuffer(parts) {
  const binChunks = [];
  let binOffset = 0;

  const bufferViews = [];
  const accessors = [];
  const materials = [];
  const primitives = [];

  const appendChunk = (buf) => {
    const pad = (4 - (buf.length % 4)) % 4;
    const padded = pad ? Buffer.concat([buf, Buffer.alloc(pad)]) : buf;
    const offset = binOffset;
    binChunks.push(padded);
    binOffset += padded.length;
    return { offset, byteLength: buf.length };
  };

  for (let idx = 0; idx < parts.length; idx++) {
    const { mesh, material } = parts[idx];
    const posArr = new Float32Array(mesh.positions);
    const normArr = new Float32Array(mesh.normals);
    const idxArr = new Uint16Array(mesh.indices);

    const posBuf = Buffer.from(posArr.buffer, posArr.byteOffset, posArr.byteLength);
    const normBuf = Buffer.from(normArr.buffer, normArr.byteOffset, normArr.byteLength);
    const idxBuf = Buffer.from(idxArr.buffer, idxArr.byteOffset, idxArr.byteLength);

    const posView = appendChunk(posBuf);
    const normView = appendChunk(normBuf);
    const idxView = appendChunk(idxBuf);

    const posBvIdx = bufferViews.length;
    bufferViews.push({ buffer: 0, byteOffset: posView.offset, byteLength: posView.byteLength, target: 34962 });
    const normBvIdx = bufferViews.length;
    bufferViews.push({ buffer: 0, byteOffset: normView.offset, byteLength: normView.byteLength, target: 34962 });
    const idxBvIdx = bufferViews.length;
    bufferViews.push({ buffer: 0, byteOffset: idxView.offset, byteLength: idxView.byteLength, target: 34963 });

    const bounds = mesh.computeBounds();
    const vertCount = mesh.positions.length / 3;

    const posAccIdx = accessors.length;
    accessors.push({
      bufferView: posBvIdx,
      componentType: 5126,
      count: vertCount,
      type: 'VEC3',
      min: bounds.min,
      max: bounds.max
    });
    const normAccIdx = accessors.length;
    accessors.push({
      bufferView: normBvIdx,
      componentType: 5126,
      count: vertCount,
      type: 'VEC3'
    });
    const idxAccIdx = accessors.length;
    accessors.push({
      bufferView: idxBvIdx,
      componentType: 5123,
      count: mesh.indices.length,
      type: 'SCALAR'
    });

    const matIdx = materials.length;
    const matDef = {
      name: material?.name || `mat-${idx}`,
      pbrMetallicRoughness: {
        baseColorFactor: material?.baseColor || [0.8, 0.8, 0.8, 1.0],
        roughnessFactor: material?.roughness ?? 0.65,
        metallicFactor: material?.metallic ?? 0.05
      },
      doubleSided: material?.doubleSided ?? true
    };
    if (material?.emissive) {
      matDef.emissiveFactor = material.emissive;
    }
    materials.push(matDef);

    primitives.push({
      attributes: { POSITION: posAccIdx, NORMAL: normAccIdx },
      indices: idxAccIdx,
      material: matIdx
    });
  }

  const binTotal = Buffer.concat(binChunks);
  const gltf = {
    asset: { version: '2.0', generator: 'quest-pc-controller glb-builder' },
    scene: 0,
    scenes: [{ nodes: [0] }],
    nodes: [{ mesh: 0, name: 'Root' }],
    meshes: [{ primitives }],
    materials,
    accessors,
    bufferViews,
    buffers: [{ byteLength: binTotal.length }]
  };

  let jsonBuf = Buffer.from(JSON.stringify(gltf), 'utf8');
  const jsonPad = (4 - (jsonBuf.length % 4)) % 4;
  if (jsonPad) jsonBuf = Buffer.concat([jsonBuf, Buffer.alloc(jsonPad, 0x20)]);

  const totalLen = 12 + 8 + jsonBuf.length + 8 + binTotal.length;
  const header = Buffer.alloc(12);
  header.writeUInt32LE(0x46546c67, 0); // "glTF"
  header.writeUInt32LE(2, 4);
  header.writeUInt32LE(totalLen, 8);

  const jsonHdr = Buffer.alloc(8);
  jsonHdr.writeUInt32LE(jsonBuf.length, 0);
  jsonHdr.writeUInt32LE(0x4e4f534a, 4); // "JSON"

  const binHdr = Buffer.alloc(8);
  binHdr.writeUInt32LE(binTotal.length, 0);
  binHdr.writeUInt32LE(0x004e4942, 4); // "BIN\0"

  return Buffer.concat([header, jsonHdr, jsonBuf, binHdr, binTotal]);
}

export function buildDemoModelsMap() {
  const models = {};

  // 1. Faceted grab-and-throw granite rock (~14cm diameter)
  {
    const m = new MeshBuilder();
    m.addDisplacedSphere(0.068, 5, 8, 42, 0.25);
    models['rock.glb'] = buildGlbBuffer([{
      mesh: m,
      material: { name: 'granite', baseColor: [0.48, 0.50, 0.53, 1.0], roughness: 0.88, metallic: 0.04 }
    }]);
  }

  // 2. Campfire (stone ring + crossed charred logs + glowing warm flame core)
  {
    const stones = new MeshBuilder();
    for (let i = 0; i < 9; i++) {
      const a = (i / 9) * Math.PI * 2;
      const sx = Math.cos(a) * 0.26, sz = Math.sin(a) * 0.26;
      stones.addBox(sx, 0.045, sz, 0.11, 0.09, 0.10);
    }
    const logs = new MeshBuilder();
    logs.addBox(0, 0.06, 0, 0.42, 0.07, 0.07);
    logs.addBox(0, 0.08, 0, 0.07, 0.07, 0.42);

    const flameOuter = new MeshBuilder();
    flameOuter.addCone(0, 0.06, 0, 0.14, 0.005, 0.34, 7);
    flameOuter.addCone(0.06, 0.06, 0.03, 0.08, 0.005, 0.24, 6);
    flameOuter.addCone(-0.05, 0.06, -0.04, 0.08, 0.005, 0.22, 6);

    const flameCore = new MeshBuilder();
    flameCore.addCone(0, 0.07, 0, 0.075, 0.004, 0.22, 6);

    models['campfire.glb'] = buildGlbBuffer([
      { mesh: stones, material: { name: 'stones', baseColor: [0.42, 0.43, 0.46, 1], roughness: 0.9, metallic: 0.05 } },
      { mesh: logs, material: { name: 'wood', baseColor: [0.24, 0.14, 0.08, 1], roughness: 0.9, metallic: 0.0 } },
      { mesh: flameOuter, material: { name: 'flame', baseColor: [1.0, 0.42, 0.06, 1], roughness: 0.3, emissive: [0.95, 0.35, 0.04] } },
      { mesh: flameCore, material: { name: 'flameCore', baseColor: [1.0, 0.88, 0.35, 1], roughness: 0.2, emissive: [1.0, 0.82, 0.25] } }
    ]);
  }

  // 3. Stylized pine tree (~1.65m tall)
  {
    const trunk = new MeshBuilder();
    trunk.addCone(0, 0, 0, 0.11, 0.07, 0.55, 7);
    const leaves = new MeshBuilder();
    leaves.addCone(0, 0.38, 0, 0.56, 0.08, 0.58, 8);
    leaves.addCone(0, 0.78, 0, 0.44, 0.06, 0.52, 8);
    leaves.addCone(0, 1.15, 0, 0.30, 0.005, 0.48, 8);

    models['pine-tree.glb'] = buildGlbBuffer([
      { mesh: trunk, material: { name: 'bark', baseColor: [0.34, 0.21, 0.12, 1], roughness: 0.92 } },
      { mesh: leaves, material: { name: 'pine', baseColor: [0.11, 0.42, 0.20, 1], roughness: 0.78 } }
    ]);
  }

  // 4. Warm camp lantern (~26cm tall, great for placing on real desks)
  {
    const frame = new MeshBuilder();
    frame.addCone(0, 0, 0, 0.085, 0.075, 0.03, 8); // base
    frame.addCone(0, 0.20, 0, 0.095, 0.02, 0.06, 8); // cap
    frame.addBox(-0.062, 0.11, 0, 0.015, 0.18, 0.015);
    frame.addBox(0.062, 0.11, 0, 0.015, 0.18, 0.015);

    const glass = new MeshBuilder();
    glass.addCone(0, 0.03, 0, 0.052, 0.055, 0.17, 8);

    models['lantern.glb'] = buildGlbBuffer([
      { mesh: frame, material: { name: 'iron', baseColor: [0.14, 0.16, 0.19, 1], roughness: 0.45, metallic: 0.75 } },
      { mesh: glass, material: { name: 'glow', baseColor: [1.0, 0.76, 0.30, 1], roughness: 0.2, emissive: [0.95, 0.65, 0.18] } }
    ]);
  }

  // 5. Woodland mushroom (~16cm tall)
  {
    const stem = new MeshBuilder();
    stem.addCone(0, 0, 0, 0.028, 0.022, 0.09, 7);
    const cap = new MeshBuilder();
    cap.addCone(0, 0.085, 0, 0.085, 0.015, 0.065, 9);
    models['mushroom.glb'] = buildGlbBuffer([
      { mesh: stem, material: { name: 'stem', baseColor: [0.92, 0.89, 0.80, 1], roughness: 0.8 } },
      { mesh: cap, material: { name: 'cap', baseColor: [0.85, 0.18, 0.18, 1], roughness: 0.55 } }
    ]);
  }

  // 6. Wall Bullseye Target Ring (faces +Z, 52cm outer diameter)
  {
    const outer = new MeshBuilder();
    outer.addDiscRing(0.18, 0.26, 0.022, 22, 'z');
    const mid = new MeshBuilder();
    mid.addDiscRing(0.09, 0.18, 0.025, 20, 'z');
    const center = new MeshBuilder();
    center.addDiscRing(0.0, 0.09, 0.028, 16, 'z');

    models['target-ring.glb'] = buildGlbBuffer([
      { mesh: outer, material: { name: 'redOuter', baseColor: [0.92, 0.18, 0.22, 1], roughness: 0.45, emissive: [0.25, 0.03, 0.03] } },
      { mesh: mid, material: { name: 'whiteMid', baseColor: [0.96, 0.96, 0.98, 1], roughness: 0.5 } },
      { mesh: center, material: { name: 'goldCore', baseColor: [0.98, 0.76, 0.12, 1], roughness: 0.35, emissive: [0.35, 0.22, 0.02] } }
    ]);
  }

  // 7. Faceted Glowing Crystal Shard (for visualizer & wall blaster)
  {
    const shard = new MeshBuilder();
    shard.addCone(0, 0, 0, 0.075, 0.002, 0.18, 6);
    shard.addCone(0, -0.09, 0, 0.002, 0.075, 0.09, 6);
    models['crystal.glb'] = buildGlbBuffer([{
      mesh: shard,
      material: { name: 'crystal', baseColor: [0.22, 0.74, 0.97, 1], roughness: 0.18, metallic: 0.25, emissive: [0.12, 0.45, 0.75] }
    }]);
  }

  // 8. Flat wall impact marker / splat disc (faces +Z)
  {
    const disc = new MeshBuilder();
    disc.addDiscRing(0.0, 0.055, 0.008, 12, 'z');
    models['wall-mark.glb'] = buildGlbBuffer([{
      mesh: disc,
      material: { name: 'mark', baseColor: [0.98, 0.55, 0.12, 1], roughness: 0.4, emissive: [0.7, 0.3, 0.04] }
    }]);
  }

  // 9. Flat banded Saturn planetary ring (XZ plane, ~0.26m outer radius at scale 1)
  {
    const inner = new MeshBuilder();
    inner.addDiscRing(0.135, 0.175, 0.004, 36, 'y');
    const mid = new MeshBuilder();
    mid.addDiscRing(0.180, 0.228, 0.004, 36, 'y');
    const outer = new MeshBuilder();
    outer.addDiscRing(0.236, 0.265, 0.003, 36, 'y');

    models['saturn-ring.glb'] = buildGlbBuffer([
      { mesh: inner, material: { name: 'ringInner', baseColor: [0.68, 0.60, 0.48, 1], roughness: 0.72, metallic: 0.05 } },
      { mesh: mid, material: { name: 'ringMid', baseColor: [0.90, 0.82, 0.66, 1], roughness: 0.6, metallic: 0.08 } },
      { mesh: outer, material: { name: 'ringOuter', baseColor: [0.76, 0.68, 0.54, 1], roughness: 0.68, metallic: 0.05 } }
    ]);
  }

  // 10. Sleek metallic gyro halo ring (XZ plane, ~0.18m outer radius)
  {
    const halo = new MeshBuilder();
    halo.addDiscRing(0.155, 0.18, 0.012, 32, 'y');
    const trim = new MeshBuilder();
    trim.addDiscRing(0.146, 0.155, 0.016, 32, 'y');

    models['gyro-ring.glb'] = buildGlbBuffer([
      { mesh: halo, material: { name: 'gyroMetal', baseColor: [0.16, 0.22, 0.32, 1], roughness: 0.25, metallic: 0.88 } },
      { mesh: trim, material: { name: 'gyroAccent', baseColor: [0.24, 0.90, 1.0, 1], roughness: 0.2, metallic: 0.4, emissive: [0.15, 0.68, 0.92] } }
    ]);
  }

  return models;
}

/**
 * Ensures all procedural demo .glb models exist under pc-controller/assets/generated/.
 */
export async function ensureDemoAssets(assetsDir) {
  const genDir = path.join(assetsDir, 'generated');
  await fs.mkdir(genDir, { recursive: true });
  const models = buildDemoModelsMap();
  const created = [];
  for (const [filename, buffer] of Object.entries(models)) {
    const outPath = path.join(genDir, filename);
    await fs.writeFile(outPath, buffer);
    created.push(`generated/${filename}`);
  }
  return created;
}
