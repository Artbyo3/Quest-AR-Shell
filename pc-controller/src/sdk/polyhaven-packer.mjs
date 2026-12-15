import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';

export const PHOTOREAL_ASSETS = {
  models: [
    'potted_plant_01',
    'potted_plant_02',
    'fern_02',
    'calathea_orbifolia_01',
    'boulder_01',
    'moss_01',
    'Lantern_01',
    'rock_07',
    'antique_ceramic_vase_01'
  ],
  panorama: {
    id: 'bell_park_dawn',
    file: 'bell_park_dawn.jpg'
  }
};

function mimeFromUri(uri = '') {
  const lower = uri.toLowerCase();
  if (lower.endsWith('.png')) return 'image/png';
  if (lower.endsWith('.webp')) return 'image/webp';
  return 'image/jpeg';
}

async function fetchBuffer(url) {
  const res = await fetch(url);
  if (!res.ok) {
    throw new Error(`HTTP ${res.status} fetching ${url}`);
  }
  return Buffer.from(await res.arrayBuffer());
}

async function fetchJson(url) {
  const res = await fetch(url);
  if (!res.ok) {
    throw new Error(`HTTP ${res.status} fetching ${url}`);
  }
  return res.json();
}

function resolveIncludeUrl(uri, baseUrl, includeMap = {}) {
  if (includeMap[uri]?.url) return includeMap[uri].url;
  const decoded = decodeURIComponent(uri);
  if (includeMap[decoded]?.url) return includeMap[decoded].url;
  const baseName = path.posix.basename(decoded);
  for (const [k, v] of Object.entries(includeMap)) {
    if (path.posix.basename(k) === baseName && v?.url) return v.url;
  }
  return new URL(uri, baseUrl).toString();
}

/**
 * Downloads a 1K PBR glTF + .bin + texture maps from Poly Haven and packs them
 * into a self-contained binary .glb file.
 */
async function packPolyHavenModelToGlb(modelId, outPath) {
  const filesMeta = await fetchJson(`https://api.polyhaven.com/files/${encodeURIComponent(modelId)}`);
  const entry = filesMeta?.gltf?.['1k']?.gltf || filesMeta?.gltf?.['2k']?.gltf;
  if (!entry?.url) {
    throw new Error(`No 1K/2K glTF entry found for Poly Haven model "${modelId}"`);
  }

  const gltfUrl = entry.url;
  const includeMap = entry.include || {};
  const gltf = await fetchJson(gltfUrl);

  const chunks = [];
  let binByteOffset = 0;

  // 1. Pack external buffer(s) first and remap bufferView buffer index to 0
  const bufferBaseOffsets = [];
  const origBuffers = gltf.buffers || [];
  for (let i = 0; i < origBuffers.length; i++) {
    const b = origBuffers[i];
    let bufData;
    if (b.uri && b.uri.startsWith('data:')) {
      const b64 = b.uri.split(',')[1] || '';
      bufData = Buffer.from(b64, 'base64');
    } else if (b.uri) {
      const url = resolveIncludeUrl(b.uri, gltfUrl, includeMap);
      bufData = await fetchBuffer(url);
    } else {
      bufData = Buffer.alloc(b.byteLength || 0);
    }
    const pad = (4 - (binByteOffset % 4)) % 4;
    if (pad) {
      chunks.push(Buffer.alloc(pad, 0));
      binByteOffset += pad;
    }
    bufferBaseOffsets[i] = binByteOffset;
    chunks.push(bufData);
    binByteOffset += bufData.length;
  }

  gltf.bufferViews = gltf.bufferViews || [];
  for (const bv of gltf.bufferViews) {
    const base = bufferBaseOffsets[bv.buffer ?? 0] || 0;
    bv.buffer = 0;
    bv.byteOffset = (bv.byteOffset || 0) + base;
  }

  // 2. Embed every referenced image directly into the single BIN chunk
  const origImages = gltf.images || [];
  for (let i = 0; i < origImages.length; i++) {
    const img = origImages[i];
    if (img.bufferView !== undefined && !img.uri) continue;

    let imgBuf;
    let mimeType = img.mimeType || mimeFromUri(img.uri);
    if (img.uri && img.uri.startsWith('data:')) {
      const [hdr, b64] = img.uri.split(',');
      const m = /data:([^;]+)/.exec(hdr);
      if (m) mimeType = m[1];
      imgBuf = Buffer.from(b64 || '', 'base64');
    } else if (img.uri) {
      const url = resolveIncludeUrl(img.uri, gltfUrl, includeMap);
      imgBuf = await fetchBuffer(url);
    } else {
      continue;
    }

    const pad = (4 - (binByteOffset % 4)) % 4;
    if (pad) {
      chunks.push(Buffer.alloc(pad, 0));
      binByteOffset += pad;
    }

    const bvIndex = gltf.bufferViews.length;
    gltf.bufferViews.push({
      buffer: 0,
      byteOffset: binByteOffset,
      byteLength: imgBuf.length
    });
    chunks.push(imgBuf);
    binByteOffset += imgBuf.length;

    delete img.uri;
    img.bufferView = bvIndex;
    img.mimeType = mimeType;
  }

  const binPad = (4 - (binByteOffset % 4)) % 4;
  if (binPad) {
    chunks.push(Buffer.alloc(binPad, 0));
    binByteOffset += binPad;
  }

  gltf.buffers = [{ byteLength: binByteOffset }];

  let jsonBuf = Buffer.from(JSON.stringify(gltf), 'utf8');
  const jsonPad = (4 - (jsonBuf.length % 4)) % 4;
  if (jsonPad) {
    jsonBuf = Buffer.concat([jsonBuf, Buffer.alloc(jsonPad, 0x20)]);
  }

  const totalLen = 12 + 8 + jsonBuf.length + 8 + binByteOffset;
  const header = Buffer.alloc(12);
  header.writeUInt32LE(0x46546c67, 0); // 'glTF'
  header.writeUInt32LE(2, 4);
  header.writeUInt32LE(totalLen, 8);

  const jsonHdr = Buffer.alloc(8);
  jsonHdr.writeUInt32LE(jsonBuf.length, 0);
  jsonHdr.writeUInt32LE(0x4e4f534a, 4); // 'JSON'

  const binHdr = Buffer.alloc(8);
  binHdr.writeUInt32LE(binByteOffset, 0);
  binHdr.writeUInt32LE(0x004e4942, 4); // 'BIN\0'

  const finalGlb = Buffer.concat([header, jsonHdr, jsonBuf, binHdr, ...chunks]);
  const tmpPath = `${outPath}.part`;
  await fsp.writeFile(tmpPath, finalGlb);
  await fsp.rename(tmpPath, outPath);
  return finalGlb.length;
}

