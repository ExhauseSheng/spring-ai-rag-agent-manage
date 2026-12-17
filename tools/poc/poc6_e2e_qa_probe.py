#!/usr/bin/env python
"""
POC-6: end-to-end QA latency decomposition (Ollama embedding + Milvus + simulated rerank + DeepSeek chat).

Run (DEEPSEEK_API_KEY must be present in env; never printed):
  C:/Users/AslanLin/AppData/Local/Temp/p1poc/venv/Scripts/python.exe tools/poc/poc6_e2e_qa_probe.py

- Uses a temporary `_poc_e2e_` collection (dropped at end); production `kb_chunks` untouched.
- Rerank overhead is SIMULATED with POC-2 `bge-reranker-base` CPU P95 (718.6ms), not re-run.
- DeepSeek pricing (official, accessed 2026-12-17):
  input cache-miss $0.15/M off-peak, $0.30/M peak; output $0.6/M off-peak, $1.2/M peak.
  CNY converted at 7.2 for display only; prompt cache-hit tokens priced conservatively at miss rate.
"""
import json
import os
import random
import statistics
import time
import urllib.request

import numpy as np
from pymilvus import DataType, MilvusClient

MILVUS_URI = "http://127.0.0.1:19530"
OLLAMA = "http://127.0.0.1:11434"
DEEPSEEK_BASE = os.environ.get("DEEPSEEK_BASE_URL", "https://api.deepseek.com").rstrip("/")
KEY = os.environ.get("DEEPSEEK_API_KEY", "")
if not KEY:
    raise SystemExit("DEEPSEEK_API_KEY not set; POC-6 blocked")
DIM = 1024
N_CHUNKS = 500
TOP_K = 5
RERANK_SIM_P95_MS = 718.6  # POC-2 bge-reranker-base CPU P95
N_RUNS = 5
USD_CNY = 7.2

TOPICS = [
    ("安装步骤",
     "安装知识库系统需要先下载安装包并解压到指定目录，配置 MySQL 数据库连接，启动 Redis 与 Milvus 服务，"
     "后端默认端口 8088，前端默认端口 5173，首次启动会自动执行数据库迁移并创建管理员账号。"),
    ("报销审批",
     "报销审批需要提交发票原件、费用明细和审批单，单笔超过五千元需部门负责人与财务双重审批，"
     "发票编号与金额必须清晰可辨，审批完成后五个工作日内打款。"),
    ("项目风险",
     "项目风险管理要求每周更新风险登记册，记录风险描述、影响程度、负责人和缓解措施，"
     "高风险项必须在里程碑评审会上单独汇报，并制定回滚预案。"),
    ("请假流程",
     "员工请假需在考勤系统提交申请，三天以内由直属主管审批，超过三天需部门负责人审批，"
     "请假期间需完成工作交接并在返岗后补交说明。"),
    ("运维检查",
     "运维日常检查包括 MySQL 服务状态、Redis 内存与连接数、Milvus 集合加载状态、Ollama 模型与显存占用、"
     "端口 8088 与 5173、Flyway 迁移版本、磁盘剩余空间以及最近二十四小时的备份任务。"),
]

QUESTIONS = [
    "安装知识库系统的步骤是什么？",
    "报销审批需要哪些材料和审批流程？",
    "项目风险管理有哪些要求？",
    "员工请假流程怎么走？",
    "运维日常检查包括哪些内容？",
]


def embed(texts):
    body = json.dumps({"model": "qwen3-embedding:0.6b", "input": texts}).encode()
    req = urllib.request.Request(OLLAMA + "/api/embed", data=body,
                                 headers={"Content-Type": "application/json"}, method="POST")
    with urllib.request.urlopen(req, timeout=120) as r:
        return json.loads(r.read())["embeddings"]


def deepseek_stream(system_prompt, question):
    body = json.dumps({
        "model": "deepseek-chat",
        "messages": [
            {"role": "system", "content": system_prompt},
            {"role": "user", "content": question},
        ],
        "stream": True,
        "stream_options": {"include_usage": True},
        "temperature": 0.3,
        "max_tokens": 512,
    }).encode()
    req = urllib.request.Request(
        DEEPSEEK_BASE + "/chat/completions", data=body,
        headers={"Authorization": "Bearer " + KEY, "Content-Type": "application/json"}, method="POST",
    )
    t0 = time.perf_counter()
    first_txt = None
    last_txt = None
    content_times = []
    usage = None
    answer = []
    with urllib.request.urlopen(req, timeout=180) as r:
        for raw in r:
            line = raw.decode("utf-8", "ignore").strip()
            if not line or not line.startswith("data:"):
                continue
            payload = line[5:].strip()
            if payload == "[DONE]":
                break
            d = json.loads(payload)
            if d.get("usage"):
                usage = d["usage"]
            for ch in d.get("choices", []):
                delta = ch.get("delta", {})
                txt = delta.get("content") or ""
                if txt:
                    now = time.perf_counter()
                    if first_txt is None:
                        first_txt = now - t0
                    last_txt = now - t0
                    content_times.append(now)
                    answer.append(txt)
    total = time.perf_counter() - t0
    avg_interval = None
    if len(content_times) > 1:
        avg_interval = (content_times[-1] - content_times[0]) * 1000 / (len(content_times) - 1)
    return {
        "first_token_ms": round(first_txt * 1000, 1) if first_txt is not None else None,
        "full_ms": round(total * 1000, 1),
        "chunk_interval_ms": round(avg_interval, 1) if avg_interval is not None else None,
        "usage": usage or {},
        "answer": "".join(answer),
    }


