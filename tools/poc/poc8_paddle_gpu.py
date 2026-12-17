#!/usr/bin/env python
"""
POC-8: PaddleOCR GPU (paddlepaddle-gpu 3.3.1, CUDA 12.6) on the same 5 synthetic scan samples
of POC-3, with optional coexistence of the Ollama qwen3-embedding:0.6b model on a 6GB GPU.

Run (GPU venv lives on D:, CPU baseline venv %TEMP%/p1poc/paddle-venv is untouched):

  D:/tmp/p1poc_gpu_venv/Scripts/python.exe tools/poc/poc8_paddle_gpu.py
  # single phase:
  D:/tmp/p1poc_gpu_venv/Scripts/python.exe tools/poc/poc8_paddle_gpu.py --mode alone
  D:/tmp/p1poc_gpu_venv/Scripts/python.exe tools/poc/poc8_paddle_gpu.py --mode coexist
  # Windows note: set PYTHONIOENCODING=utf-8; --mode all spawns child processes with UTF-8 pipes.

- Samples/ground truth: %TEMP%/p1poc/ocr_samples (5 synthetic PNGs + ground_truth.json).
- Accuracy algorithm is the same as tools/poc/poc3_paddle.py (renamed poc3_ocr_paddle.py):
  whitespace-stripped difflib.SequenceMatcher ratio; table page uses headers+rows flattened.
- GPU memory is polled via `nvidia-smi --query-gpu=memory.used,memory.free,memory.total`
  every 100 ms during init / each predict; peak is the max observed in that phase.
- --mode coexist first loads qwen3-embedding:0.6b via Ollama POST /api/embed (keep_alive=15m),
  then initialises PaddleOCR on GPU and runs the 5 pages; embedding is unloaded (keep_alive=0)
  at the end.
- Writes %TEMP%/p1poc/ocr_samples/paddle_gpu_outputs.json (and prints the JSON).
"""
import argparse
import difflib
import json
import os
import subprocess
import sys
import threading
import time
import urllib.request

SAMPLES = r"C:\Users\AslanLin\AppData\Local\Temp\p1poc\ocr_samples"
OUT_JSON = os.path.join(SAMPLES, "paddle_gpu_outputs.json")
ALONE_JSON = os.path.join(SAMPLES, "paddle_gpu_alone.json")
COEXIST_JSON = os.path.join(SAMPLES, "paddle_gpu_coexist.json")
OLLAMA = "http://127.0.0.1:11434"
EMBED_MODEL = "qwen3-embedding:0.6b"


def gpu_mem():
    try:
        out = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=memory.used,memory.free,memory.total",
             "--format=csv,noheader,nounits"],
            text=True, timeout=10,
        ).strip()
        used, free, total = [int(x) for x in out.split(",")[:3]]
        return {"used_mib": used, "free_mib": free, "total_mib": total}
    except Exception as e:
        return {"error": f"{type(e).__name__}: {e}"}


class MemPoller(threading.Thread):
    """Background nvidia-smi poller; records (phase, used_mib) samples."""

    def __init__(self, interval=0.1):
        super().__init__(daemon=True)
        self.interval = interval
        self.stop_evt = threading.Event()
        self.phase = "idle"
        self.samples = []

    def run(self):
        while not self.stop_evt.is_set():
            m = gpu_mem()
            if "used_mib" in m:
                self.samples.append((self.phase, m["used_mib"]))
            time.sleep(self.interval)

    def peak(self, phase):
        vals = [u for p, u in self.samples if p == phase]
        return max(vals) if vals else None

    def min_used(self, phase):
        vals = [u for p, u in self.samples if p == phase]
        return min(vals) if vals else None


def ollama_post_embed(text, keep_alive):
    body = json.dumps({"model": EMBED_MODEL, "input": [text], "keep_alive": keep_alive}).encode()
    req = urllib.request.Request(
        OLLAMA + "/api/embed", data=body,
        headers={"Content-Type": "application/json"}, method="POST",
    )
    with urllib.request.urlopen(req, timeout=180) as r:
        return json.loads(r.read())


def ollama_ps():
    try:
        with urllib.request.urlopen(OLLAMA + "/api/ps", timeout=15) as r:
            d = json.loads(r.read())
        return [
            {"name": m.get("name") or m.get("model"), "size": m.get("size"),
             "size_vram": m.get("size_vram")}
            for m in d.get("models", [])
        ]
    except Exception as e:
        return {"error": f"{type(e).__name__}: {e}"}


def norm(s):
    return "".join(ch for ch in s if not ch.isspace())


def char_accuracy(pred, truth):
    a, b = norm(pred), norm(truth)
    sm = difflib.SequenceMatcher(None, a, b)
    return round(sm.ratio(), 4), len(a), len(b)


