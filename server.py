import errno
import os
import signal
import sys
import threading
import time
from sync_server import ReusableThreadingTCPServer, CustomHandler, PORT, mqtt_bridge_worker


def _safe_mqtt_worker():
    while True:
        try:
            mqtt_bridge_worker()
        except Exception as exc:
            print(f"[server] mqtt_bridge_worker restarted after error: {exc}", flush=True)
            time.sleep(3)


def _resolve_port():
    argv = sys.argv[1:]
    for i, arg in enumerate(argv):
        if arg in ("--port", "-p") and i + 1 < len(argv):
            try:
                return int(argv[i + 1])
            except ValueError:
                pass
        if arg.startswith("--port="):
            try:
                return int(arg.split("=", 1)[1])
            except ValueError:
                pass
    return int(os.environ.get("KIDSGUARD_PORT") or PORT or 3000)


def _bind_server(listen_port):
    bind_host = os.environ.get("HOST") or "127.0.0.1"
    last_err = None
    for attempt in range(10):
        try:
            return ReusableThreadingTCPServer((bind_host, listen_port), CustomHandler)
        except OSError as exc:
            last_err = exc
            if exc.errno == errno.EADDRINUSE and attempt < 9:
                time.sleep(0.25)
                continue
            raise
    raise last_err


if __name__ == "__main__":
    os.chdir(os.path.dirname(os.path.abspath(__file__)) or ".")
    listen_port = _resolve_port()
    bind_host = os.environ.get("HOST") or "127.0.0.1"
    httpd = _bind_server(listen_port)

    t = threading.Thread(target=_safe_mqtt_worker, daemon=True)
    t.start()

    def _handle_shutdown(signum, frame):
        threading.Thread(target=httpd.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, _handle_shutdown)
    signal.signal(signal.SIGINT, _handle_shutdown)

    try:
        print(f"Serving at http://{bind_host}:{listen_port}", flush=True)
        httpd.serve_forever(poll_interval=0.1)
    finally:
        httpd.server_close()

