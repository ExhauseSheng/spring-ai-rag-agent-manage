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
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
loose_from_context = False
sys.path.insert(0, str(Path(__file__).resolve().parent))

import loose  # noqa: E402  (同目录；只读 DB 的 ±radius 邻接口径)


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


def require_context_enabled(context_enabled, question_id: str) -> None:
    """P1-2：v4 loose 口径必须真的启用了 context（否则 loose 会静默退化成 strict）。"""
    if not context_enabled:
        print(f"错误：题 {question_id} 返回 contextEnabled=false —— v4 loose 口径要求 "
              "app.retrieval.context.enabled=true；拒绝把 strict 当 loose", file=sys.stderr)
        sys.exit(2)


def loose_contents_for(hits, conn, radius: int, cache):
    """loose 内容来源：优先用产品 contextText（单一来源，不连 DB）；否则 legacy DB 邻接。"""
    top = list(hits)[:5]
    if not top:
        return []
    if all("contextText" in h for h in top):
        global loose_from_context
        loose_from_context = True
        return [str(h.get("contextText") or "") for h in top]
    if conn is None:
        raise SystemExit(
            "错误：命中没有 contextText（context.enabled=false？）且未提供 --db-name；"
            "v4 基线需要 context on，legacy v3 才走 DB 邻接口径")
    return loose.loose_contents(conn, hits, radius, cache)


