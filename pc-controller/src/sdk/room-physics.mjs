/**
 * Real-room MRUK geometry parsing & 60Hz rigid-body / projectile collision engine.
 * Works directly with sdk.room.query() results and Meta Spatial SDK (+Y up, +Z forward).
 */

export const ButtonBits = {
  A: 1,
  B: 2,
  X: 4,
  Y: 8,
  TriggerL: 16,
  TriggerR: 32,
  SqueezeL: 64,
  SqueezeR: 128,
  ThumbLL: 256,
  ThumbLR: 512,
  ThumbRL: 1024,
  ThumbRR: 2048,
  ThumbLU: 4096,
  ThumbLD: 8192,
  ThumbRU: 16384,
  ThumbRD: 32768,
  ThumbLClick: 65536,
  ThumbRClick: 131072
};

export function vecAdd(a, b) {
  return [a[0] + b[0], a[1] + b[1], a[2] + b[2]];
}
export function vecSub(a, b) {
  return [a[0] - b[0], a[1] - b[1], a[2] - b[2]];
}
export function vecScale(a, s) {
  return [a[0] * s, a[1] * s, a[2] * s];
}
export function vecDot(a, b) {
  return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
}
export function vecLen(a) {
  return Math.hypot(a[0], a[1], a[2]);
}
export function vecNorm(a) {
  const l = vecLen(a) || 1;
  return [a[0] / l, a[1] / l, a[2] / l];
}

export function rotateVecByQuat(v, q) {
  const [vx, vy, vz] = v;
  const [qx, qy, qz, qw] = q;
  const ix = qw * vx + qy * vz - qz * vy;
  const iy = qw * vy + qz * vx - qx * vz;
  const iz = qw * vz + qx * vy - qy * vx;
  const iw = -qx * vx - qy * vy - qz * vz;
  return [
    ix * qw + iw * -qx + iy * -qz - iz * -qy,
    iy * qw + iw * -qy + iz * -qx - ix * -qz,
    iz * qw + iw * -qz + ix * -qy - iy * -qx
  ];
}

export function conjugateQuat(q) {
  return [-q[0], -q[1], -q[2], q[3]];
}

export function mulQuat(a, b) {
  const [ax, ay, az, aw] = a;
  const [bx, by, bz, bw] = b;
  return [
    aw * bx + ax * bw + ay * bz - az * by,
    aw * by - ax * bz + ay * bw + az * bx,
    aw * bz + ax * by - ay * bx + az * bw,
    aw * bw - ax * bx - ay * by - az * bz
  ];
}

/**
 * Returns a quaternion whose +Z axis points along `forwardVec` (with world +Y up).
 */
export function quatFromForward(forwardVec) {
  const f = vecNorm(forwardVec);
  const upRef = Math.abs(f[1]) > 0.98 ? [0, 0, 1] : [0, 1, 0];
  // right = normalize(cross(upRef, f))
  let rx = upRef[1] * f[2] - upRef[2] * f[1];
  let ry = upRef[2] * f[0] - upRef[0] * f[2];
  let rz = upRef[0] * f[1] - upRef[1] * f[0];
  const rLen = Math.hypot(rx, ry, rz) || 1;
  rx /= rLen; ry /= rLen; rz /= rLen;
  // up = cross(f, r)
  const ux = f[1] * rz - f[2] * ry;
  const uy = f[2] * rx - f[0] * rz;
  const uz = f[0] * ry - f[1] * rx;

  // Rotation matrix columns: X=right, Y=up, Z=f
  const trace = rx + uy + f[2];
  let qw, qx, qy, qz;
  if (trace > 0) {
    const s = 0.5 / Math.sqrt(trace + 1.0);
    qw = 0.25 / s;
    qx = (uz - f[1]) * s;
    qy = (f[0] - rz) * s;
    qz = (ry - ux) * s;
  } else if (rx > uy && rx > f[2]) {
    const s = 2.0 * Math.sqrt(1.0 + rx - uy - f[2]);
    qw = (uz - f[1]) / s;
    qx = 0.25 * s;
    qy = (ux + ry) / s;
    qz = (f[0] + rz) / s;
  } else if (uy > f[2]) {
    const s = 2.0 * Math.sqrt(1.0 + uy - rx - f[2]);
    qw = (f[0] - rz) / s;
    qx = (ux + ry) / s;
    qy = 0.25 * s;
    qz = (f[1] + uz) / s;
  } else {
    const s = 2.0 * Math.sqrt(1.0 + f[2] - rx - uy);
    qw = (ry - ux) / s;
    qx = (f[0] + rz) / s;
    qy = (f[1] + uz) / s;
    qz = 0.25 * s;
  }
  const l = Math.hypot(qx, qy, qz, qw) || 1;
  return [qx / l, qy / l, qz / l, qw / l];
}

