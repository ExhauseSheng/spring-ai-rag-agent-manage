#!/usr/bin/env python3
"""
Retrieval quality evaluation for golden-set-v1.

Baseline (P0, vector-only):
    python tools/eval/run_baseline.py --base-url http://localhost:8089
G1 (hybrid):
    python tools/eval/run_baseline.py --base-url http://localhost:8089 \
        --out docs/eval/hybrid-v1.json --system "G1 hybrid (dense+bm25, RRF k=60)" \
        --mode hybrid --collection kb_chunks_v2

Scoring: a question is a hit when an expected span appears in the content of a
top-5 hit; no_answer questions count as correct refusals only when zero hits are
returned.
"""
from __future__ import annotations

import argparse
import json
import math
import os
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    rank = (len(ordered) - 1) * p / 100.0
    low = int(math.floor(rank))
    high = int(math.ceil(rank))
    if low == high:
        return ordered[low]
    return ordered[low] + (ordered[high] - ordered[low]) * (rank - low)


def post_json(url: str, payload: dict[str, Any], token: str) -> tuple[int, dict[str, Any]]:
    data = json.dumps(payload).encode("utf-8")
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, data=data, method="POST", headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=60) as res:
            return res.status, json.loads(res.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(body)
        except json.JSONDecodeError:
            parsed = {"raw": body}
        return exc.code, parsed


def expected_spans(question: dict[str, Any]) -> list[str]:
    """与 EvalService.expectedOf 完全一致（P1.1-S19 P1-A 契约统一）。

    v1.1 schema 的 expected_spans 元素可以是 {chunk_id, span} dict：取 span 值；
    所有形状都 strip 后丢弃空白串（否则 span="" 会让 contains("") 恒真判成命中）。
    """
    if question.get("difficulty") == "no_answer":
        return []
    spans: list[str] = []
    for item in question.get("expected_spans") or []:
        value = item.get("span") if isinstance(item, dict) else item
        text = "" if value is None else str(value).strip()
        if text:
            spans.append(text)
    if spans:
        return spans
    answer = question.get("answer_span")
    text = "" if answer is None else str(answer).strip()
    return [text] if text else []


def evaluate_answer(question: dict[str, Any], hits: list[dict[str, Any]]) -> dict[str, Any]:
    spans = expected_spans(question)
    contents = [str(hit.get("content") or "") for hit in hits[:5]]
    rank_to_spans = {
        rank: [span for span in spans if span in content]
        for rank, content in enumerate(contents, start=1)
    }
    hit_spans = {span for found in rank_to_spans.values() for span in found}
    required = set(spans)
    mode = str(question.get("match_mode") or "any")
    passed = False
    if spans:
        passed = hit_spans == required if mode == "all" else bool(hit_spans)
    first_rank = next((rank for rank, found in rank_to_spans.items() if found), None)
    return {
        "passed": passed,
        "mode": mode,
        "expected_spans": spans,
        "hit_spans": sorted(hit_spans),
        "missed_spans": sorted(required - hit_spans),
        "first_hit_rank": first_rank,
    }


def ndcg_at_5(hits: list[dict[str, Any]], spans: list[str], mode: str) -> float:
    """nDCG@5（P1.1-S17 修正口径，与 EvalMetrics.scoreCase 完全一致）。

    同一 span 只在它首次出现的 rank 计一次分（旧实现每个含 span 的 rank 都加分，
    切分重叠时同 span 出现在多条 chunk 会重复累加，导致单题 nDCG > 1）。
    单 span 只命中一次时新旧口径完全等价。
    """
    if not spans:
        return 0.0
    unique_spans = list(dict.fromkeys(spans))
    contents = [str(hit.get("content") or "") for hit in hits[:5]]
    seen: set[str] = set()
    dcg = 0.0
    for rank, content in enumerate(contents, start=1):
        first_hits = 0
        for span in unique_spans:
            if span not in seen and span in content:
                seen.add(span)
                first_hits += 1
        dcg += first_hits / math.log2(rank + 1)
    ideal_count = len(unique_spans) if mode == "all" else 1
    ideal_hits = min(ideal_count, 5)
    idcg = sum(1.0 / math.log2(rank + 1) for rank in range(1, ideal_hits + 1))
    return min(dcg / idcg, 1.0) if idcg else 0.0


def compact_hits(hits: list[dict[str, Any]]) -> list[dict[str, Any]]:
    return [{
        "rank": hit.get("rank"),
        "score": hit.get("score"),
        "docId": str(hit.get("docId") or ""),
        "chunkId": str(hit.get("chunkId") or ""),
        "chunkSeq": hit.get("chunkSeq"),
        "filename": hit.get("filename"),
        # P1.1 G1：hybrid 模式新增字段；vector 模式为 null（老字段保持不变）
        "source": hit.get("source"),
        "fusionScore": hit.get("fusionScore"),
        "rerankScore": hit.get("rerankScore"),
        "content": hit.get("content"),
    } for hit in hits]


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default="http://localhost:8089")
    parser.add_argument("--golden", default="docs/eval/golden-set-v1.json")
    parser.add_argument("--out", default="docs/eval/baseline-vector-v1.json")
    parser.add_argument("--username", default="admin")
    parser.add_argument("--password", default="admin123")
    parser.add_argument("--system", default="P0 vector-only",
                        help="system label recorded in the summary (e.g. 'P0 vector-only', 'G1 hybrid')")
    parser.add_argument("--mode", default="vector",
                        help="retrieval mode actually served (vector|hybrid); recorded in the summary")
    parser.add_argument("--collection", default=None,
                        help="index collection name, when different from the default")
    parser.add_argument("--db-label", default=None,
                        help="physical database label recorded in summary.profile; "
                             "defaults to env EVAL_DB_LABEL, else a clear unknown marker")
    parser.add_argument("--dataset-label", default=None,
                        help="dataset name recorded in summary.dataset; defaults to golden['dataset']")
    args = parser.parse_args()

    golden_path = Path(args.golden)
    if not golden_path.is_absolute():
        golden_path = ROOT / golden_path
    golden = json.loads(golden_path.read_text(encoding="utf-8"))
    questions = golden["questions"]

    login_status, login_body = post_json(args.base_url.rstrip("/") + "/api/auth/login", {
        "username": args.username,
        "password": args.password,
        "captchaId": "eval",
        "captchaCode": "eval",
    }, "")
    if login_status != 200 or login_body.get("code") != 0:
        raise SystemExit(f"admin login failed: HTTP {login_status} body={login_body}")
    token = str(login_body["data"]["token"])

    results: list[dict[str, Any]] = []
    answer_rows: list[dict[str, Any]] = []
    no_answer_rows: list[dict[str, Any]] = []
    latencies: list[int] = []

    for question in questions:
        url = args.base_url.rstrip("/") + f"/api/knowledge-bases/{question['kb_id']}/recall-test"
        payload = {"question": question["question"]}
        started = time.perf_counter_ns()
        status, body = post_json(url, payload, token)
        latency_ms = round((time.perf_counter_ns() - started) / 1_000_000)
        latencies.append(latency_ms)

        if status != 200 or body.get("code") != 0:
            row = {
                "id": question["id"],
                "difficulty": question["difficulty"],
                "kb_id": str(question["kb_id"]),
                "kb_name": question.get("kb_name"),
                "question": question["question"],
                "http_status": status,
                "api_code": body.get("code"),
                "error": body.get("message") or body.get("raw"),
                "latency_ms": latency_ms,
                "hits": [],
            }
        else:
            data = body.get("data") or {}
            hits = data.get("hits") or []
            evaluation = evaluate_answer(question, hits)
            row = {
                "id": question["id"],
                "difficulty": question["difficulty"],
                "kb_id": str(question["kb_id"]),
                "kb_name": question.get("kb_name"),
                "question": question["question"],
                "http_status": status,
                "effective_top_n": data.get("topN"),
                "effective_threshold": data.get("threshold"),
                "tail_truncated": data.get("tailTruncated", 0),
                "latency_ms": latency_ms,
                "hits": compact_hits(hits),
                **evaluation,
                "ndcg_at_5": ndcg_at_5(hits, evaluation["expected_spans"], evaluation["mode"]),
            }

        results.append(row)
        if question["difficulty"] == "no_answer":
            no_answer_rows.append(row)
        else:
            answer_rows.append(row)

    answer_count = len(answer_rows)
    no_answer_count = len(no_answer_rows)
    recall = sum(1 for row in answer_rows if row.get("passed")) / answer_count
    mrr = sum(
        1.0 / row["first_hit_rank"]
        for row in answer_rows
        if row.get("first_hit_rank")
    ) / answer_count
    ndcg = sum(row.get("ndcg_at_5", 0.0) for row in answer_rows) / answer_count
    correct_refusal = sum(1 for row in no_answer_rows if not row.get("hits")) / no_answer_count

    by_difficulty: dict[str, dict[str, Any]] = {}
    for difficulty in sorted({question["difficulty"] for question in questions}):
        if difficulty == "no_answer":
            rows = no_answer_rows
            by_difficulty[difficulty] = {
                "count": len(rows),
                "correct_refusal_rate": sum(1 for row in rows if not row.get("hits")) / len(rows),
            }
        else:
            rows = [row for row in answer_rows if row["difficulty"] == difficulty]
            by_difficulty[difficulty] = {
                "count": len(rows),
                "recall_at_5": sum(1 for row in rows if row.get("passed")) / len(rows),
                "mrr_at_5": sum(
                    1.0 / row["first_hit_rank"] for row in rows if row.get("first_hit_rank")
                ) / len(rows),
                "ndcg_at_5": sum(row.get("ndcg_at_5", 0.0) for row in rows) / len(rows),
            }

    latency_values = [float(value) for value in latencies]
    db_label = args.db_label or os.environ.get("EVAL_DB_LABEL") or "unknown (set --db-label or EVAL_DB_LABEL)"
    dataset_label = args.dataset_label or golden.get("dataset") or Path(args.golden).stem
    summary = {
        "dataset": dataset_label,
        "system": args.system,
        "retrieval_mode": args.mode,
        "collection": args.collection,
        "recall_api": "POST /api/knowledge-bases/{kbId}/recall-test",
        "profile": f"local (database={db_label})",
        "base_url": args.base_url,
        "question_count": len(questions),
        "answer_question_count": answer_count,
        "no_answer_question_count": no_answer_count,
        "recall_at_5": recall,
        "mrr_at_5": mrr,
        "ndcg_at_5": ndcg,
        "correct_refusal_rate": correct_refusal,
        "tail_truncated_total": sum(int(r.get("tail_truncated") or 0) for r in results),
        "tail_truncated_max": max([int(r.get("tail_truncated") or 0) for r in results] or [0]),
        "latency_ms": {
            "p50": percentile(latency_values, 50),
            "p95": percentile(latency_values, 95),
            "min": min(latency_values),
            "max": max(latency_values),
        },
        "by_difficulty": by_difficulty,
    }
    output = {
        "summary": summary,
        "results": results,
        "run_started_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
    }
    out_path = Path(args.out)
    if not out_path.is_absolute():
        out_path = ROOT / out_path
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(output, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    print(f"written={out_path}")


if __name__ == "__main__":
    main()
