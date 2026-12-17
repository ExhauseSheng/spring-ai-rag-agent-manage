#!/usr/bin/env python
"""
POC-1: Milvus v3.0.6 BM25/full-text + hybrid latency + rebuild cost.

Run:
  C:/Users/AslanLin/AppData/Local/Temp/p1poc/venv/Scripts/python.exe tools/poc/poc1_milvus_bm25.py

Notes:
- Uses only dedicated `_poc_` collections and drops them at the end.
- Does NOT touch production collection `kb_chunks`.
- Requires Milvus on 127.0.0.1:19530 and Ollama on 127.0.0.1:11434.
"""
import json
import random
import statistics
import time
import urllib.request

import numpy as np
from pymilvus import (
    AnnSearchRequest,
    DataType,
    FieldSchema,
    Function,
    FunctionType,
    MilvusClient,
    RRFRanker,
)

MILVUS_URI = "http://127.0.0.1:19530"
OLLAMA = "http://127.0.0.1:11434"
DIM = 1024
N_BM25 = 5000
N_REBUILD = 1000
TOP_K = 20
QUERY_RUNS = 100

client = MilvusClient(uri=MILVUS_URI)
rng = np.random.default_rng(20261217)

CN_TERMS = [
    "安装", "步骤", "下载", "安装包", "解压", "配置", "启动", "服务", "端口", "日志",
    "财务", "报销", "流程", "审批", "发票", "预算", "采购", "合同", "供应商", "对账",
    "人事", "考勤", "请假", "加班", "绩效", "招聘", "培训", "薪酬", "社保", "入职",
    "项目", "计划", "里程碑", "风险", "需求", "评审", "测试", "上线", "回滚", "运维",
    "客户", "工单", "支持", "响应", "解决", "满意度", "知识库", "文档", "检索", "召回",
]
EN_TERMS = [
    "install", "download", "package", "configure", "start", "service", "port", "log",
    "finance", "expense", "approval", "invoice", "budget", "purchase", "contract",
    "hr", "attendance", "leave", "performance", "recruit", "training", "salary",
    "project", "milestone", "risk", "requirement", "review", "test", "release",
    "customer", "ticket", "support", "response", "resolution", "knowledge", "document",
]


def make_text(i):
    rnd = random.Random(i)
    words = rnd.sample(CN_TERMS, 6) + rnd.sample(EN_TERMS, 4)
    return f"第{i}条 文档片段 " + " ".join(words) + f" 编号 {i}"


def rand_vectors(n):
    v = rng.normal(size=(n, DIM)).astype("float32")
    v /= np.linalg.norm(v, axis=1, keepdims=True)
    return v


def create_bm25_collection(name, with_text=True):
    schema = client.create_schema(auto_id=False, enable_dynamic_field=False)
    schema.add_field("id", DataType.INT64, is_primary=True)
    schema.add_field("vector", DataType.FLOAT_VECTOR, dim=DIM)
    if with_text:
        schema.add_field(
            "text", DataType.VARCHAR, max_length=2000,
            enable_analyzer=True, analyzer_params={"type": "chinese"},
        )
        schema.add_field("sparse", DataType.SPARSE_FLOAT_VECTOR)
        schema.add_function(Function(
            name="bm25", function_type=FunctionType.BM25,
            input_field_names=["text"], output_field_names=["sparse"],
        ))
    ip = client.prepare_index_params()
    ip.add_index(field_name="vector", index_type="AUTOINDEX", metric_type="COSINE")
    if with_text:
        ip.add_index(field_name="sparse", index_type="SPARSE_INVERTED_INDEX", metric_type="BM25")
    client.create_collection(name, schema=schema, index_params=ip)


def embed_batch(texts):
    body = json.dumps({"model": "qwen3-embedding:0.6b", "input": texts}).encode()
    req = urllib.request.Request(
        OLLAMA + "/api/embed", data=body,
        headers={"Content-Type": "application/json"}, method="POST",
    )
    with urllib.request.urlopen(req, timeout=120) as resp:
        data = json.loads(resp.read())
    return data["embeddings"]


def p95(values):
    values = sorted(values)
    return values[min(len(values) - 1, int(round(0.95 * (len(values) - 1))))]


def timed(fn, runs):
    out = []
    for _ in range(runs):
        t0 = time.perf_counter()
        fn()
        out.append((time.perf_counter() - t0) * 1000.0)
    return {
        "p50_ms": round(statistics.median(out), 3),
        "p95_ms": round(p95(out), 3),
        "min_ms": round(min(out), 3),
        "max_ms": round(max(out), 3),
    }


results = {}
bm25_name = f"poc_bm25_{int(time.time())}"
migrate_name = f"poc_migrate_{int(time.time())}"
rebuild_name = f"poc_rebuild_{int(time.time())}"

