import fsp from 'node:fs/promises';
import path from 'node:path';

function readArgValue(argv, prefix) {
  const hit = Array.isArray(argv) ? argv.find((a) => typeof a === 'string' && a.startsWith(prefix)) : null;
  return hit ? hit.slice(prefix.length).trim() : '';
}

/**
 * Resolves built-in product paths vs. user-editable workspace paths.
 * Enables read-only Program Files installs paired with user-editable apps in Documents/Quest-AR-Shell,
 * while remaining 100% portable when running directly from a source repo.
 */
export function resolveWorkspacePaths({
  repoRoot,
  pcRoot,
  env = process.env,
  argv = process.argv,
  workspaceDir: optWorkspaceDir = '',
  userAppsDir: optUserAppsDir = '',
  dataDir: optDataDir = '',
  assetsDir: optAssetsDir = ''
}) {
  const resolvedRepo = path.resolve(repoRoot);
  const resolvedPc = path.resolve(pcRoot);
  const builtinAppsDir = path.join(resolvedRepo, 'apps');

  const rawWorkspace = optWorkspaceDir || readArgValue(argv, '--workspace=') || (env.QUEST_WORKSPACE_DIR || '').trim();
  const workspaceDir = rawWorkspace ? path.resolve(rawWorkspace) : null;

  const rawUserApps = optUserAppsDir || readArgValue(argv, '--user-apps-dir=') || (env.QUEST_USER_APPS_DIR || '').trim();
  let userAppsDir = rawUserApps
    ? path.resolve(rawUserApps)
    : (workspaceDir ? path.join(workspaceDir, 'apps') : null);

  if (userAppsDir && path.resolve(userAppsDir) === path.resolve(builtinAppsDir)) {
    userAppsDir = null;
  }

  const rawData = optDataDir || (env.QUEST_DATA_DIR || '').trim();
  const dataDir = rawData ? path.resolve(rawData) : path.join(resolvedPc, 'data');

  const rawAssets = optAssetsDir || (env.QUEST_ASSETS_DIR || '').trim();
  const assetsDir = rawAssets ? path.resolve(rawAssets) : path.join(resolvedPc, 'assets');

  const mode = userAppsDir ? 'split' : 'portable';

  return {
    mode,
    workspaceDir,
    builtinAppsDir,
    userAppsDir,
    dataDir,
    assetsDir,
    contractSource: path.join(resolvedRepo, 'APP_CONTRACT.md')
  };
}

/**
 * Populates a split user workspace with `apps/`, `APP_CONTRACT.md`, and `_template/`
 * so any external AI agent immediately has the contract and starter capsule.
 */
export async function ensureUserWorkspace(paths) {
  await fsp.mkdir(paths.dataDir, { recursive: true });
  await fsp.mkdir(paths.assetsDir, { recursive: true });

  if (paths.mode !== 'split' || !paths.userAppsDir) {
    return paths;
  }

  await fsp.mkdir(paths.userAppsDir, { recursive: true });

  if (paths.workspaceDir) {
    await fsp.mkdir(paths.workspaceDir, { recursive: true });
    try {
      await fsp.access(paths.contractSource);
      await fsp.copyFile(paths.contractSource, path.join(paths.workspaceDir, 'APP_CONTRACT.md'));
    } catch {
      // ignore if contract source is unavailable
    }

    const agentBootstrap = `# Quest-AR-Shell User Apps Workspace

This folder holds self-contained Mixed Reality apps loaded dynamically by **Quest-AR-Shell**.

1. Read \`APP_CONTRACT.md\` in this folder before creating or editing any app (it contains the complete \`sdk.*\` API reference, \`sdk.world\` cross-app physics/event rules, and capsule constraints).
2. Inspect \`apps/_template/\` as your minimal working starter.
3. Put everything for your app inside \`apps/<app-name>/\` (\`manifest.json\`, \`app.mjs\`, \`panel.html\`, \`assets/\`, \`data/\`). Never import from or write into another app's folder.
4. Test or hot-reload immediately against the running PC controller:
   - \`POST http://127.0.0.1:8765/api/apps/<app-name>/start\`
   - \`POST http://127.0.0.1:8765/api/apps/<app-name>/reload\`
   - \`GET http://127.0.0.1:8765/api/world/status\`
`;
    await fsp.writeFile(path.join(paths.workspaceDir, 'AGENTS.md'), agentBootstrap, 'utf8');
    await fsp.writeFile(path.join(paths.workspaceDir, 'CLAUDE.md'), agentBootstrap, 'utf8');
  }

  const srcTemplate = path.join(paths.builtinAppsDir, '_template');
  const dstTemplate = path.join(paths.userAppsDir, '_template');
  try {
    await fsp.access(dstTemplate);
  } catch {
    try {
      await fsp.access(srcTemplate);
      await fsp.cp(srcTemplate, dstTemplate, { recursive: true });
    } catch {
      // ignore if builtin template is absent
    }
  }

  return paths;
}
