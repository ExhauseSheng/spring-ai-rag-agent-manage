#!/usr/bin/env python
"""
POC-2: local rerank routes (CPU; GPU coexistence checked via nvidia-smi).

Run:
  C:/Users/AslanLin/AppData/Local/Temp/p1poc/venv/Scripts/python.exe tools/poc/poc2_rerank.py

Models are downloaded from ModelScope into %TEMP%/p1poc/models (not in repo).
Actual download command used (ModelScope; HF is blocked on this network):

  python -c "from modelscope import snapshot_download; \
  snapshot_download('BAAI/bge-reranker-base', cache_dir=r'C:\\Users\\AslanLin\\AppData\\Local\\Temp\\p1poc\\models'); \
  snapshot_download('BAAI/bge-reranker-v2-m3', cache_dir=r'C:\\Users\\AslanLin\\AppData\\Local\\Temp\\p1poc\\models')"

Sizes: base ~1.1GB FP32; v2-m3 ~2.3GB FP32. After download the script expects:
  <cache>/models/BAAI--bge-reranker-base/snapshots/*
  <cache>/models/BAAI--bge-reranker-v2-m3/snapshots/*
"""
import glob
import json
import os
import random
import statistics
import time
import subprocess

import torch
from transformers import AutoModelForSequenceClassification, AutoTokenizer

BASE = r"C:\Users\AslanLin\AppData\Local\Temp\p1poc\models\models"
MODELS = {
    "bge-reranker-base": glob.glob(BASE + r"\BAAI--bge-reranker-base\snapshots\*")[0],
    "bge-reranker-v2-m3": glob.glob(BASE + r"\BAAI--bge-reranker-v2-m3\snapshots\*")[0],
}
torch.set_num_threads(12)

TOP_K = 20
QUERIES = 20
RUNS = 100

# Synthetic but discriminative set: each query has a unique ticket code in the gold passage.
def build_dataset():
    rnd = random.Random(20261217)
    topics = ["安装 部署", "报销 审批", "项目 风险", "客户 工单", "人事 考勤"]
    data = []
    for i in range(QUERIES):
        code = f"DOC-{i:02d}-{2026+i}"
        topic = topics[i % len(topics)]
        gold = f"编号 {code}：关于{topic}的处理说明。关键字段 {code}，请按流程执行。"
        passages = [gold]
        for j in range(19):
            other = f"DOC-{i:02d}-{9000+j}"
            passages.append(f"编号 {other}：关于{topic}的通用说明。关键字段 {other}，仅供参考。")
        rnd.shuffle(passages)
        gold_pos = passages.index(gold)
        data.append({"query": f"文档 {code} 的流程是什么？", "passages": passages, "gold": gold, "gold_pos": gold_pos})
    return data


def load_model(name, path):
    tok = AutoTokenizer.from_pretrained(path)
    model = AutoModelForSequenceClassification.from_pretrained(path, torch_dtype=torch.float32)
    model.eval()
    return tok, model


def score_batch(tok, model, query, passages):
    enc = tok([query] * len(passages), passages, padding=True, truncation=True, max_length=512, return_tensors="pt")
    with torch.inference_mode():
        logits = model(**enc).logits.view(-1)
    return logits.tolist()


def run_model(name):
    path = MODELS[name]
    t0 = time.perf_counter()
    tok, model = load_model(name, path)
    load_s = time.perf_counter() - t0
    data = build_dataset()

    # Warmup + measured latency (one query = top-20 rerank)
    score_batch(tok, model, data[0]["query"], data[0]["passages"])
    latencies = []
    recalls = []
    for run in range(RUNS):
        item = data[run % len(data)]
        t0 = time.perf_counter()
        scores = score_batch(tok, model, item["query"], item["passages"])
        latencies.append((time.perf_counter() - t0) * 1000.0)
        ranked = [p for _, p in sorted(zip(scores, item["passages"]), key=lambda x: x[0], reverse=True)]
        recalls.append(1 if item["gold"] in ranked[:5] else 0)

    # Baseline: original order (random gold position)
    baseline = sum(1 for d in data if d["gold_pos"] < 5) / len(data)
    lat_sorted = sorted(latencies)
    return {
        "model": name,
        "params_m": round(sum(p.numel() for p in model.parameters()) / 1e6, 1),
        "load_s": round(load_s, 2),
        "top20_p50_ms": round(statistics.median(latencies), 1),
        "top20_p95_ms": round(lat_sorted[int(0.95 * (len(lat_sorted) - 1))], 1),
        "top20_min_ms": round(min(latencies), 1),
        "top20_max_ms": round(max(latencies), 1),
        "recall_at_5": round(sum(recalls) / len(recalls), 3),
        "baseline_recall_at_5": round(baseline, 3),
        "runs": RUNS,
    }


def gpu_mem():
    try:
        out = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=memory.total,memory.used,memory.free", "--format=csv,noheader,nounits"],
            text=True,
        ).strip()
        return [int(x) for x in out.split(",")]
    except Exception:
        return None


res = {"gpu_mem_before_mb_total_used_free": gpu_mem(), "models": {}}
for name in ("bge-reranker-base", "bge-reranker-v2-m3"):
    res["models"][name] = run_model(name)
res["gpu_mem_after_mb_total_used_free"] = gpu_mem()
print(json.dumps(res, ensure_ascii=False, indent=2))