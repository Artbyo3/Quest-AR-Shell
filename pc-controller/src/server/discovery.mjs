import dgram from 'node:dgram';
import os from 'node:os';

/**
 * Returns non-internal IPv4 addresses sorted with private LAN subnets first.
 */
export function getLocalIpv4Addresses() {
  const ifaces = os.networkInterfaces();
  const list = [];
  for (const entries of Object.values(ifaces)) {
    if (!entries) continue;
    for (const info of entries) {
      if (info.family === 'IPv4' && !info.internal && info.address) {
        list.push(info.address);
      }
    }
  }
  const rank = (ip) => {
    if (ip.startsWith('192.168.')) return 0;
    if (ip.startsWith('10.')) return 1;
    if (/^172\.(1[6-9]|2\d|3[01])\./.test(ip)) return 2;
    return 3;
  };
  return list.sort((a, b) => rank(a) - rank(b));
}

/**
 * UDP LAN beacon broadcaster & probe responder (default port 8766) so Quest 3
 * can auto-discover and pair with this PC over Wi-Fi without adb reverse.
 */
export class LanDiscoveryBroadcaster {
  constructor({ port = 8765, discoveryPort = 8766, name = os.hostname(), version = '1.1.0' } = {}) {
    this.port = port;
    this.discoveryPort = discoveryPort;
    this.name = name;
    this.version = version;
    this.socket = null;
    this.timer = null;
  }

  buildBeaconPayload() {
    return Buffer.from(JSON.stringify({
      service: 'quest-spatial-bridge',
      name: this.name,
      port: this.port,
      ips: getLocalIpv4Addresses(),
      version: this.version,
      ts: Date.now()
    }));
  }

  async start() {
    if (this.socket) return;
    const sock = dgram.createSocket({ type: 'udp4', reuseAddr: true });

    sock.on('error', (err) => {
      console.warn(`[Discovery] UDP socket error on port ${this.discoveryPort}: ${err.message}`);
    });

    sock.on('message', (msg, rinfo) => {
      const text = msg.toString('utf8');
      if (text.includes('discover')) {
        const payload = this.buildBeaconPayload();
        sock.send(payload, 0, payload.length, rinfo.port, rinfo.address, () => {});
      }
    });

    try {
      await new Promise((resolve, reject) => {
        sock.once('error', reject);
        sock.bind(this.discoveryPort, '0.0.0.0', () => {
          sock.removeListener('error', reject);
          resolve();
        });
      });
      sock.setBroadcast(true);
      this.socket = sock;
      this.broadcastNow();
      this.timer = setInterval(() => this.broadcastNow(), 2000);
    } catch (err) {
      console.warn(`[Discovery] Could not bind UDP port ${this.discoveryPort} (${err.message}); LAN broadcast disabled.`);
      try { sock.close(); } catch {}
    }
  }

  broadcastNow() {
    if (!this.socket) return;
    const payload = this.buildBeaconPayload();
    this.socket.send(payload, 0, payload.length, this.discoveryPort, '255.255.255.255', () => {});
  }

  async stop() {
    if (this.timer) {
      clearInterval(this.timer);
      this.timer = null;
    }
    if (this.socket) {
      const s = this.socket;
      this.socket = null;
      await new Promise((resolve) => {
        try { s.close(() => resolve()); } catch { resolve(); }
      });
    }
  }
}
