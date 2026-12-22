#!/usr/bin/env python
"""
G2 rerank sidecar: bge-reranker-base on CPU, HTTP POST /rerank (port 8010).

Why base (not v2-m3): POC-2 measured top20 P95 718.6ms (base, 278M) vs 2182.6ms
(v2-m3, 567.8M, RSS 3GB). GPU is not an option: qwen3:8b occupies ~4.9GB of 6GB.

Dependencies (install once in a dedicated venv; CPU torch):
  python -m pip install --index-url https://download.pytorch.org/whl/cpu torch
  python -m pip install transformers modelscope sentencepiece

Model download (HuggingFace is blocked on this network; use ModelScope):
  python -c "from modelscope import snapshot_download; snapshot_download('BAAI/bge-reranker-base', cache_dir=r'D:\Models')"
  # 只保留 snapshots/master/model.safetensors + tokenizer 相关文件即可（.bin / onnx 是重复副本，可删）

Run (12 threads like POC-2; set env RERANK_MODEL_DIR if cache path differs):
  set OMP_NUM_THREADS=12
  python tools/rerank/serve_rerank.py --port 8010 --model-dir "D:\Models\bge-reranker-base"

API:
  GET  /health  -> {"status":"ok","model":"bge-reranker-base","threads":12}
  POST /rerank  {"query": "...", "documents": ["...", "..."]}
       -> {"scores": [float, ...]}   # same order as input, higher = more relevant

This file is an ops script only; it is NOT part of the Maven build / Spring Boot process.
"""
import argparse
import glob
import json
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import torch
from transformers import AutoModelForSequenceClassification, AutoTokenizer

# 模型不再放在 %TEMP%（会被 Windows 存储感知清掉），改到 D:\Models；用 --model-dir 或 RERANK_MODEL_DIR 覆盖
DEFAULT_MODEL_DIR = os.environ.get("RERANK_MODEL_DIR", r"D:\Models\bge-reranker-base")
MAX_DOCS = 64
MAX_CHARS = 1024  # per-document truncation (Chinese chars); POC-2 used max_length=512 tokens

_lock = threading.Lock()
_tok = None
_model = None
_threads = 12
# 实验参数（S35）：默认 cpu/fp32，与现网行为一致
_device = "cpu"
_dtype = "fp32"


def load(model_dir: str, threads: int, device: str = "cpu", dtype: str = "fp32"):
    global _tok, _model, _threads, _device, _dtype
    torch.set_num_threads(threads)
    _threads = threads
    _device = device
    _dtype = dtype
    path = model_dir
    if not os.path.isdir(path):
        path = glob.glob(model_dir + r"\*")[0]
    torch_dtype = torch.float16 if dtype == "fp16" else torch.float32
    _tok = AutoTokenizer.from_pretrained(path)
    try:
        # transformers >= 5 使用 dtype=；4.x 使用 torch_dtype=
        _model = AutoModelForSequenceClassification.from_pretrained(path, dtype=torch_dtype)
    except TypeError:
        _model = AutoModelForSequenceClassification.from_pretrained(path, torch_dtype=torch_dtype)
    _model.to(device)
    _model.eval()


def score(query: str, documents):
    docs = [d[:MAX_CHARS] for d in documents]
    _t0 = time.perf_counter()
    enc = _tok([query] * len(docs), docs, padding=True, truncation=True,
               max_length=512, return_tensors="pt")
    _t1 = time.perf_counter()
    enc = {k: v.to(_device) for k, v in enc.items()}
    _t2 = time.perf_counter()
    with torch.inference_mode(), _lock:
        logits = _model(**enc).logits.view(-1).float()
        if torch.cuda.is_available() and _device == "cuda":
            torch.cuda.synchronize()
    _t3 = time.perf_counter()
    if os.environ.get("RERANK_DEBUG_TIMING") == "1":
        print(f"[rerank-timing] tokenize={(_t1-_t0)*1000:.1f}ms h2d={(_t2-_t1)*1000:.1f}ms "
              f"forward={(_t3-_t2)*1000:.1f}ms docs={len(docs)} device={_device} dtype={_dtype}",
              flush=True)
    return [float(x) for x in logits.tolist()]


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def _json(self, code: int, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/health":
            # P1.2-S41：free_mib 供 Spring 侧显存仲裁/看门狗使用（torch.cuda.mem_get_info 的真实余量，
            # 包含 CUDA context；WDDM 下不能靠“没抛 OOM”判断显存是否够）。
            free_mib = None
            if torch.cuda.is_available() and _device == "cuda":
                try:
                    free_bytes, _total = torch.cuda.mem_get_info()
                    free_mib = int(free_bytes // (1024 * 1024))
                except Exception:
                    free_mib = None
            self._json(200, {"status": "ok", "model": "bge-reranker-base", "threads": _threads,
                             "device": _device, "dtype": _dtype,
                             "cuda_available": torch.cuda.is_available(),
                             # S41-P1：模型启动即常驻；装载后显存判断必须换口径（安全下限），
                             # 否则会因「装载后 free 永远低于装载前阈值」把 GPU rerank 永久拒绝。
                             "model_loaded": _model is not None,
                             "free_mib": free_mib})
        else:
            self._json(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/rerank":
            self._json(404, {"error": "not found"})
            return
        try:
            _d0 = time.perf_counter()
            length = int(self.headers.get("Content-Length", "0"))
            payload = json.loads(self.rfile.read(length) or b"{}")
            _d1 = time.perf_counter()
            query = payload.get("query") or ""
            documents = payload.get("documents") or []
            if not isinstance(documents, list) or len(documents) > MAX_DOCS:
                self._json(400, {"error": f"documents must be a list of <= {MAX_DOCS} items"})
                return
            if not documents:
                self._json(200, {"scores": []})
                return
            _scores = score(query, documents)
            _d2 = time.perf_counter()
            self._json(200, {"scores": _scores})
            _d3 = time.perf_counter()
            if os.environ.get("RERANK_DEBUG_TIMING") == "1":
                print(f"[rerank-http] read={(_d1-_d0)*1000:.1f}ms score={(_d2-_d1)*1000:.1f}ms "
                      f"write={(_d3-_d2)*1000:.1f}ms", flush=True)
        except Exception as e:  # sidecar must answer with 4xx/5xx, never crash
            self._json(500, {"error": f"{type(e).__name__}: {str(e)[:200]}"})


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8010)
    ap.add_argument("--model-dir", default=os.environ.get("RERANK_MODEL_DIR", DEFAULT_MODEL_DIR))
    ap.add_argument("--threads", type=int, default=int(os.environ.get("OMP_NUM_THREADS", "12")))
    ap.add_argument("--device", default=os.environ.get("RERANK_DEVICE", "cpu"), choices=["cpu", "cuda"])
    ap.add_argument("--dtype", default=os.environ.get("RERANK_DTYPE", "fp32"), choices=["fp32", "fp16"])
    args = ap.parse_args()
    load(args.model_dir, args.threads, args.device, args.dtype)
    server = ThreadingHTTPServer(("0.0.0.0", args.port), Handler)
    print(f"[rerank] listening on :{args.port} model={args.model_dir} threads={args.threads} "
          f"device={args.device} dtype={args.dtype}", flush=True)
    server.serve_forever()