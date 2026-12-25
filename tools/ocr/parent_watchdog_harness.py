# -*- coding: utf-8 -*-
"""P5 父进程看门狗的真实进程测试桩（**仅测试**，不加载 Paddle）。

roles:
  child: 起 /health + 父看门狗（--parent-pid），父死 ≤1s os._exit(0)
  stub : 起父看门狗，并 spawn 一个 child（child 的 --parent-pid = 本 stub 的 PID），
         用于验证“stub 死 → 真实解释器也退”和“java 死 → 两代都退”。

"""
import argparse
import json
import os
import subprocess
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import serve_ocr as s


class H(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != "/health":
            self.send_response(404)
            self.end_headers()
            return
        body = json.dumps({
            "status": "ok", "process_up": True,
            "device": "cuda", "device_claimed": "cuda", "device_verified": "cuda",
            "cuda_available": True, "model_loaded": True, "load_error": None,
            "free_mib": 5000, "gpu_free_mib": 5000,
        }).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


def serve(port):
    ThreadingHTTPServer(("127.0.0.1", port), H).serve_forever()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("role", nargs="?", default="child", choices=["child", "stub"])
    ap.add_argument("--port", type=int, required=True)
    ap.add_argument("--parent-pid", type=int, default=0)
    ap.add_argument("--child-pid-file", default="")
    args, _unknown = ap.parse_known_args()

    if args.parent_pid > 0:
        s.start_parent_watchdog(args.parent_pid)

    if args.role == "child":
        print("READY child", flush=True)
        serve(args.port)
        return

    # stub: 先拉起 child（child 看 stub 的 PID），再自己等死
    child_cmd = [sys.executable, os.path.abspath(__file__), "child",
                 "--port", str(args.port), "--parent-pid", str(os.getpid())]
    if args.child_pid_file:
        child_cmd.extend(["--child-pid-file", args.child_pid_file])
    child = subprocess.Popen(child_cmd)
    if args.child_pid_file:
        with open(args.child_pid_file, "w", encoding="utf-8") as f:
            f.write(str(child.pid))
    print("READY stub", flush=True)
    while True:
        time.sleep(3600)


if __name__ == "__main__":
    main()