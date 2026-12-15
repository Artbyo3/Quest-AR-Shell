import readline from 'node:readline';
import { QuestSdk } from '../sdk/quest-sdk.mjs';
import { runSelfTest } from './selftest.mjs';

const PRIMITIVE_TYPES = new Set(['box', 'sphere', 'cylinder', 'plane', 'quad']);

function printHelp() {
  console.log(`
Commands:
  status                    Show Quest connection, active app, and assets count
  selftest                  Run live Quest 3 self-test (spawn + anchor + haptics + telemetry)
  apps                      List apps under ../apps/ (and running status)
  running                   Show open apps, Quest slot budgets & sensor leases
  world                     Show WorldBus tagged objects, topics & shared state
  run <appName>             Start an app in the shared space alongside open apps
  reload [appName]          Hot-reload an open app (default: latest active)
  stop [appName]            Stop one open app (or all apps if omitted)
  assets                    List files in pc-controller/assets/
  spawn <file.glb|prim>     Spawn .glb from assets/ or primitive (box/sphere/cylinder/plane)
  panel <url>               Spawn spatial WebView panel in front of user
  video <file|url>          Spawn spatial video screen in front of user
  audio <file|url>          Play audio file or URL
  tts <text...>             Speak text on headset
  passthrough on|off        Toggle color passthrough
  room                      Load and summarize MRUK room walls/furniture
  anchor [label]            Create persistent spatial anchor in front of head
  haptic                    Trigger haptic pulse on both controllers
  mic start|stop            Start/stop headset microphone PCM stream
  camera                    List cameras and take a snapshot
  clear                     Clear spawned entities/panels/videos
  help                      Show this help
  exit                      Quit controller
`);
}