def group_counts(answer_rows):
    """按难度分组通过数（多跳 = multi_doc + multi_segment）。"""
    groups = {"multihop": [0, 0], "direct": [0, 0], "paraphrase": [0, 0]}
    for row in answer_rows:
        difficulty = str(row.get("difficulty"))
        key = "multihop" if difficulty in ("multi_doc", "multi_segment") else difficulty
        if key in groups:
            groups[key][1] += 1
            if row.get("passed"):
                groups[key][0] += 1
    return {k: {"passed": v[0], "count": v[1]} for k, v in groups.items()}


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default="http://localhost:8089")
    parser.add_argument("--golden", default="docs/eval/golden-set-v1.json")
    parser.add_argument("--out", default="docs/eval/baseline-vector-v1.json")
    parser.add_argument("--username", default=None,
                        help="管理员用户名；默认取 RAG_ADMIN_USER，兜底 admin")
    parser.add_argument("--password", default=None,
                        help="管理员密码；必须用 --password 或环境变量 RAG_ADMIN_PASSWORD 传入，"
                             "脚本不内置默认口令")
    parser.add_argument("--system", default="P0 vector-only",
                        help="system label recorded in the summary (e.g. 'P0 vector-only', 'G1 hybrid')")
    parser.add_argument("--mode", choices=["vector", "hybrid"], default=None,
                        help="声明本次实际检索模式；与响应实测 retrievalMode 不一致则报错退出"
                             "（A2-b：不再只当标签写）")
    parser.add_argument("--rerank", choices=["true", "false"], default=None,
                        help="声明本次 rerank 是否实际生效；与响应 rerankApplied 不一致则报错退出")
    parser.add_argument("--collection", default=None,
                        help="索引集合名标签（仅记录，不参与探针校验）")
    parser.add_argument("--db-label", default=None,
                        help="physical database label recorded in summary.profile; "
                             "defaults to env EVAL_DB_LABEL, else a clear unknown marker")
    parser.add_argument("--dataset-label", default=None,
                        help="dataset name recorded in summary.dataset; defaults to golden['dataset']")
    parser.add_argument("--multihop", choices=["on", "off"], default="off",
                        help="声明多跳分解开关（B1-B）；on 时 summary 记录 decomposed_count")
    parser.add_argument("--table-route", choices=["on", "off"], default="off",
                        help="声明查表题路由开关（B1-A）；on 时允许逐题混合模式："
                             "tableRouteApplied=true 的题可为 hybrid，或回退 vector（tableRouteFallback）")
    parser.add_argument("--loose-radius", type=int, default=loose.DEFAULT_RADIUS,
                        help=f"宽松口径邻接半径（0=关闭；默认 {loose.DEFAULT_RADIUS}；±5 仅对照）")
    parser.add_argument("--db-host", default="127.0.0.1", help="只读隔离库 host（宽松口径用）")
    parser.add_argument("--db-port", type=int, default=3306)
    parser.add_argument("--db-user", default="root")
    parser.add_argument("--db-password", default=None,
                        help="只读隔离库口令；默认取环境变量 EVAL_DB_PASSWORD，兜底 root")
    parser.add_argument("--db-name", default=None,
                        help="隔离库名（宽松口径必需，如 b1a_1226）；只读 SELECT document_chunk")
    args = parser.parse_args()

    golden_path = Path(args.golden)
    if not golden_path.is_absolute():
        golden_path = ROOT / golden_path
    golden = json.loads(golden_path.read_text(encoding="utf-8"))
    questions = golden["questions"]

    username = args.username or os.environ.get("RAG_ADMIN_USER") or "admin"
    password = args.password or os.environ.get("RAG_ADMIN_PASSWORD")
    if not password:
        print("错误：缺少管理员密码：请用 --password 或环境变量 RAG_ADMIN_PASSWORD 传入",
              file=sys.stderr)
        raise SystemExit(2)
    login_status, login_body = post_json(args.base_url.rstrip("/") + "/api/auth/login", {
        "username": username,
        "password": password,
        "captchaId": "eval",
        "captchaCode": "eval",
    }, "")
    if login_status != 200 or login_body.get("code") != 0:
        raise SystemExit(f"admin login failed: HTTP {login_status} body={login_body}")
    token = str(login_body["data"]["token"])

    loose_radius = loose.check_radius(args.loose_radius)
    route_declared = args.table_route == "on"
    db_conn = None
    neighbor_cache: dict[tuple[str, int, int], str] = {}
    if loose_radius > 0 and args.db_name:
        db_conn = loose.connect(args.db_host, args.db_port, args.db_user,
                                args.db_password or os.environ.get("EVAL_DB_PASSWORD"),
                                args.db_name)

    results: list[dict[str, Any]] = []
    answer_rows: list[dict[str, Any]] = []
    no_answer_rows: list[dict[str, Any]] = []
    latencies: list[int] = []
    effective_rows: list[dict[str, Any]] = []

    for question in questions:
        url = args.base_url.rstrip("/") + f"/api/knowledge-bases/{question['kb_id']}/recall-test"
        payload = {"question": question["question"]}
        started = time.perf_counter_ns()
        status, body = post_json(url, payload, token)
        latency_ms = round((time.perf_counter_ns() - started) / 1_000_000)
        latencies.append(latency_ms)

        if status != 200 or body.get("code") != 0:
            raise SystemExit(
                f"错误：题 {question['id']} 检索失败 HTTP {status} "
                f"code={body.get('code')} message={body.get('message') or body.get('raw')}；"
                "基线必须由全部成功的结果生成")
        else:
            data = body.get("data") or {}
            actual_mode = data.get("retrievalMode")
            top_n = data.get("topN")
            threshold = data.get("threshold")
            rerank_applied = data.get("rerankApplied")
            if actual_mode is None or top_n is None or threshold is None or rerank_applied is None:
                raise SystemExit(
                    f"错误：题 {question['id']} 响应缺少实测参数"
                    "（retrievalMode/topN/threshold/rerankApplied），无法保证实验真实性")
            actual_mode = str(actual_mode).strip().lower()
            if actual_mode not in ("vector", "hybrid"):
                raise SystemExit(
                    f"错误：题 {question['id']} 实测 retrievalMode={actual_mode} 非法"
                    "（只接受 vector/hybrid）")
            # B1-A 查表题路由：路由题允许逐题混合模式（hybrid 或回退 vector），非路由题仍须等于声明模式
            decomposed = bool(data.get("decomposed"))
            route_applied = bool(data.get("tableRouteApplied"))
            route_fallback = bool(data.get("tableRouteFallback"))
            if route_applied:
                if not route_declared:
                    raise SystemExit(
                        f"错误：题 {question['id']} 命中表题路由（tableRouteApplied=true），"
                        "但本次未声明 --table-route on —— 实验设置不一致，拒绝生成基线")
                if route_fallback and actual_mode != "vector":
                    raise SystemExit(
                        f"错误：题 {question['id']} tableRouteFallback=true 但实测 mode={actual_mode}"
                        "（回退应落到 vector）")
                if not route_fallback and actual_mode != "hybrid":
                    raise SystemExit(
                        f"错误：题 {question['id']} tableRouteApplied=true 且未回退，"
                        f"但实测 mode={actual_mode}（路由题应走 hybrid）")
                if route_fallback and args.mode == "hybrid":
                    raise SystemExit(
                        f"错误：题 {question['id']} 声明 hybrid 但表题回退为 vector"
                        "（v2 集合不可用？请先修正环境）")
            elif decomposed and args.multihop == "on" and actual_mode == "hybrid":
                # B1-B 子路 hybrid 实验臂：已分解题的子路走 hybrid，合并后的实测模式即 HYBRID
                pass
            elif args.mode and actual_mode != args.mode:
                raise SystemExit(
                    f"错误：题 {question['id']} 实测 retrievalMode={actual_mode}，"
                    f"但声明 --mode={args.mode}（路由题以外的题必须等于声明模式）")
            declared_rerank = None if args.rerank is None else args.rerank == "true"
            if declared_rerank is not None and bool(rerank_applied) != declared_rerank:
                raise SystemExit(
                    f"错误：题 {question['id']} 实测 rerankApplied={bool(rerank_applied)}，"
                    f"但声明 --rerank={args.rerank}（侧车不可用/熔断？）")
            effective_rows.append({
                "id": question["id"],
                "kb_id": str(question["kb_id"]),
                "retrieval_mode": actual_mode,
                "mode_degraded": bool(data.get("modeDegraded")),
                "top_n": int(top_n),
                "threshold": float(threshold),
                "rerank_applied": bool(rerank_applied),
                "table_route_applied": route_applied,
                "table_route_fallback": route_fallback,
                "decomposed": decomposed,
            })
            hits = data.get("hits") or []
            evaluation = evaluate_answer(question, hits)
            row = {
                "id": question["id"],
                "difficulty": question["difficulty"],
                "kb_id": str(question["kb_id"]),
                "kb_name": question.get("kb_name"),
                "question": question["question"],
                "http_status": status,
                "effective_top_n": int(top_n),
                "effective_threshold": float(threshold),
                "retrieval_mode": actual_mode,
                "mode_degraded": bool(data.get("modeDegraded")),
                "rerank_applied": bool(rerank_applied),
                "reranked_count": int(data.get("rerankedCount") or 0),
                "tail_truncated": data.get("tailTruncated", 0),
                "latency_ms": latency_ms,
                "hits": compact_hits(hits),
            "decomposed": bool(data.get("decomposed")),
            "subQueryCount": int(data.get("subQueryCount") or 0),
            "mergeStrategy": data.get("mergeStrategy"),
            "decompFallback": data.get("decompFallback"),
            "context_chars": sum(int(h.get("contextChars") or 0) for h in hits),
            "context_truncated": any(bool(h.get("contextTruncated")) for h in hits),
                **evaluation,
                "ndcg_at_5": ndcg_at_5(hits, evaluation["expected_spans"], evaluation["mode"]),
                "table_route_applied": route_applied,
                "table_route_fallback": route_fallback,
            }
            if loose_radius > 0 and evaluation["expected_spans"]:
                require_context_enabled(bool(data.get("contextEnabled")), question["id"])
                contents = loose_contents_for(hits, db_conn, loose_radius, neighbor_cache)
                loose_eval = loose.evaluate(evaluation["expected_spans"], contents, evaluation["mode"])
                row["loose_passed"] = loose_eval["loose_passed"]
                row["loose_first_hit_rank"] = loose_eval["loose_first_hit_rank"]
                row["loose_ndcg_at_5"] = loose.ndcg(contents, evaluation["expected_spans"],
                                                    evaluation["mode"])

        results.append(row)
        if question["difficulty"] == "no_answer":
            no_answer_rows.append(row)
        else:
            answer_rows.append(row)

    if db_conn is not None:
        db_conn.close()

    if not effective_rows:
        raise SystemExit("错误：没有任何有效的实测参数，无法生成基线")
    modes = {row["retrieval_mode"] for row in effective_rows}
    # B1-A：路由声明下允许逐题混合模式（routed=hybrid/回退 vector），只对非路由题做唯一性校验
    plain_rows = [row for row in effective_rows
                  if not row.get("table_route_applied") and not row.get("decomposed")] \
        if route_declared else effective_rows
    if route_declared:
        if not plain_rows:
            raise SystemExit("错误：--table-route on 但没有任何非路由题，无法确定基线 mode")
        plain_modes = {row["retrieval_mode"] for row in plain_rows}
        if len(plain_modes) != 1:
            raise SystemExit(
                f"错误：非路由题实测 retrievalMode 出现多值 {sorted(plain_modes)}；"
                "路由只允许改变命中题的检索路径")
        resolved_mode = next(iter(plain_modes))
        if args.mode and resolved_mode != args.mode:
            raise SystemExit(
                f"错误：非路由题实测 mode={resolved_mode}，但声明 --mode={args.mode}")
    else:
        if len(modes) != 1:
            raise SystemExit(
                f"错误：实测 retrievalMode 出现多值 {sorted(modes)}；"
                "单次基线必须是同一实验（若开路由请用 --table-route on 声明）")
        resolved_mode = next(iter(modes))
    rerank_values = {row["rerank_applied"] for row in plain_rows}
    if len(rerank_values) != 1:
        raise SystemExit(
            f"错误：实测 rerankApplied 出现多值 {sorted(rerank_values)}；"
            "单次基线必须 rerank 全开或全关，否则会产出 0.8 这类无法判定的比例")
    rerank_ratio = 1.0 if rerank_values == {True} else 0.0
    degraded_ratio = sum(1 for row in effective_rows if row["mode_degraded"]) / len(effective_rows)
    decomposed_count = sum(1 for row in effective_rows if row.get("decomposed"))
    table_route_applied_count = sum(1 for row in effective_rows if row.get("table_route_applied"))
    table_route_fallback_count = sum(1 for row in effective_rows if row.get("table_route_fallback"))
    if route_declared and table_route_applied_count == 0:
        print("WARN: --table-route on 但没有任何题命中路由（applied=0）："
              "确认题库里有表题、服务端 table-route 开关已开、规则未被改窄",
              file=sys.stderr)
    by_kb_eff: dict[str, dict[str, Any]] = {}
    for row in effective_rows:
        bucket = by_kb_eff.setdefault(row["kb_id"], {
            "question_count": 0, "_top_n": set(), "_threshold": set(),
            "_modes": set(), "_rerank": 0, "_degraded": 0,
        })
        bucket["question_count"] += 1
        bucket["_top_n"].add(row["top_n"])
        bucket["_threshold"].add(round(row["threshold"], 9))
        if not (route_declared and (row.get("table_route_applied") or row.get("decomposed"))):
            bucket["_modes"].add(row["retrieval_mode"])
        bucket["_rerank"] += 1 if row["rerank_applied"] else 0
        bucket["_degraded"] += 1 if row["mode_degraded"] else 0
    for kb, bucket in by_kb_eff.items():
        if not bucket["_modes"]:
            # 整库只有路由题（理论上不会）→ 回落声明模式，避免 next(iter()) 炸
            bucket["_modes"].add(resolved_mode)
        if len(bucket["_top_n"]) != 1 or len(bucket["_threshold"]) != 1 or len(bucket["_modes"]) != 1:
            raise SystemExit(
                f"错误：kb={kb} 内实测 top_n/threshold/mode 不唯一："
                f"top_n={sorted(bucket['_top_n'])} threshold={sorted(bucket['_threshold'])} "
                f"mode={sorted(bucket['_modes'])}；同一库必须是同一配置")
        bucket["top_n"] = next(iter(bucket["_top_n"]))
        bucket["threshold"] = next(iter(bucket["_threshold"]))
        bucket["retrieval_mode"] = next(iter(bucket["_modes"]))
        bucket["rerank_applied_ratio"] = bucket["_rerank"] / bucket["question_count"]
        bucket["mode_degraded_ratio"] = bucket["_degraded"] / bucket["question_count"]
        for key in ("_top_n", "_threshold", "_modes", "_rerank", "_degraded"):
            del bucket[key]
    probe_kb = str(questions[0]["kb_id"])
    if probe_kb not in by_kb_eff:
        raise SystemExit(f"错误：题库第一题所属 kb={probe_kb} 没有实测参数")
    probe = by_kb_eff[probe_kb]
    effective = {
        "probe_kb_id": probe_kb,
        "retrieval_mode": resolved_mode,
        "rerank_applied_ratio": round(rerank_ratio, 9),
        "mode_degraded_ratio": round(degraded_ratio, 9),
        "effective_top_n": probe["top_n"],
        "effective_threshold": probe["threshold"],
        "by_kb": by_kb_eff,
    }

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

    # B1-A 宽松口径（±radius 邻接；只做诊断，不参与门禁 PASS/FAIL）
    loose_rows = [row for row in answer_rows if "loose_passed" in row]
    recall_loose = (sum(1 for row in loose_rows if row["loose_passed"]) / answer_count) \
        if loose_rows and answer_count else None
    ndcg_loose = (sum(float(row.get("loose_ndcg_at_5") or 0.0) for row in loose_rows) / answer_count) \
        if loose_rows and answer_count else None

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
        "retrieval_mode": resolved_mode,
        "collection": args.collection,
        "collection_note": "label only; not probe-verified",
        "recall_api": "POST /api/knowledge-bases/{kbId}/recall-test",
        "profile": f"database={db_label}",
        "base_url": args.base_url,
        "question_count": len(questions),
        "answer_question_count": answer_count,
        "no_answer_question_count": no_answer_count,
        "recall_at_5": recall,
        "mrr_at_5": mrr,
        "ndcg_at_5": ndcg,
        "correct_refusal_rate": correct_refusal,
        "passed_count": sum(1 for r in results if r.get("passed")),
        # B1-A：宽松口径（loose_radius>0 才有值；只做诊断，gate 不据此判定 PASS/FAIL）
        "loose_radius": loose_radius,
        "recall_at_5_loose": recall_loose,
        "loose_passed_count": sum(1 for r in loose_rows if r["loose_passed"]),
        "loose_ndcg_at_5": ndcg_loose,
        "table_route": args.table_route,
        "multihop": args.multihop,
        "decomposed_count": decomposed_count,
        "loose_source": "context" if loose_from_context else ("db" if loose_radius > 0 else None),
        "context_enabled": loose_from_context,
        "group_counts": group_counts(answer_rows),
        "table_route_applied_count": table_route_applied_count,
        "table_route_fallback_count": table_route_fallback_count,
        "retrieval_mode_mixed": bool(route_declared and table_route_applied_count > 0),
        "effective": effective,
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
