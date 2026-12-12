import { spawn } from 'node:child_process';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const APP_PORT = Number(process.env.KIDSGUARD_PORT || 3000);
const SERVER_PY = path.join(__dirname, 'server.py');

let child = null;
let shuttingDown = false;
let fallbackServer = null;

function startFallbackStaticServer() {
  if (fallbackServer) return;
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
  };

  fallbackServer = http.createServer((req, res) => {
    const reqUrl = new URL(req.url || '/', `http://127.0.0.1:${APP_PORT}`);
    let pathname = decodeURIComponent(reqUrl.pathname);
    if (pathname === '/') pathname = '/index.html';

    const resolved = path.resolve(__dirname, '.' + pathname);
    if (!resolved.startsWith(__dirname) || !fs.existsSync(resolved) || fs.statSync(resolved).isDirectory()) {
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
    fs.createReadStream(resolved).pipe(res);
  });

  fallbackServer.listen(APP_PORT, '0.0.0.0', () => {
    console.log(`[server.mjs] Fallback static server listening at http://0.0.0.0:${APP_PORT}`);
  });
}

function startPythonServer() {
  if (shuttingDown) return;

  const env = {
    ...process.env,
    KIDSGUARD_PORT: String(APP_PORT),
    PYTHONUNBUFFERED: '1',
  };

  child = spawn('python3', [SERVER_PY], {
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
    child = null;
    if (shuttingDown) {
      process.exit(0);
    }
    console.warn(`[server.mjs] server.py exited (code=${code}, signal=${signal}); restarting in 1.5s...`);
    setTimeout(startPythonServer, 1500);
  });
}

function shutdown(signal) {
  if (shuttingDown) return;
  shuttingDown = true;
  if (fallbackServer) {
    fallbackServer.close(() => process.exit(0));
  }
  if (child && !child.killed) {
    child.kill(signal);
    setTimeout(() => {
      if (child && !child.killed) child.kill('SIGKILL');
      process.exit(0);
    }, 1500).unref();
  } else if (!fallbackServer) {
    process.exit(0);
  }
}

process.on('SIGINT', () => shutdown('SIGINT'));
process.on('SIGTERM', () => shutdown('SIGTERM'));
process.on('SIGHUP', () => shutdown('SIGTERM'));

startPythonServer();
