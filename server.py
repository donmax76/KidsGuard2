import os
import signal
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


if __name__ == "__main__":
    os.chdir(os.path.dirname(os.path.abspath(__file__)) or ".")
    listen_port = int(os.environ.get("KIDSGUARD_PORT") or PORT or 3000)
    t = threading.Thread(target=_safe_mqtt_worker, daemon=True)
    t.start()
    httpd = ReusableThreadingTCPServer(("0.0.0.0", listen_port), CustomHandler)

    def _handle_shutdown(signum, frame):
        threading.Thread(target=httpd.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, _handle_shutdown)
    signal.signal(signal.SIGINT, _handle_shutdown)

    try:
        print(f"Serving at http://0.0.0.0:{listen_port}", flush=True)
        httpd.serve_forever()
    finally:
        httpd.server_close()

