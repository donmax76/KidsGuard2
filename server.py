import os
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
    t = threading.Thread(target=_safe_mqtt_worker, daemon=True)
    t.start()
    with ReusableThreadingTCPServer(("0.0.0.0", PORT), CustomHandler) as httpd:
        print(f"Serving at http://0.0.0.0:{PORT}", flush=True)
        httpd.serve_forever()