try:
    # ---------- A. BM25 + vector + hybrid latency (5000 rows) ----------
    create_bm25_collection(bm25_name)
    texts = [make_text(i) for i in range(N_BM25)]
    vecs = rand_vectors(N_BM25)
    t0 = time.perf_counter()
    for start in range(0, N_BM25, 500):
        rows = [
            {"id": i, "text": texts[i], "vector": vecs[i].tolist()}
            for i in range(start, min(start + 500, N_BM25))
        ]
        client.insert(bm25_name, rows)
    client.flush(bm25_name)
    client.load_collection(bm25_name)
    results["insert_5000_s"] = round(time.perf_counter() - t0, 3)

    queries = ["安装包 下载", "财务 报销 审批", "项目 风险 评审", "customer ticket support"]
    qvec = rand_vectors(len(queries))

    def bm25_search(i):
        client.search(
            bm25_name, data=[queries[i % len(queries)]], anns_field="sparse",
            search_params={"metric_type": "BM25"}, limit=TOP_K,
        )

    def vector_search(i):
        client.search(
            bm25_name, data=[qvec[i % len(qvec)].tolist()], anns_field="vector",
            search_params={"metric_type": "COSINE"}, limit=TOP_K,
        )

    def hybrid_search(i):
        reqs = [
            AnnSearchRequest(
                data=[queries[i % len(queries)]], anns_field="sparse",
                param={"metric_type": "BM25"}, limit=TOP_K,
            ),
            AnnSearchRequest(
                data=[qvec[i % len(qvec)].tolist()], anns_field="vector",
                param={"metric_type": "COSINE"}, limit=TOP_K,
            ),
        ]
        client.hybrid_search(bm25_name, reqs, ranker=RRFRanker(60), limit=TOP_K)

    for _ in range(10):
        bm25_search(0)
        vector_search(0)
        hybrid_search(0)

    results["bm25_5000"] = timed(lambda i=iter(range(QUERY_RUNS)): bm25_search(next(i)), QUERY_RUNS)
    results["vector_5000"] = timed(lambda i=iter(range(QUERY_RUNS)): vector_search(next(i)), QUERY_RUNS)
    results["hybrid_5000"] = timed(lambda i=iter(range(QUERY_RUNS)): hybrid_search(next(i)), QUERY_RUNS)

    # ---------- B. Migrate existing collection: add text + BM25 function ----------
    create_bm25_collection(migrate_name, with_text=False)
    mvecs = rand_vectors(1000)
    client.insert(
        migrate_name,
        [{"id": i, "vector": mvecs[i].tolist()} for i in range(1000)],
    )
    client.flush(migrate_name)
    client.load_collection(migrate_name)

    t0 = time.perf_counter()
    client.add_collection_field(
        migrate_name, "text", DataType.VARCHAR, max_length=2000,
        nullable=True, enable_analyzer=True, analyzer_params={"type": "chinese"},
    )
    results["add_text_field_s"] = round(time.perf_counter() - t0, 3)

    # Fill text while keeping vector field (upsert requires all non-nullable fields)
    t0 = time.perf_counter()
    for start in range(0, 1000, 200):
        client.upsert(migrate_name, [
            {"id": i, "text": make_text(i), "vector": mvecs[i].tolist()}
            for i in range(start, min(start + 200, 1000))
        ])
    results["backfill_text_1000_s"] = round(time.perf_counter() - t0, 3)

    try:
        ip = client.prepare_index_params()
        ip.add_index(field_name="sparse", index_type="SPARSE_INVERTED_INDEX", metric_type="BM25")
        client.add_function_field(
            migrate_name, FieldSchema("sparse", DataType.SPARSE_FLOAT_VECTOR),
            Function(
                name="bm25", function_type=FunctionType.BM25,
                input_field_names=["text"], output_field_names=["sparse"],
            ),
            ip,
        )
        results["add_function_field"] = "OK"
        client.flush(migrate_name)
        client.load_collection(migrate_name)
        time.sleep(2)
        r = client.search(
            migrate_name, data=["安装包 下载"], anns_field="sparse",
            search_params={"metric_type": "BM25"}, limit=3,
        )
        results["add_function_search_hits"] = len(r[0])
    except Exception as e:
        results["add_function_field"] = f"{type(e).__name__}: {str(e)[:300]}"

    # ---------- C. Full re-embed + create new collection (1000 chunks) ----------
    create_bm25_collection(rebuild_name)
    rtexts = [make_text(i) for i in range(N_REBUILD)]
    t0 = time.perf_counter()
    rvecs = []
    for start in range(0, N_REBUILD, 16):
        rvecs.extend(embed_batch(rtexts[start:start + 16]))
    results["reembed_1000_s"] = round(time.perf_counter() - t0, 3)

    t0 = time.perf_counter()
    for start in range(0, N_REBUILD, 200):
        client.insert(rebuild_name, [
            {"id": i, "text": rtexts[i], "vector": rvecs[i]}
            for i in range(start, min(start + 200, N_REBUILD))
        ])
    client.flush(rebuild_name)
    client.load_collection(rebuild_name)
    results["insert_index_load_1000_s"] = round(time.perf_counter() - t0, 3)
    results["rebuild_total_1000_s"] = round(
        results["reembed_1000_s"] + results["insert_index_load_1000_s"], 3
    )
    results["extrapolate_500k_chunks_hours"] = round(
        results["rebuild_total_1000_s"] * 500 / 3600, 2
    )

    print(json.dumps(results, ensure_ascii=False, indent=2))
finally:
    for name in (bm25_name, migrate_name, rebuild_name):
        try:
            client.drop_collection(name)
        except Exception:
            pass
    print("DROPPED_POC_COLLECTIONS", bm25_name, migrate_name, rebuild_name)