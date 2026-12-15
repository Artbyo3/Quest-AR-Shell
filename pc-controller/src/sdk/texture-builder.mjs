import { deflateSync } from 'node:zlib';
import { mkdir, writeFile } from 'node:fs/promises';
import path from 'node:path';

const CRC_TABLE = (() => {
  const table = new Uint32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) {
      c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
    }
    table[n] = c >>> 0;
  }
  return table;
})();

function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) {
    c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
  }
  return (c ^ 0xffffffff) >>> 0;
}

function pngChunk(type, data) {
  const lenBuf = Buffer.alloc(4);
  lenBuf.writeUInt32BE(data.length, 0);
  const typeBuf = Buffer.from(type, 'ascii');
  const crcInput = Buffer.concat([typeBuf, data]);
  const crcBuf = Buffer.alloc(4);
  crcBuf.writeUInt32BE(crc32(crcInput), 0);
  return Buffer.concat([lenBuf, typeBuf, data, crcBuf]);
}

/**
 * Encode an RGBA pixel buffer (Uint8Array of length width * height * 4) into a PNG Buffer.
 */
export function encodePngRgba(width, height, rgba) {
  const stride = width * 4;
  const raw = Buffer.alloc((stride + 1) * height);
  for (let y = 0; y < height; y++) {
    const rowStart = y * (stride + 1);
    raw[rowStart] = 0; // Filter type 0 (None)
    const srcStart = y * stride;
    raw.set(rgba.subarray(srcStart, srcStart + stride), rowStart + 1);
  }

  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(width, 0);
  ihdr.writeUInt32BE(height, 4);
  ihdr[8] = 8; // bit depth
  ihdr[9] = 6; // color type RGBA
  ihdr[10] = 0; // compression
  ihdr[11] = 0; // filter
  ihdr[12] = 0; // interlace

  const idat = deflateSync(raw, { level: 6 });
  const sig = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]);
  return Buffer.concat([
    sig,
    pngChunk('IHDR', ihdr),
    pngChunk('IDAT', idat),
    pngChunk('IEND', Buffer.alloc(0))
  ]);
}

function clamp255(v) {
  return v < 0 ? 0 : v > 255 ? 255 : v | 0;
}

function mix(a, b, t) {
  return a + (b - a) * t;
}

function mixRgb(c1, c2, t) {
  return [mix(c1[0], c2[0], t), mix(c1[1], c2[1], t), mix(c1[2], c2[2], t)];
}

function hash3(x, y, z) {
  const s = Math.sin(x * 127.1 + y * 311.7 + z * 74.7) * 43758.5453123;
  return s - Math.floor(s);
}

function valueNoise3D(x, y, z) {
  const xi = Math.floor(x);
  const yi = Math.floor(y);
  const zi = Math.floor(z);
  const xf = x - xi;
  const yf = y - yi;
  const zf = z - zi;
  const u = xf * xf * (3 - 2 * xf);
  const v = yf * yf * (3 - 2 * yf);
  const w = zf * zf * (3 - 2 * zf);

  const c000 = hash3(xi, yi, zi);
  const c100 = hash3(xi + 1, yi, zi);
  const c010 = hash3(xi, yi + 1, zi);
  const c110 = hash3(xi + 1, yi + 1, zi);
  const c001 = hash3(xi, yi, zi + 1);
  const c101 = hash3(xi + 1, yi, zi + 1);
  const c011 = hash3(xi, yi + 1, zi + 1);
  const c111 = hash3(xi + 1, yi + 1, zi + 1);

  return mix(
    mix(mix(c000, c100, u), mix(c010, c110, u), v),
    mix(mix(c001, c101, u), mix(c011, c111, u), v),
    w
  );
}

function fbmSphere(u, v, freq = 3.0, octaves = 4, seed = 0) {
  // Seamless equirectangular spherical mapping onto 3D unit sphere
  const theta = u * Math.PI * 2;
  const phi = v * Math.PI;
  const sx = Math.sin(phi) * Math.cos(theta);
  const sy = Math.cos(phi);
  const sz = Math.sin(phi) * Math.sin(theta);

  let amp = 0.5;
  let f = freq;
  let sum = 0;
  let norm = 0;
  for (let i = 0; i < octaves; i++) {
    sum += amp * valueNoise3D(sx * f + seed, sy * f + seed * 1.7, sz * f - seed * 0.9);
    norm += amp;
    amp *= 0.5;
    f *= 2.05;
  }
  return sum / norm;
}