/**
 * Extracts structured MRUK colliders (planes + 3D furniture boxes) from sdk.room.query().
 */
export function buildRoomColliders(roomData) {
  const anchors = roomData?.anchors || [];
  const roomBounds = roomData?.rooms?.[0]?.bounds || null;
  const colliders = [];

  let floorY = roomBounds?.min?.[1] ?? 0.0;
  let ceilingY = roomBounds?.max?.[1] ?? 2.6;

  for (const anc of anchors) {
    const labels = Array.isArray(anc.labels) ? anc.labels : [];
    const primary = labels[0] || 'UNKNOWN';
    if (primary === 'GLOBAL_MESH') continue;

    const pose = anc.pose;
    if (!pose?.position || !pose?.rotation) continue;

    if (primary === 'FLOOR') {
      floorY = pose.position[1];
    } else if (primary === 'CEILING') {
      ceilingY = pose.position[1];
    }

    if (anc.volume3D?.min && anc.volume3D?.max) {
      colliders.push({
        kind: 'box',
        uuid: anc.uuid,
        label: primary,
        labels,
        position: pose.position,
        rotation: pose.rotation,
        invRotation: conjugateQuat(pose.rotation),
        min: anc.volume3D.min,
        max: anc.volume3D.max
      });
    } else if (anc.plane2D?.min && anc.plane2D?.max) {
      const normal = vecNorm(rotateVecByQuat([0, 0, 1], pose.rotation));
      colliders.push({
        kind: 'plane',
        uuid: anc.uuid,
        label: primary,
        labels,
        position: pose.position,
        rotation: pose.rotation,
        invRotation: conjugateQuat(pose.rotation),
        normal,
        min2D: anc.plane2D.min,
        max2D: anc.plane2D.max,
        width: anc.plane2D.max[0] - anc.plane2D.min[0],
        height: anc.plane2D.max[1] - anc.plane2D.min[1]
      });
    }
  }

  return { colliders, floorY, ceilingY, roomBounds };
}

export function getRoomWalls(roomColliders) {
  return (roomColliders?.colliders || [])
    .filter((c) => c.kind === 'plane' && c.label === 'WALL_FACE' && c.width >= 0.45)
    .sort((a, b) => (b.width * b.height) - (a.width * a.height));
}

export function getRoomFurniture(roomColliders, labels = ['TABLE', 'COUCH', 'BED', 'STORAGE']) {
  const set = new Set(labels);
  return (roomColliders?.colliders || []).filter((c) => c.kind === 'box' && set.has(c.label));
}

/**
 * Computes the world-space AABB top Y and center of an MRUK volume3D anchor.
 */
export function getBoxWorldBounds(box) {
  const corners = [];
  for (const x of [box.min[0], box.max[0]]) {
    for (const y of [box.min[1], box.max[1]]) {
      for (const z of [box.min[2], box.max[2]]) {
        const w = vecAdd(box.position, rotateVecByQuat([x, y, z], box.rotation));
        corners.push(w);
      }
    }
  }
  let minX = Infinity, minY = Infinity, minZ = Infinity;
  let maxX = -Infinity, maxY = -Infinity, maxZ = -Infinity;
  for (const c of corners) {
    if (c[0] < minX) minX = c[0]; if (c[1] < minY) minY = c[1]; if (c[2] < minZ) minZ = c[2];
    if (c[0] > maxX) maxX = c[0]; if (c[1] > maxY) maxY = c[1]; if (c[2] > maxZ) maxZ = c[2];
  }
  return {
    min: [minX, minY, minZ],
    max: [maxX, maxY, maxZ],
    center: [(minX + maxX) * 0.5, (minY + maxY) * 0.5, (minZ + maxZ) * 0.5],
    topY: maxY
  };
}