export function startRepl({ bridge, appHost, assetWatcher, dataDir }) {
  const sdk = new QuestSdk({ bridge, assetWatcher, dataDir, appName: 'cli' });
  const rl = readline.createInterface({
    input: process.stdin,
    output: process.stdout,
    prompt: 'quest> '
  });

  rl.on('line', async (line) => {
    const trimmed = line.trim();
    if (!trimmed) {
      rl.prompt();
      return;
    }

    const [cmd, ...args] = trimmed.split(/\s+/);
    const rest = args.join(' ');

    try {
      switch (cmd.toLowerCase()) {
        case 'help':
        case '?':
          printHelp();
          break;

        case 'status':
          console.log(JSON.stringify({
            questConnected: bridge.isQuestConnected(),
            activeApp: appHost.activeAppName,
            runningApps: appHost.listRunning().map((a) => a.name),
            resources: appHost.broker.getUsage(),
            assets: assetWatcher.list().length,
            latestTelemetryTs: bridge.latestTelemetry?.ts || null,
            model: bridge.questInfo?.model || null
          }, null, 2));
          break;

        case 'running':
          console.log(JSON.stringify({
            runningApps: appHost.listRunning(),
            resources: appHost.broker.getUsage()
          }, null, 2));
          break;

        case 'world':
          console.log(JSON.stringify(appHost.worldBus.getSnapshot(), null, 2));
          break;

        case 'selftest':
          await runSelfTest({ bridge, assetWatcher, dataDir });
          break;

        case 'apps': {
          const apps = await appHost.listApps();
          console.log(apps.length
            ? apps.map((a) => ` - ${a.name}${a.running ? ' [RUNNING]' : ''}${a.system ? ' (system)' : ''} — ${a.title}`).join('\n')
            : 'No apps found.');
          break;
        }

        case 'run':
          if (!args[0]) { console.log('Usage: run <appName>'); break; }
          await appHost.start(args[0], { exclusive: args.includes('--exclusive') });
          console.log(`Started app: ${args[0]}`);
          break;

        case 'reload':
          console.log(`Reloaded app: ${await appHost.reload(args[0] || null)}`);
          break;

        case 'stop':
          await appHost.stop(args[0] || null);
          console.log(args[0] ? `Stopped app: ${args[0]}` : 'Stopped all open apps.');
          break;

        case 'assets': {
          const list = assetWatcher.list();
          console.log(list.length ? list.map((a) => ` - [${a.kind}] ${a.path} (${a.size} B)`).join('\n') : 'assets/ is empty.');
          break;
        }

        case 'spawn': {
          const target = args[0] || 'box';
          const pose = await sdk.poseInFrontOfHead(1.5, -0.05);
          if (PRIMITIVE_TYPES.has(target.toLowerCase())) {
            const res = await sdk.entity.spawn({
              type: target.toLowerCase(),
              size: [0.3, 0.3, 0.3],
              radius: 0.18,
              height: 0.35,
              pose,
              grabbable: true,
              material: { color: '#38bdf8', roughness: 0.3 }
            });
            console.log('Spawned:', res);
          } else {
            const url = target.startsWith('http') ? target : sdk.assetUrl(target);
            const res = await sdk.entity.spawn({ type: 'glb', url, pose, grabbable: true });
            console.log('Spawned GLB:', res);
          }
          break;
        }

        case 'panel': {
          if (!rest) { console.log('Usage: panel <url>'); break; }
          const pose = await sdk.poseInFrontOfHead(1.5, 0.0);
          const res = await sdk.panel.create({ url: rest, width: 1.2, height: 0.75, pose, grabbable: true });
          console.log('Panel created:', res);
          break;
        }

        case 'video': {
          if (!rest) { console.log('Usage: video <assetFile|url>'); break; }
          const url = rest.startsWith('http') ? rest : sdk.assetUrl(rest);
          const pose = await sdk.poseInFrontOfHead(2.5, 0.1);
          const res = await sdk.video.create({ url, width: 2.4, height: 1.35, curved: true, pose, autoplay: true });
          console.log('Video created:', res);
          break;
        }

        case 'audio': {
          if (!rest) { console.log('Usage: audio <assetFile|url>'); break; }
          const url = rest.startsWith('http') ? rest : sdk.assetUrl(rest);
          console.log('Audio:', await sdk.audio.play({ url, spatial: false }));
          break;
        }

        case 'tts':
          if (!rest) { console.log('Usage: tts <text>'); break; }
          console.log('TTS:', await sdk.tts.speak(rest));
          break;

        case 'passthrough':
          console.log(await sdk.env.setPassthrough(args[0] !== 'off'));
          break;

        case 'room': {
          await sdk.room.load();
          const room = await sdk.room.query();
          console.log(JSON.stringify(room, null, 2));
          break;
        }

        case 'anchor': {
          const pose = await sdk.poseInFrontOfHead(1.4, 0.0);
          console.log(await sdk.anchor.create({ pose, label: rest || 'cli-anchor', persist: true }));
          break;
        }

        case 'haptic':
          console.log(await sdk.haptics.trigger({ hand: 'both', amplitude: 0.5, durationMs: 80 }));
          break;

        case 'mic':
          if (args[0] === 'stop') console.log(await sdk.mic.stop());
          else console.log(await sdk.mic.start({ sampleRate: 16000, chunkMs: 40 }));
          break;

        case 'camera': {
          const cams = await sdk.camera.list();
          console.log('Cameras:', cams);
          const snap = await sdk.camera.snapshot({});
          console.log('Snapshot:', snap?.width ? `${snap.width}x${snap.height} (${snap.bytes} B)` : snap);
          break;
        }

        case 'clear':
          console.log(await sdk.entity.clear({ keepAnchors: false }));
          break;

        case 'exit':
        case 'quit':
          process.emit('SIGINT');
          return;

        default:
          console.log(`Unknown command "${cmd}". Type "help" for commands.`);
      }
    } catch (err) {
      console.error(`[error] ${err.message}`);
    }

    rl.prompt();
  });

  rl.prompt();
  return rl;
}