function generateTexture(width, height, pixelFn) {
  const rgba = new Uint8Array(width * height * 4);
  for (let y = 0; y < height; y++) {
    const v = (y + 0.5) / height;
    for (let x = 0; x < width; x++) {
      const u = (x + 0.5) / width;
      const [r, g, b, a = 255] = pixelFn(u, v, x, y);
      const idx = (y * width + x) * 4;
      rgba[idx] = clamp255(r);
      rgba[idx + 1] = clamp255(g);
      rgba[idx + 2] = clamp255(b);
      rgba[idx + 3] = clamp255(a);
    }
  }
  return encodePngRgba(width, height, rgba);
}

function buildSunPng() {
  return generateTexture(256, 128, (u, v) => {
    const n1 = fbmSphere(u, v, 4.2, 4, 1.3);
    const n2 = fbmSphere(u, v, 11.0, 3, 7.1);
    const heat = Math.min(1, Math.max(0, n1 * 0.72 + n2 * 0.38));
    if (heat < 0.42) return mixRgb([195, 45, 5], [255, 130, 15], heat / 0.42);
    if (heat < 0.75) return mixRgb([255, 130, 15], [255, 225, 85], (heat - 0.42) / 0.33);
    return mixRgb([255, 225, 85], [255, 252, 220], (heat - 0.75) / 0.25);
  });
}

function buildEarthPng() {
  return generateTexture(256, 128, (u, v) => {
    const lat = Math.abs(v - 0.5) * 2;
    const elev = fbmSphere(u, v, 2.7, 4, 4.2);
    const detail = fbmSphere(u, v, 9.5, 3, 12.4);
    const clouds = fbmSphere(u + 0.17, v, 4.5, 4, 29.0);

    let rgb;
    if (lat > 0.84 + (elev - 0.5) * 0.14) {
      rgb = [240, 248, 255]; // Polar ice cap
    } else if (elev < 0.505) {
      const depth = elev / 0.505;
      rgb = mixRgb([10, 42, 112], [28, 122, 198], depth);
    } else {
      const landT = Math.min(1, (elev - 0.505) / 0.35);
      const lush = mixRgb([44, 132, 62], [110, 158, 72], detail);
      const desert = [188, 162, 108];
      const arid = Math.max(0, 1 - Math.abs(lat - 0.25) * 3.5) * (detail > 0.55 ? 0.8 : 0.2);
      rgb = mixRgb(lush, desert, arid);
      if (landT > 0.75) rgb = mixRgb(rgb, [165, 155, 145], (landT - 0.75) / 0.25);
    }

    if (clouds > 0.57) {
      const cAlpha = Math.min(0.88, (clouds - 0.57) * 2.8);
      rgb = mixRgb(rgb, [252, 254, 255], cAlpha);
    }
    return rgb;
  });
}

function buildMarsPng() {
  return generateTexture(256, 128, (u, v) => {
    const lat = Math.abs(v - 0.5) * 2;
    const h = fbmSphere(u, v, 3.6, 4, 19.7);
    const dust = fbmSphere(u, v, 10.2, 3, 2.1);
    if (lat > 0.91 + (h - 0.5) * 0.08) return [236, 226, 218];
    const base = mixRgb([128, 44, 24], [218, 112, 62], h);
    return mixRgb(base, [235, 158, 96], dust * 0.35);
  });
}

