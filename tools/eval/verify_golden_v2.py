#!/usr/bin/env python3
"""
golden-set-v2 自检（P1.2-S28）。

检查项：
1. 每条 expected_span 在语料 chunk 中逐字命中（未命中必须为 0）。
2. 每条 span 至少能定位到一个 chunk；多跳题的全部 span 至少落在 2 个不同 chunk。
3. 同义题：question 与命中 chunk 原文的最长公共子串 < 4。
4. 拒答题：调用现有检索（vector，topN=20，threshold=0），输出 top1 分数与首条来源，
   供人工/阈值复核"是否高覆盖"。
5. 汇总：题数、类别数量、span 命中率、平均 span 长度、问题长度分布。

用法：
  python tools/eval/verify_golden_v2.py --json docs/eval/golden-set-v2.json \
      --db spring_ai_rag_agent_manage_s28 --api http://localhost:8091
只读：仅 SELECT + 调用 recall-test（不写库）。
"""
from __future__ import annotations

import argparse
import json
import re
import statistics
import urllib.request
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

import pymysql

ROOT = Path(__file__).resolve().parents[2]


def load_chunks(db: str) -> dict[str, str]:
    conn = pymysql.connect(host="127.0.0.1", port=3306, user="root", password="root",
                           database=db, charset="utf8mb4")
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT c.id, c.content FROM document_chunk c")
            return {str(row[0]): str(row[1] or "") for row in cur.fetchall()}
    finally:
        conn.close()


