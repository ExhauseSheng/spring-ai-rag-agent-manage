#!/usr/bin/env python3
"""B1-A 宽松召回口径（recall@5_loose）：命中 chunk ∪ 同文档 seq±radius 邻接。

口径（与方案 §4.1 写死，Java 侧不参与、只读 DB 权威 chunk）：
  1. 取接口 top5 hits（顺序即 rank 1..5）；
  2. 每个 hit 取 doc_id 相同的 chunks，seq ∈ [hit.seq-radius, hit.seq+radius]，**不跨文档**，
     只取库内现存行，按 seq 升序拼接；
  3. span 命中 = span in 该拼接文本；match_mode=any 任一 span 命中，all 全部命中；
  4. nDCG 与严格口径同公式（同一 span 只在首次命中的 rank 计分）。

**只读**：连接隔离库、只跑 SELECT；不写 MySQL、不碰 Milvus。
评测/基线专用；聊天问答路径不带邻居（不给 prompt 加成本）。
"""
from __future__ import annotations

import math
from typing import Any, Iterable

MAX_RADIUS = 5
DEFAULT_RADIUS = 3
# 红线的可执行化：这些库名一律拒绝连接（只读也不行）
FORBIDDEN_EXACT = ("spring_ai_rag_agent_manage",)
FORBIDDEN_PREFIX = ("b3rev_",)
FORBIDDEN_SUFFIX = ("_ab_trainer",)
# spring_ai_rag_agent_manage 只允许这两个隔离后缀
ALLOWED_PROD_SUFFIX = ("_test", "_e2e")


class LooseError(Exception):
    """可预期错误：打印人话，退出码 2。"""


def assert_isolated_db(name: str | None) -> str:
    """拒绝线上/带教/证据库；只允许隔离库（如 b1a_1226）。

    裸名 `spring_ai_rag_agent_manage` 与 `*_ab_trainer`、`b3rev_*` 一律拒绝；
    `spring_ai_rag_agent_manage` 前缀只放行 `_test` / `_e2e` 两个隔离后缀。
    """
    if name is None or not str(name).strip():
        raise LooseError("未指定 --db-name：宽松口径需要只读连接**隔离库**（如 b1a_1226）")
    low = str(name).strip().lower()
    for prod in FORBIDDEN_EXACT:
        if low == prod:
            raise LooseError(f"拒绝连接线上库：{name}（红线：只允许隔离副本库）")
        if low.startswith(prod):
            tail = low[len(prod):]
            if tail not in ALLOWED_PROD_SUFFIX:
                raise LooseError(
                    f"拒绝连接非隔离库：{name}（只允许 {prod}_test / {prod}_e2e 或独立副本库）")
    for prefix in FORBIDDEN_PREFIX:
        if low.startswith(prefix):
            raise LooseError(f"拒绝连接带教/证据库：{name}（红线：b3rev_* 禁连）")
    for suffix in FORBIDDEN_SUFFIX:
        if low.endswith(suffix):
            raise LooseError(f"拒绝连接带教库：{name}（红线：*_ab_trainer 禁连）")
    return str(name).strip()


def connect(host: str, port: int, user: str, password: str, database: str):
    """只读连接：库名断言 + 口令必填 + READ ONLY session（调用方负责 close）。

    口令必须显式传入（--db-password 或 EVAL_DB_PASSWORD），**不做 root 兜底**；
    连接后立刻 `SET SESSION TRANSACTION READ ONLY`，任何写语句都会被 MySQL 拒绝。
    """
    database = assert_isolated_db(database)
    if password is None or str(password) == "":
        raise LooseError(
            "缺少隔离库口令：请用 --db-password 或环境变量 EVAL_DB_PASSWORD 传入（不兜底 root）")
    try:
        import pymysql  # 延迟导入：--loose-radius 0 时不需要 DB
    except ImportError as exc:  # pragma: no cover - 环境相关
        raise LooseError(f"缺少 pymysql（宽松口径需要只读访问 MySQL）：{exc}") from None
    try:
        conn = pymysql.connect(host=host, port=port, user=user, password=password,
                               database=database, charset="utf8mb4", autocommit=True)
    except Exception as exc:  # noqa: BLE001
        raise LooseError(f"连接隔离库失败 {host}:{port}/{database}：{exc}") from None
    try:
        with conn.cursor() as cur:
            cur.execute("SET SESSION TRANSACTION READ ONLY")
    except Exception as exc:  # noqa: BLE001
        conn.close()
        raise LooseError(f"设置只读会话失败（{database}）：{exc}") from None
    return conn