function buildJupiterPng() {
  return generateTexture(256, 128, (u, v) => {
    const turb = (fbmSphere(u, v, 6.0, 4, 5.5) - 0.5) * 0.08;
    const bandPhase = (v + turb) * 18.0;
    const band = 0.5 + 0.5 * Math.sin(bandPhase * Math.PI);
    const fine = fbmSphere(u * 2.0, v, 14.0, 3, 8.9);

    let rgb = mixRgb([164, 106, 68], [238, 214, 182], band);
    rgb = mixRgb(rgb, [202, 134, 88], fine * 0.45);

    // Great Red Spot near southern tropic
    const dx = ((u - 0.35 + 1.5) % 1) - 0.5;
    const dy = v - 0.64;
    const dist = Math.hypot(dx * 1.1, dy * 2.3);
    if (dist < 0.085) {
      const spotT = Math.cos((dist / 0.085) * (Math.PI / 2));
      rgb = mixRgb(rgb, [204, 72, 42], spotT * 0.92);
    }
    return rgb;
  });
}

function buildSaturnPng() {
  return generateTexture(256, 128, (u, v) => {
    const turb = (fbmSphere(u, v, 5.0, 3, 14.2) - 0.5) * 0.035;
    const band = 0.5 + 0.5 * Math.sin((v + turb) * 22.0 * Math.PI);
    const band2 = 0.5 + 0.5 * Math.cos((v + turb) * 9.0 * Math.PI);
    const base = mixRgb([192, 166, 116], [238, 218, 174], band * 0.7 + band2 * 0.3);
    const lat = Math.abs(v - 0.5) * 2;
    return lat > 0.85 ? mixRgb(base, [148, 152, 142], (lat - 0.85) / 0.15) : base;
  });
}

function buildMoonPng() {
  return generateTexture(128, 64, (u, v) => {
    const mare = fbmSphere(u, v, 2.5, 4, 33.1);
    const craters = fbmSphere(u, v, 14.0, 3, 41.9);
    const shade = Math.min(1, Math.max(0, 0.35 + mare * 0.48 + (craters - 0.5) * 0.32));
    const g = 90 + shade * 145;
    return [g, g * 0.99, g * 0.96];
  });
}

function buildNeonCubePng() {
  return generateTexture(128, 128, (u, v) => {
    const border = Math.min(u, 1 - u, v, 1 - v);
    const grid = (Math.abs((u * 8) % 1 - 0.5) > 0.44 || Math.abs((v * 8) % 1 - 0.5) > 0.44);
    const diag = Math.abs(Math.abs(u - 0.5) - Math.abs(v - 0.5)) < 0.025;
    const core = Math.hypot(u - 0.5, v - 0.5) < 0.16;

    if (border < 0.065) return [42, 238, 255];
    if (border < 0.095) return [18, 92, 138];
    if (core) return [90, 245, 255];
    if (diag) return [168, 118, 255];
    if (grid) return [32, 74, 112];
    return [18, 24, 38];
  });
}

function buildEnergyOrbPng() {
  return generateTexture(128, 128, (u, v) => {
    const sw = fbmSphere(u, v, 5.2, 4, 55.0);
    const bands = 0.5 + 0.5 * Math.sin((u * 6 + v * 3 + sw * 2.2) * Math.PI * 2);
    const c = mixRgb([36, 128, 255], [220, 90, 255], bands);
    return mixRgb(c, [205, 252, 255], Math.max(0, sw - 0.55) * 1.9);
  });
}

/**
 * Build all procedural PNG textures for Aether Room and return a map of filename -> Buffer.
 */
export function buildDemoTexturesMap() {
  return {
    'sun.png': buildSunPng(),
    'earth.png': buildEarthPng(),
    'mars.png': buildMarsPng(),
    'jupiter.png': buildJupiterPng(),
    'saturn.png': buildSaturnPng(),
    'moon.png': buildMoonPng(),
    'neon-cube.png': buildNeonCubePng(),
    'energy-orb.png': buildEnergyOrbPng()
  };
}

/**
 * Write all procedural PNG textures under <assetsDir>/generated/ and return their relative paths.
 */
export async function ensureDemoTextures(assetsDir) {
  const outDir = path.join(assetsDir, 'generated');
  await mkdir(outDir, { recursive: true });
  const map = buildDemoTexturesMap();
  const relPaths = {};
  for (const [name, buf] of Object.entries(map)) {
    await writeFile(path.join(outDir, name), buf);
    relPaths[name] = `generated/${name}`;
  }
  return relPaths;
}