def post_json(url: str, payload: dict[str, Any], token: str = "") -> tuple[int, dict[str, Any]]:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, data=data, method="POST", headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=60) as res:
            return res.status, json.loads(res.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        return exc.code, json.loads(exc.read().decode("utf-8", errors="replace"))


def login(api: str) -> str:
    status, body = post_json(api.rstrip("/") + "/api/auth/login",
                             {"username": "admin", "password": "admin123"})
    if status != 200 or body.get("code") != 0:
        raise SystemExit(f"admin login failed: HTTP {status} {body}")
    return str(body["data"]["token"])


def lcs_len(a: str, b: str) -> int:
    prev = [0] * (len(b) + 1)
    best = 0
    for i in range(1, len(a) + 1):
        cur = [0] * (len(b) + 1)
        for j in range(1, len(b) + 1):
            if a[i - 1] == b[j - 1]:
                cur[j] = prev[j - 1] + 1
                best = max(best, cur[j])
        prev = cur
    return best


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--json", default="docs/eval/golden-set-v2.json")
    parser.add_argument("--db", default="spring_ai_rag_agent_manage_s28")
    parser.add_argument("--api", default="http://localhost:8091")
    parser.add_argument("--skip-vector", action="store_true")
    parser.add_argument("--max-noanswer-top1", type=float, default=0.65,
                        help="拒答题 top1 阈值（仅提示，不直接判失败）")
    args = parser.parse_args()

    path = Path(args.json)
    if not path.is_absolute():
        path = ROOT / path
    golden = json.loads(path.read_text(encoding="utf-8"))
    questions = golden["questions"]
    chunks = load_chunks(args.db)

    span_total = 0
    span_hit = 0
    miss: list[str] = []
    span_lengths: list[int] = []
    multi_fail: list[str] = []
    para_fail: list[str] = []
    para_lcs_max = 0
    ambiguous: list[tuple[str, str, int]] = []
    for q in questions:
        qid = q["id"]
        spans = [str(s) for s in q.get("expected_spans") or []]
        hit_chunks_per_span = []
        for span in spans:
            span_total += 1
            span_lengths.append(len(span))
            hits = [cid for cid, content in chunks.items() if span in content]
            hit_chunks_per_span.append(hits)
            if hits:
                span_hit += 1
            else:
                miss.append(f"{qid}: {span}")
            if len(hits) > 1:
                ambiguous.append((qid, span, len(hits)))
            if q.get("difficulty") == "paraphrase" and any(t in ("paraphrase","new") for t in (q.get("tags") or [])) and str(q.get("id","")).startswith("SYN-"):
                for cid in hits:
                    lcs = lcs_len(str(q["question"]), chunks[cid])
                    para_lcs_max = max(para_lcs_max, lcs)
                    if lcs >= 4:
                        para_fail.append(f"{qid}: LCS={lcs} chunk={cid}")
        if q.get("difficulty") in ("multi_doc", "multi_segment"):
            distinct = {cid for hits in hit_chunks_per_span for cid in hits}
            if len(distinct) < 2:
                multi_fail.append(f"{qid}: spans 落在 {len(distinct)} 个 chunk")

    no_answer_rows = []
    if not args.skip_vector:
        token = login(args.api)
        for q in questions:
            if q.get("difficulty") != "no_answer":
                continue
            status, body = post_json(
                args.api.rstrip("/") + f"/api/knowledge-bases/{q['kb_id']}/recall-test",
                {"question": q["question"], "topN": 20, "threshold": 0.0}, token)
            data = body.get("data") or {}
            hits = data.get("hits") or []
            top1 = hits[0] if hits else None
            no_answer_rows.append({
                "id": q["id"], "question": q["question"], "http": status,
                "top1Score": None if not top1 else top1.get("score"),
                "top1File": None if not top1 else top1.get("filename"),
                "top1Chunk": None if not top1 else top1.get("chunkId"),
                "hitCount": len(hits),
                "high": bool(top1 and float(top1.get("score") or 0) >= args.max_noanswer_top1),
            })

    span_counter = Counter(s for q in questions for s in (q.get("expected_spans") or []))
    unique_spans = len(span_counter)
    dup_spans = {s: n for s, n in span_counter.items() if n > 1}

    qlens = [len(str(q["question"])) for q in questions]
    buckets = Counter()
    for n in qlens:
        if n < 20:
            buckets["<20"] += 1
        elif n < 40:
            buckets["20-39"] += 1
        elif n < 60:
            buckets["40-59"] += 1
        else:
            buckets["60+"] += 1
    by_diff = Counter(q.get("difficulty", "?") for q in questions)

    print(f"file: {path}")
    print(f"total questions: {len(questions)}")
    print(f"by difficulty: {dict(by_diff)}")
    print(f"span hit: {span_hit}/{span_total} ({(100.0*span_hit/span_total if span_total else 0):.1f}%)")
    print(f"unique spans: {unique_spans}/{span_total} (duplicates: {len(dup_spans)})")
    for s0, n in list(dup_spans.items())[:10]:
        print("  DUP-SPAN", n, s0[:80])
    print(f"span missing: {len(miss)}")
    for item in miss:
        print("  MISS", item)
    print(f"avg span length: {statistics.mean(span_lengths):.1f} chars" if span_lengths else "avg span length: -")
    print(f"question length min/avg/max: {min(qlens)}/{statistics.mean(qlens):.1f}/{max(qlens)}")
    print(f"question length buckets: {dict(buckets)}")
    print(f"paraphrase LCS max: {para_lcs_max} (<4 required); failures: {len(para_fail)}")
    for item in para_fail[:10]:
        print("  PARA-FAIL", item)
    print(f"multi_doc: {sum(1 for q in questions if q.get('difficulty')=='multi_doc')}  "
          f"multi_segment: {sum(1 for q in questions if q.get('difficulty')=='multi_segment')}")
    print(f"lookup_table tagged: {sum(1 for q in questions if 'lookup_table' in (q.get('tags') or []))}  "
          f"probe tagged: {sum(1 for q in questions if 'probe' in (q.get('tags') or []))}")
    print(f"multi-hop distinct-chunk failures: {len(multi_fail)}")
    for item in multi_fail:
        print("  MULTI-FAIL", item)
    print(f"ambiguous spans (>1 chunk): {len(ambiguous)}")
    for qid, span, n in ambiguous[:10]:
        print("  AMBIG", qid, n, span[:60])
    if no_answer_rows:
        print("no-answer vector top1 (topN=20, threshold=0):")
        for row in no_answer_rows:
            print(f"  {row['id']} top1={row['top1Score']} file={row['top1File']} chunk={row['top1Chunk']} "
                  f"hits={row['hitCount']} high={row['high']}")
        hi = [r for r in no_answer_rows if r["high"]
                  and re.match(r"^N(0[6-9]|1[0-9]|20)$", str(r["id"]))]
        print(f"no-answer high(top1>={args.max_noanswer_top1}): {len(hi)}")
    print("RESULT:",
          "PASS" if not miss and not multi_fail and not para_fail and not dup_spans and unique_spans == span_total else "FAIL")


if __name__ == "__main__":
    main()