/**
 * Ensures all Poly Haven photoscanned PBR .glb models and HDRI panorama JPG
 * exist inside `assetsDir/photoreal/`. Skips valid cached files.
 */
export async function ensurePhotorealAssets(assetsDir, { onProgress } = {}) {
  const dir = path.join(assetsDir, 'photoreal');
  await fsp.mkdir(dir, { recursive: true });

  const results = [];
  for (const id of PHOTOREAL_ASSETS.models) {
    const outPath = path.join(dir, `${id}.glb`);
    const st = await fsp.stat(outPath).catch(() => null);
    if (st && st.size > 4096) {
      results.push({ id, path: outPath, size: st.size, cached: true });
      continue;
    }
    onProgress?.(`Fetching & packing PBR model: ${id}...`);
    const size = await packPolyHavenModelToGlb(id, outPath);
    results.push({ id, path: outPath, size, cached: false });
  }

  const panoOut = path.join(dir, PHOTOREAL_ASSETS.panorama.file);
  const panoStat = await fsp.stat(panoOut).catch(() => null);
  if (panoStat && panoStat.size > 4096) {
    results.push({ id: PHOTOREAL_ASSETS.panorama.id, path: panoOut, size: panoStat.size, cached: true });
  } else {
    onProgress?.(`Fetching panorama: ${PHOTOREAL_ASSETS.panorama.id}...`);
    const meta = await fetchJson(`https://api.polyhaven.com/files/${PHOTOREAL_ASSETS.panorama.id}`);
    const url = meta?.tonemapped?.url;
    if (!url) throw new Error(`Missing tonemapped panorama URL for ${PHOTOREAL_ASSETS.panorama.id}`);
    const buf = await fetchBuffer(url);
    const tmp = `${panoOut}.part`;
    await fsp.writeFile(tmp, buf);
    await fsp.rename(tmp, panoOut);
    results.push({ id: PHOTOREAL_ASSETS.panorama.id, path: panoOut, size: buf.length, cached: false });
  }

  return results;
}