/**
 * Integrates one rigid-body sphere against MRUK walls, floor, ceiling, and furniture volumes.
 * Mutates `body.position`, `body.velocity`, `body.rotation`, `body.sleeping`.
 */
export function stepPhysicsBody(body, dt, roomEnv, { gravity = -9.81, restitution = 0.52, friction = 0.86, onImpact = null } = {}) {
  if (body.held || body.sleeping) return;

  const r = body.radius ?? 0.068;
  body.velocity[1] += gravity * dt;
  // Mild air damping
  body.velocity[0] *= (1 - 0.15 * dt);
  body.velocity[2] *= (1 - 0.15 * dt);

  body.position[0] += body.velocity[0] * dt;
  body.position[1] += body.velocity[1] * dt;
  body.position[2] += body.velocity[2] * dt;

  // Spin rotation visually while moving
  if (body.angVel) {
    const angle = vecLen(body.angVel) * dt;
    if (angle > 1e-4) {
      const axis = vecNorm(body.angVel);
      const half = angle * 0.5;
      const s = Math.sin(half);
      const dq = [axis[0] * s, axis[1] * s, axis[2] * s, Math.cos(half)];
      body.rotation = mulQuat(dq, body.rotation);
    }
  }

  let bestPenetration = 0;
  let bestHit = null;

  const checkHit = (pen, normal, point, collider) => {
    if (pen > bestPenetration) {
      bestPenetration = pen;
      bestHit = { pen, normal, point, collider };
    }
  };

  // Collide against MRUK planes (walls/floor/ceiling/doors/windows) and 3D furniture boxes
  const colliders = roomEnv?.colliders || [];
  for (const col of colliders) {
    if (col.kind === 'plane') {
      const rel = vecSub(body.position, col.position);
      const local = rotateVecByQuat(rel, col.invRotation);
      // Clamp within plane 2D bounds (with small margin)
      const cx = Math.max(col.min2D[0], Math.min(col.max2D[0], local[0]));
      const cy = Math.max(col.min2D[1], Math.min(col.max2D[1], local[1]));
      const dx = local[0] - cx;
      const dy = local[1] - cy;
      const dz = local[2];
      const dist = Math.hypot(dx, dy, dz);
      // Treat plane as two-sided thin slab when within bounds along X/Y, or front-facing
      if (dist < r && Math.abs(dx) < r && Math.abs(dy) < r) {
        const sign = dz >= 0 ? 1 : -1;
        const localN = [0, 0, sign];
        const worldN = vecNorm(rotateVecByQuat(localN, col.rotation));
        const worldPt = vecAdd(col.position, rotateVecByQuat([cx, cy, 0], col.rotation));
        checkHit(r - Math.abs(dz), worldN, worldPt, col);
      }
    } else if (col.kind === 'box') {
      const rel = vecSub(body.position, col.position);
      const local = rotateVecByQuat(rel, col.invRotation);
      const cx = Math.max(col.min[0], Math.min(col.max[0], local[0]));
      const cy = Math.max(col.min[1], Math.min(col.max[1], local[1]));
      const cz = Math.max(col.min[2], Math.min(col.max[2], local[2]));
      const dx = local[0] - cx;
      const dy = local[1] - cy;
      const dz = local[2] - cz;
      const distSq = dx * dx + dy * dy + dz * dz;
      if (distSq < r * r) {
        const dist = Math.sqrt(distSq);
        let localN;
        let pen;
        if (dist > 1e-5) {
          localN = [dx / dist, dy / dist, dz / dist];
          pen = r - dist;
        } else {
          // Center inside box: push out nearest face
          const dMinX = Math.abs(local[0] - col.min[0]);
          const dMaxX = Math.abs(col.max[0] - local[0]);
          const dMinY = Math.abs(local[1] - col.min[1]);
          const dMaxY = Math.abs(col.max[1] - local[1]);
          const dMinZ = Math.abs(local[2] - col.min[2]);
          const dMaxZ = Math.abs(col.max[2] - local[2]);
          const m = Math.min(dMinX, dMaxX, dMinY, dMaxY, dMinZ, dMaxZ);
          if (m === dMinX) localN = [-1, 0, 0];
          else if (m === dMaxX) localN = [1, 0, 0];
          else if (m === dMinY) localN = [0, -1, 0];
          else if (m === dMaxY) localN = [0, 1, 0];
          else if (m === dMinZ) localN = [0, 0, -1];
          else localN = [0, 0, 1];
          pen = r + m;
        }
        const worldN = vecNorm(rotateVecByQuat(localN, col.rotation));
        const worldPt = vecAdd(col.position, rotateVecByQuat([cx, cy, cz], col.rotation));
        checkHit(pen, worldN, worldPt, col);
      }
    }
  }

  // Fallback floor/ceiling safety bounds in case MRUK has gaps or no room scan
  const floorY = roomEnv?.floorY ?? 0.0;
  const ceilY = roomEnv?.ceilingY ?? 3.0;
  if (body.position[1] - r < floorY) {
    checkHit(floorY - (body.position[1] - r), [0, 1, 0], [body.position[0], floorY, body.position[2]], {
      label: 'FLOOR',
      kind: 'fallback'
    });
  }
  if (body.position[1] + r > ceilY) {
    checkHit((body.position[1] + r) - ceilY, [0, -1, 0], [body.position[0], ceilY, body.position[2]], {
      label: 'CEILING',
      kind: 'fallback'
    });
  }

  if (bestHit) {
    const { pen, normal, point, collider } = bestHit;
    body.position[0] += normal[0] * pen;
    body.position[1] += normal[1] * pen;
    body.position[2] += normal[2] * pen;

    const vn = vecDot(body.velocity, normal);
    if (vn < 0) {
      const impactSpeed = -vn;
      // Tangential component + normal bounce
      const vNorm = vecScale(normal, vn);
      const vTan = vecSub(body.velocity, vNorm);
      const bounce = impactSpeed > 0.45 ? restitution : 0.0;
      const nextV = vecAdd(vecScale(vTan, friction), vecScale(normal, -vn * bounce));
      body.velocity[0] = nextV[0];
      body.velocity[1] = nextV[1];
      body.velocity[2] = nextV[2];

      if (body.angVel) {
        body.angVel[0] *= 0.65;
        body.angVel[1] *= 0.65;
        body.angVel[2] *= 0.65;
      }

      if (impactSpeed > 0.65 && typeof onImpact === 'function') {
        onImpact({ body, collider, point, normal, speed: impactSpeed });
      }
    }

    // Put resting objects to sleep on upward-facing surfaces
    if (normal[1] > 0.7 && vecLen(body.velocity) < 0.14) {
      body.velocity = [0, 0, 0];
      body.angVel = [0, 0, 0];
      body.sleeping = true;
    }
  }
}

