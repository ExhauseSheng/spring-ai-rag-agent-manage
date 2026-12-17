#!/usr/bin/env python
"""
POC-2 CPU occupancy/memory probe for bge-reranker-v2-m3 (top20 x 10 runs).

Run:
  C:/Users/AslanLin/AppData/Local/Temp/p1poc/venv/Scripts/python.exe tools/poc/poc2_mem_probe.py
"""
import glob
import json
import os
import time

import psutil
import torch
from transformers import AutoModelForSequenceClassification, AutoTokenizer

CACHE = r"C:\Users\AslanLin\AppData\Local\Temp\p1poc\models_mem"
os.environ["MODELSCOPE_CACHE"] = CACHE
from modelscope import snapshot_download

path = snapshot_download("BAAI/bge-reranker-v2-m3", cache_dir=CACHE)
path = glob.glob(path)[0] if isinstance(path, list) else path
torch.set_num_threads(12)
proc = psutil.Process()
rss_before = proc.memory_info().rss / 1e6
t0 = time.perf_counter()
tok = AutoTokenizer.from_pretrained(path)
model = AutoModelForSequenceClassification.from_pretrained(path, torch_dtype=torch.float32)
model.eval()
load_s = time.perf_counter() - t0
rss_after_load = proc.memory_info().rss / 1e6

query = "安装包 下载 配置 MySQL 端口 8088"
passages = [f"文档{i}：安装知识库需要下载安装包、配置 MySQL 与 Redis、启动 Milvus，端口 8088。" for i in range(20)]
enc = tok([query] * 20, passages, padding=True, truncation=True, max_length=512, return_tensors="pt")
proc.cpu_percent(interval=None)
times = []
for _ in range(10):
    t0 = time.perf_counter()
    with torch.inference_mode():
        _ = model(**enc).logits.view(-1)
    times.append((time.perf_counter() - t0) * 1000)
cpu_pct = proc.cpu_percent(interval=None)
rss_after = proc.memory_info().rss / 1e6
print(json.dumps({
    "model": "bge-reranker-v2-m3",
    "threads": 12,
    "load_s": round(load_s, 2),
    "rss_before_mb": round(rss_before, 1),
    "rss_after_load_mb": round(rss_after_load, 1),
    "rss_after_infer_mb": round(rss_after, 1),
    "process_cpu_percent": cpu_pct,
    "top20_p50_ms": round(sorted(times)[len(times) // 2], 1),
    "top20_max_ms": round(max(times), 1),
}, ensure_ascii=False, indent=2))