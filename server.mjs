import { spawn } from 'node:child_process';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
function parseCliPort(argv) {
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if ((arg === '--port' || arg === '-p') && argv[i + 1]) {
      const parsed = Number(argv[i + 1]);
      if (Number.isInteger(parsed) && parsed > 0 && parsed < 65536) return parsed;
    }
    if (arg.startsWith('--port=')) {
      const parsed = Number(arg.slice('--port='.length));
      if (Number.isInteger(parsed) && parsed > 0 && parsed < 65536) return parsed;
    }
  }
  return null;
}

const APP_PORT =
  parseCliPort(process.argv.slice(2)) ||
  Number(process.env.PORT || process.env.KIDSGUARD_PORT || 3000);
const SERVER_PY = path.join(__dirname, 'server.py');

let child = null;
let shuttingDown = false;
let fallbackServer = null;
let lastLaunchAt = 0;
let quickExitCount = 0;
let restartTimer = null;

function startFallbackStaticServer() {
  if (fallbackServer || shuttingDown) return;
  const mimeTypes = {
    '.html': 'text/html; charset=utf-8',
    '.js': 'application/javascript; charset=utf-8',
    '.json': 'application/json; charset=utf-8',
    '.css': 'text/css; charset=utf-8',
    '.jpg': 'image/jpeg',
    '.jpeg': 'image/jpeg',
    '.png': 'image/png',
    '.svg': 'image/svg+xml',
    '.py': 'text/x-python; charset=utf-8',
    '.apk': 'application/vnd.android.package-archive',
    '.zip': 'application/zip',
  };

  const publicDir = path.resolve(__dirname, 'public');
  const bindHost = process.env.HOST || '127.0.0.1';

  fallbackServer = http.createServer((req, res) => {
    const reqUrl = new URL(req.url || '/', `http://127.0.0.1:${APP_PORT}`);
    let pathname;
    try {
      pathname = decodeURIComponent(reqUrl.pathname);
    } catch (_) {
      res.writeHead(400, { 'Content-Type': 'text/plain; charset=utf-8' });
      res.end('Bad Request');
      return;
    }

    if (pathname === '/api/live') {
      const body = JSON.stringify({
        brokerConnected: false,
        activeBroker: '',
        packetsReceived: 0,
        lastPacketTs: 0,
        children: [],
        rules: [],
        chats: [],
        alerts: [],
      });
      res.writeHead(200, {
        'Content-Type': 'application/json; charset=utf-8',
        'Access-Control-Allow-Origin': '*',
        'Cache-Control': 'no-cache, no-store, must-revalidate',
      });
      res.end(req.method === 'HEAD' ? undefined : body);
      return;
    }

    if (pathname === '/api/sync') {
      const syncFile = path.join(__dirname, 'sync_data.json');
      const body = fs.existsSync(syncFile) ? fs.readFileSync(syncFile) : Buffer.from('{}');
      res.writeHead(200, {
        'Content-Type': 'application/json; charset=utf-8',
        'Access-Control-Allow-Origin': '*',
        'Cache-Control': 'no-cache, no-store, must-revalidate',
      });
      res.end(req.method === 'HEAD' ? undefined : body);
      return;
    }

    if (pathname === '/') pathname = '/index.html';

    // Serve strictly from public/ so repository secrets (.git, debug.keystore, .env*) are never exposed
    const safeRel = pathname.replace(/^\/+/, '');
    const resolved = path.resolve(publicDir, safeRel);
    const inPublic = resolved === publicDir || resolved.startsWith(publicDir + path.sep);
    if (!inPublic || path.basename(resolved).startsWith('.') || !fs.existsSync(resolved) || fs.statSync(resolved).isDirectory()) {
      res.writeHead(404, {
        'Content-Type': 'text/plain; charset=utf-8',
        'Access-Control-Allow-Origin': '*',
      });
      res.end('Not Found');
      return;
    }

    const ext = path.extname(resolved).toLowerCase();
    res.writeHead(200, {
      'Content-Type': mimeTypes[ext] || 'application/octet-stream',
      'Access-Control-Allow-Origin': '*',
      'Cache-Control': 'no-cache, no-store, must-revalidate',
    });
    if (req.method === 'HEAD') {
      res.end();
      return;
    }
    fs.createReadStream(resolved).pipe(res);
  });

  fallbackServer.on('error', (err) => {
    console.error(`[server.mjs] Fallback server error: ${err.message}`);
    if (err && err.code === 'EADDRINUSE' && !shuttingDown) {
      setTimeout(() => {
        if (!shuttingDown && fallbackServer && !fallbackServer.listening) {
          try {
            fallbackServer.listen(APP_PORT, bindHost);
          } catch (_) {}
        }
      }, 1000).unref();
    }
  });

  fallbackServer.listen(APP_PORT, bindHost, () => {
    console.log(`[server.mjs] Fallback static server listening at http://${bindHost}:${APP_PORT}`);
  });
}

function startPythonServer() {
  if (shuttingDown || fallbackServer) return;

  const env = {
    ...process.env,
    KIDSGUARD_PORT: String(APP_PORT),
    PYTHONUNBUFFERED: '1',
  };

  lastLaunchAt = Date.now();
  child = spawn('python3', [SERVER_PY, '--port', String(APP_PORT)], {
    cwd: __dirname,
    env,
    stdio: 'inherit',
  });

  child.on('error', (err) => {
    console.error(`[server.mjs] Failed to launch python3 server.py: ${err.message}`);
    child = null;
    if (!shuttingDown) {
      startFallbackStaticServer();
    }
  });

  child.on('exit', (code, signal) => {
    const livedMs = Date.now() - lastLaunchAt;
    child = null;
    if (shuttingDown) {
      process.exit(0);
    }
    if (livedMs < 5000) {
      quickExitCount += 1;
    } else {
      quickExitCount = 0;
    }
    if (quickExitCount >= 2) {
      console.warn(`[server.mjs] server.py exited ${quickExitCount} times quickly (code=${code}, signal=${signal}); starting fallback HTTP server on port ${APP_PORT}.`);
      startFallbackStaticServer();
      return;
    }
    console.warn(`[server.mjs] server.py exited (code=${code}, signal=${signal}); restarting in 1s...`);
    restartTimer = setTimeout(startPythonServer, 1000);
  });
}

function shutdown(signal) {
  if (shuttingDown) return;
  shuttingDown = true;
  if (restartTimer) {
    clearTimeout(restartTimer);
    restartTimer = null;
  }
  if (fallbackServer) {
    fallbackServer.close(() => process.exit(0));
  }
  if (child && !child.killed) {
    child.kill(signal);
    setTimeout(() => {
      if (child && !child.killed) child.kill('SIGKILL');
      process.exit(0);
    }, 1000).unref();
  } else if (!fallbackServer) {
    process.exit(0);
  }
}

process.on('SIGINT', () => shutdown('SIGINT'));
process.on('SIGTERM', () => shutdown('SIGTERM'));
process.on('SIGHUP', () => shutdown('SIGTERM'));
process.on('exit', () => {
  if (child && !child.killed) {
    try {
      child.kill('SIGKILL');
    } catch (_) {}
  }
});

startPythonServer();