def check_radius(radius: int) -> int:
    if radius < 0 or radius > MAX_RADIUS:
        raise LooseError(f"--loose-radius 必须在 0..{MAX_RADIUS} 之间（收到 {radius}）")
    return radius


def neighbor_text(conn, cache: dict[tuple[str, int, int], str], doc_id: str, seq: int,
                  radius: int) -> str:
    """同文档 seq±radius 的拼接文本（按 seq 升序；不含跨文档行）。"""
    key = (str(doc_id), int(seq), int(radius))
    if key in cache:
        return cache[key]
    low = max(1, int(seq) - radius)
    high = int(seq) + radius
    with conn.cursor() as cur:
        cur.execute(
            "SELECT seq, content FROM document_chunk WHERE doc_id = %s AND seq BETWEEN %s AND %s "
            "ORDER BY seq", (int(doc_id), low, high))
        rows = cur.fetchall()
    text = "\n".join("" if row[1] is None else str(row[1]) for row in rows)
    cache[key] = text
    return text


def loose_contents(conn, hits: Iterable[dict[str, Any]], radius: int,
                   cache: dict[tuple[str, int, int], str] | None = None) -> list[str]:
    """每个 rank 的宽松内容（radius=0 → 退化为命中自身 content，与严格同口径）。"""
    cache = {} if cache is None else cache
    out: list[str] = []
    for hit in list(hits)[:5]:
        if radius <= 0:
            out.append(str(hit.get("content") or ""))
            continue
        doc_id = hit.get("docId")
        seq = hit.get("chunkSeq")
        if doc_id in (None, "") or seq is None:
            out.append(str(hit.get("content") or ""))
            continue
        out.append(neighbor_text(conn, cache, str(doc_id), int(seq), radius))
    return out


def hit_spans_by_rank(contents: list[str], spans: list[str]) -> dict[int, list[str]]:
    return {
        rank: [span for span in spans if span in content]
        for rank, content in enumerate(contents, start=1)
    }


def evaluate(spans: list[str], contents: list[str], mode: str) -> dict[str, Any]:
    """与 run_baseline.evaluate_answer 同口径，只是内容来源换成 neighbors。"""
    rank_to_spans = hit_spans_by_rank(contents, spans)
    hit_spans = {span for found in rank_to_spans.values() for span in found}
    required = set(spans)
    passed = False
    if spans:
        passed = hit_spans == required if str(mode).lower() == "all" else bool(hit_spans)
    first_rank = next((rank for rank, found in rank_to_spans.items() if found), None)
    return {
        "loose_passed": passed,
        "loose_hit_spans": sorted(hit_spans),
        "loose_missed_spans": sorted(required - hit_spans),
        "loose_first_hit_rank": first_rank,
    }


def ndcg(contents: list[str], spans: list[str], mode: str) -> float:
    """nDCG@5（同一 span 只在首次命中的 rank 计一次分；与严格口径同公式）。"""
    if not spans:
        return 0.0
    unique_spans = list(dict.fromkeys(spans))
    seen: set[str] = set()
    dcg = 0.0
    for rank, content in enumerate(contents[:5], start=1):
        first_hits = 0
        for span in unique_spans:
            if span not in seen and span in content:
                seen.add(span)
                first_hits += 1
        dcg += first_hits / math.log2(rank + 1)
    ideal_count = len(unique_spans) if str(mode).lower() == "all" else 1
    ideal_hits = min(ideal_count, 5)
    idcg = sum(1.0 / math.log2(rank + 1) for rank in range(1, ideal_hits + 1))
    return min(dcg / idcg, 1.0) if idcg else 0.0