def main():
    rng = random.Random(20261217)
    # 500 chunks: 100 per topic, ~500 Chinese chars each
    chunks = []
    for ti, (topic, fact) in enumerate(TOPICS):
        for i in range(100):
            text = f"【{topic} 文档{i:03d}】{fact} " + (fact[:180] + " ") * 2
            chunks.append({"id": ti * 100 + i, "topic": topic, "text": text[:600]})
    vecs = []
    t0 = time.perf_counter()
    for start in range(0, N_CHUNKS, 16):
        vecs.extend(embed([c["text"] for c in chunks[start:start + 16]]))
    index_embed_s = time.perf_counter() - t0

    client = MilvusClient(uri=MILVUS_URI)
    name = f"poc_e2e_{int(time.time())}"
    try:
        schema = client.create_schema(auto_id=False, enable_dynamic_field=False)
        schema.add_field("id", DataType.INT64, is_primary=True)
        schema.add_field("vector", DataType.FLOAT_VECTOR, dim=DIM)
        ip = client.prepare_index_params()
        ip.add_index(field_name="vector", index_type="AUTOINDEX", metric_type="COSINE")
        client.create_collection(name, schema=schema, index_params=ip)
        client.insert(name, [{"id": chunks[i]["id"], "vector": vecs[i]} for i in range(N_CHUNKS)])
        client.flush(name)
        client.load_collection(name)

        runs = []
        for qi, q in enumerate(QUESTIONS):
            t0 = time.perf_counter()
            qv = embed([q])[0]
            embed_ms = (time.perf_counter() - t0) * 1000
            t0 = time.perf_counter()
            res = client.search(name, data=[qv], anns_field="vector",
                                search_params={"metric_type": "COSINE"}, limit=TOP_K)
            search_ms = (time.perf_counter() - t0) * 1000
            hit_ids = [h["id"] for h in res[0]]
            hit_texts = [chunks[i]["text"] for i in hit_ids if 0 <= i < len(chunks)]
            refs = "\n\n".join(f"[{i+1}] {t}" for i, t in enumerate(hit_texts))
            system_prompt = (
                "你是企业知识库问答助手。仅依据以下参考资料回答用户问题，"
                "在关键结论后标注 [编号]；资料不足时回答未找到相关内容。\n\n" + refs
            )
            ds = deepseek_stream(system_prompt, q)
            usage = ds["usage"]
            pt = usage.get("prompt_tokens", 0) or 0
            ct = usage.get("completion_tokens", 0) or 0
            hit_tok = usage.get("prompt_cache_hit_tokens", 0) or 0
            miss_tok = usage.get("prompt_cache_miss_tokens", pt) or pt
            # conservative: price all prompt tokens at cache-miss rate
            off_usd = pt / 1e6 * 0.15 + ct / 1e6 * 0.6
            peak_usd = pt / 1e6 * 0.30 + ct / 1e6 * 1.2
            total_first = embed_ms + search_ms + RERANK_SIM_P95_MS + (ds["first_token_ms"] or 0)
            total_full = embed_ms + search_ms + RERANK_SIM_P95_MS + ds["full_ms"]
            runs.append({
                "question": q,
                "hit_ids": hit_ids,
                "embed_ms": round(embed_ms, 1),
                "search_ms": round(search_ms, 2),
                "deepseek_first_token_ms": ds["first_token_ms"],
                "deepseek_full_ms": ds["full_ms"],
                "deepseek_chunk_interval_ms": ds["chunk_interval_ms"],
                "prompt_tokens": pt,
                "completion_tokens": ct,
                "total_tokens": usage.get("total_tokens"),
                "cache_hit_tokens": hit_tok,
                "cache_miss_tokens": miss_tok,
                "cost_offpeak_usd": round(off_usd, 6),
                "cost_peak_usd": round(peak_usd, 6),
                "cost_offpeak_cny": round(off_usd * USD_CNY, 4),
                "cost_peak_cny": round(peak_usd * USD_CNY, 4),
                "total_first_with_rerank_p95_ms": round(total_first, 1),
                "total_full_with_rerank_p95_ms": round(total_full, 1),
                "total_full_no_rerank_ms": round(total_full - RERANK_SIM_P95_MS, 1),
                "answer_preview": ds["answer"][:120],
            })
        out = {
            "model_requested": "deepseek-chat",
            "index_embed_500_chunks_s": round(index_embed_s, 2),
            "rerank_simulated_ms": RERANK_SIM_P95_MS,
            "runs": runs,
        }
        print(json.dumps(out, ensure_ascii=False, indent=2))
    finally:
        try:
            client.drop_collection(name)
            print("DROPPED", name)
        except Exception:
            pass


if __name__ == "__main__":
    main()