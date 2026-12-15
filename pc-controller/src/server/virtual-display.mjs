import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
export const SETUP_SCRIPT_PATH = path.resolve(__dirname, '../../scripts/install-virtual-monitors.ps1');

const VDD_XML_CANDIDATES = [
  'C:\\VirtualDisplayDriver\\vdd_settings.xml',
  'C:\\Program Files\\VirtualDisplayDriver\\vdd_settings.xml',
  path.join(process.env.ProgramData || 'C:\\ProgramData', 'VirtualDisplayDriver', 'vdd_settings.xml')
];

const IDD_TXT_CANDIDATES = [
  'C:\\IddSampleDriver\\option.txt'
];

/**
 * Inspects whether a user-configurable Windows virtual display driver is present
 * (beyond single physical displays) and returns its current virtual monitor count.
 */
export function getVirtualDisplayStatus() {
  for (const xmlPath of VDD_XML_CANDIDATES) {
    if (fs.existsSync(xmlPath)) {
      let count = null;
      try {
        const xml = fs.readFileSync(xmlPath, 'utf8');
        const m = xml.match(/<count>\s*(\d+)\s*<\/count>/i);
        if (m) count = Number(m[1]);
      } catch {}
      return {
        installed: true,
        driverType: 'VirtualDisplayDriver',
        configPath: xmlPath,
        configuredCount: count,
        setupScript: SETUP_SCRIPT_PATH
      };
    }
  }

  for (const txtPath of IDD_TXT_CANDIDATES) {
    if (fs.existsSync(txtPath)) {
      let count = null;
      try {
        const txt = fs.readFileSync(txtPath, 'utf8').trim();
        const firstLine = txt.split(/\r?\n/)[0]?.trim();
        if (firstLine && /^\d+$/.test(firstLine)) count = Number(firstLine);
      } catch {}
      return {
        installed: true,
        driverType: 'IddSampleDriver',
        configPath: txtPath,
        configuredCount: count,
        setupScript: SETUP_SCRIPT_PATH
      };
    }
  }

  return {
    installed: false,
    driverType: null,
    configPath: null,
    configuredCount: 0,
    setupScript: SETUP_SCRIPT_PATH
  };
}

/**
 * Attempts to update the configured virtual display count without re-installing.
 */
export function setVirtualDisplayCount(count) {
  const n = Math.max(0, Math.min(4, Math.round(Number(count) || 1)));
  const status = getVirtualDisplayStatus();
  if (!status.installed || !status.configPath) {
    return {
      ok: false,
      requiresSetup: true,
      error: 'Virtual Display Driver is not installed yet. Run the 1-click PC installer script as Administrator.',
      ...status
    };
  }

  try {
    if (status.driverType === 'VirtualDisplayDriver') {
      const xml = fs.readFileSync(status.configPath, 'utf8');
      const next = /<count>\s*\d+\s*<\/count>/i.test(xml)
        ? xml.replace(/<count>\s*\d+\s*<\/count>/i, `<count>${n}</count>`)
        : xml.replace(/<\/monitors>/i, `  <count>${n}</count>\n</monitors>`);
      fs.writeFileSync(status.configPath, next, 'utf8');
      return { ok: true, requiresSetup: false, ...getVirtualDisplayStatus() };
    }
    if (status.driverType === 'IddSampleDriver') {
      const lines = fs.readFileSync(status.configPath, 'utf8').split(/\r?\n/);
      lines[0] = String(n);
      fs.writeFileSync(status.configPath, lines.join('\n'), 'utf8');
      return { ok: true, requiresSetup: false, ...getVirtualDisplayStatus() };
    }
  } catch (err) {
    return {
      ok: false,
      requiresSetup: true,
      error: `Unable to update ${status.configPath} (${err.code || err.message}). Run the setup script as Administrator.`,
      ...status
    };
  }
  return { ok: false, requiresSetup: true, ...status };
}