def run_phase(mode):
    import psutil
    import paddle
    from paddleocr import PaddleOCR

    gt = json.load(open(os.path.join(SAMPLES, "ground_truth.json"), encoding="utf-8"))
    result = {
        "mode": mode,
        "paddle_version": paddle.__version__,
        "cuda_compiled": bool(paddle.device.is_compiled_with_cuda()),
        "cuda_version": paddle.version.cuda(),
        "device_count": int(paddle.device.cuda.device_count()),
        "gpu_start": gpu_mem(),
        "ollama_ps_start": ollama_ps(),
    }
    if mode == "coexist":
        before = gpu_mem()
        embed = ollama_post_embed("POC-8 coexist probe", "15m")
        after = gpu_mem()
        result["embed_load"] = {
            "model": EMBED_MODEL,
            "dim": len(embed.get("embeddings", [[]])[0]),
            "gpu_before": before,
            "gpu_after_load": after,
            "ollama_ps_after_load": ollama_ps(),
        }

    poller = MemPoller(interval=0.1)
    poller.start()
    proc = psutil.Process()
    rss_before = round(proc.memory_info().rss / 1e6, 1)

    poller.phase = "init"
    time.sleep(0.15)
    t0 = time.perf_counter()
    try:
        if result["cuda_compiled"]:
            paddle.set_device("gpu:0")
        ocr = PaddleOCR(
            use_doc_orientation_classify=False,
            use_doc_unwarping=False,
            use_textline_orientation=False,
            lang="ch",
            device="gpu:0",
        )
    except Exception as e:
        poller.stop_evt.set()
        result["init_error"] = f"{type(e).__name__}: {str(e)[:800]}"
        result["gpu_end"] = gpu_mem()
        return result
    init_s = round(time.perf_counter() - t0, 2)
    rss_after_init = round(proc.memory_info().rss / 1e6, 1)
    time.sleep(0.2)
    result["init_s"] = init_s
    result["rss_before_mb"] = rss_before
    result["rss_after_init_mb"] = rss_after_init
    result["init_peak_used_mib"] = poller.peak("init")
    result["gpu_after_init"] = gpu_mem()
    result["pages"] = {}

    for name, meta in gt.items():
        phase = f"page:{name}"
        poller.phase = phase
        time.sleep(0.15)
        path = os.path.join(SAMPLES, name)
        try:
            t0 = time.perf_counter()
            res = ocr.predict(path)
            secs = round(time.perf_counter() - t0, 2)
        except Exception as e:
            result["pages"][name] = {"error": f"{type(e).__name__}: {str(e)[:800]}",
                                     "peak_used_mib": poller.peak(phase)}
            continue
        rss = round(proc.memory_info().rss / 1e6, 1)
        r = res[0]
        texts = list(r["rec_texts"]) if "rec_texts" in r else []
        text = "\n".join(texts)
        if meta["type"] == "text":
            acc, plen, glen = char_accuracy(text, meta["text"])
            result["pages"][name] = {
                "seconds": secs, "char_accuracy": acc,
                "pred_chars": plen, "gt_chars": glen, "rss_mb": rss,
                "peak_used_mib": poller.peak(phase), "output": text[:1200],
            }
        else:
            flat = " ".join(meta["headers"] + [c for row in meta["rows"] for c in row])
            acc, plen, glen = char_accuracy(text, flat)
            result["pages"][name] = {
                "seconds": secs, "table_token_accuracy": acc,
                "markdown_table": "|" in text, "rss_mb": rss,
                "peak_used_mib": poller.peak(phase), "output": text[:1200],
            }

    # warm second run on page1 (same as POC-3 CPU script)
    phase = "warm:page1"
    poller.phase = phase
    time.sleep(0.15)
    t0 = time.perf_counter()
    try:
        ocr.predict(os.path.join(SAMPLES, "page1_cn.png"))
        result["page1_warm_seconds"] = round(time.perf_counter() - t0, 2)
    except Exception as e:
        result["page1_warm_error"] = f"{type(e).__name__}: {str(e)[:800]}"
    result["page1_warm_peak_used_mib"] = poller.peak(phase)
    result["rss_end_mb"] = round(proc.memory_info().rss / 1e6, 1)

    poller.stop_evt.set()
    poller.join(timeout=2)
    result["gpu_peak_used_mib"] = max((u for _, u in poller.samples), default=None)
    result["gpu_end"] = gpu_mem()

    if mode == "coexist":
        try:
            ollama_post_embed("unload", 0)
        except Exception as e:
            result["embed_unload_error"] = f"{type(e).__name__}: {str(e)[:300]}"
        time.sleep(1.0)
        result["ollama_ps_after_unload"] = ollama_ps()
        result["gpu_after_unload"] = gpu_mem()
    return result


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", choices=["all", "alone", "coexist"], default="all")
    args = ap.parse_args()

    if args.mode == "all":
        merged = {}
        for mode, out_path in (("alone", ALONE_JSON), ("coexist", COEXIST_JSON)):
            env = os.environ.copy()
            env["PYTHONIOENCODING"] = "utf-8"
            r = subprocess.run([sys.executable, __file__, "--mode", mode],
                               capture_output=True, text=True, encoding="utf-8",
                               errors="replace", timeout=900, env=env)
            if r.returncode != 0:
                print(r.stderr[-2000:], file=sys.stderr)
                raise SystemExit(f"{mode} phase failed rc={r.returncode}")
            d = json.loads(r.stdout)
            with open(out_path, "w", encoding="utf-8") as f:
                json.dump(d, f, ensure_ascii=False, indent=2)
            merged[mode] = d
        with open(OUT_JSON, "w", encoding="utf-8") as f:
            json.dump(merged, f, ensure_ascii=False, indent=2)
        print(json.dumps(merged, ensure_ascii=False, indent=2))
        return

    d = run_phase(args.mode)
    print(json.dumps(d, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