/**
 * Clamps a 3D point inside MRUK room walls & floor bounds with the given wall margin.
 */
export function clampToRoom(pos, roomEnv, margin = 0.25) {
  const out = [pos[0], pos[1], pos[2]];
  const floorY = roomEnv?.floorY ?? 0.0;
  const ceilingY = roomEnv?.ceilingY ?? 2.6;
  out[1] = Math.max(floorY + 0.05, Math.min(ceilingY - 0.15, out[1]));

  const bounds = roomEnv?.roomBounds;
  if (bounds?.min && bounds?.max) {
    if (bounds.max[0] - bounds.min[0] > margin * 2) {
      out[0] = Math.max(bounds.min[0] + margin, Math.min(bounds.max[0] - margin, out[0]));
    }
    if (bounds.max[2] - bounds.min[2] > margin * 2) {
      out[2] = Math.max(bounds.min[2] + margin, Math.min(bounds.max[2] - margin, out[2]));
    }
  }

  for (const w of getRoomWalls(roomEnv)) {
    const rel = vecSub(out, w.position);
    const local = rotateVecByQuat(rel, w.invRotation);
    const inW = local[0] >= w.min2D[0] - margin && local[0] <= w.max2D[0] + margin;
    if (inW && Math.abs(local[2]) < margin) {
      const sign = local[2] >= 0 ? 1 : -1;
      const worldN = vecNorm(rotateVecByQuat([0, 0, sign], w.rotation));
      const push = margin - Math.abs(local[2]);
      out[0] += worldN[0] * push;
      out[2] += worldN[2] * push;
    }
  }
  return out;
}
