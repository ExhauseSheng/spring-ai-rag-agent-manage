#!/usr/bin/env python3
"""
重算 docs/eval/*.json 里的 nDCG@5（P1.1-S17 口径修正）。

旧口径：top5 中每个「含任一 expected span」的 rank 都加 1/log2(rank+1)，
同一 span 因切分重叠出现在多条 chunk 时会被重复计分，单题 nDCG 可 > 1
（实测 MKB-01 5 条同 span 旧值 2.9485）。

新口径（与 tools/eval/run_baseline.py、EvalMetrics.scoreCase 一致）：
    同一 span 只在它首次出现的 rank 计一次：
    DCG  = Σ_rank (该 rank 首次命中的 span 个数) / log2(rank + 1)
    IDCG = Σ_{j=1..min(|spans|,5)} 1/log2(j+1)   (mode=all)
         = 1                                      (mode=any)
    nDCG = min(DCG / IDCG, 1.0)

用法：
    python tools/eval/recompute_ndcg.py            # 就地写回
    python tools/eval/recompute_ndcg.py --dry-run  # 只打印对照表
只改 nDCG 相关字段（per-question ndcg_at_5 / summary.ndcg_at_5 /
summary.by_difficulty.*.ndcg_at_5），其余数字与结构原样保留。
"""
from __future__ import annotations

import argparse
import json
import math
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def ndcg_at_5(hits: list[dict], spans: list[str], mode: str) -> float:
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


def is_scored_question(row: dict) -> bool:
    """唯一的「该行是否参与 nDCG」判定（S17 尾巴:重算与 summary 必须同源）。

    参与条件：答案题（difficulty != no_answer）**且**带非空 expected_spans。
    无 span 的行（no_answer / 检索失败 / 空 span）既不重算单题 nDCG，也不进入
    summary 分母——避免「无 span 的答案题保留旧值却计入 summary」的污染。
    """
    return row.get("difficulty") != "no_answer" and bool(row.get("expected_spans"))


def recompute_file(path: Path, dry_run: bool) -> tuple[float, float, list[str]] | None:
    raw = path.read_text(encoding="utf-8")
    data = json.loads(raw)
    results = data.get("results")
    summary = data.get("summary")
    if not isinstance(results, list) or not isinstance(summary, dict):
        return None  # golden-set 等非结果文件跳过

    old_summary = float(summary.get("ndcg_at_5") or 0.0)
    affected: list[str] = []
    for row in results:
        if not isinstance(row, dict) or not is_scored_question(row):
            # 无 span / no_answer / 检索失败行：不臆造，保持原样
            continue
        spans = [str(s) for s in row["expected_spans"]]
        mode = str(row.get("mode") or "any")
        old = row.get("ndcg_at_5")
        new = ndcg_at_5(row.get("hits") or [], spans, mode)
        row["ndcg_at_5"] = new
        if old is None or abs(float(old) - new) > 1e-12:
            affected.append(f"{row.get('id')}({old}→{new:.6f})")

    answer_rows = [r for r in results if isinstance(r, dict) and is_scored_question(r)]
    new_summary = (
        sum(float(r.get("ndcg_at_5") or 0.0) for r in answer_rows) / len(answer_rows)
        if answer_rows
        else 0.0
    )
    summary["ndcg_at_5"] = new_summary

    by_diff = summary.get("by_difficulty")
    if isinstance(by_diff, dict):
        for difficulty, group in by_diff.items():
            if difficulty == "no_answer" or not isinstance(group, dict):
                continue
            rows = [r for r in answer_rows if r.get("difficulty") == difficulty]
            if rows:
                group["ndcg_at_5"] = sum(float(r.get("ndcg_at_5") or 0.0) for r in rows) / len(rows)

    if not dry_run:
        rendered = json.dumps(data, ensure_ascii=False, indent=2) + "\n"
        # 防御：格式必须与原文件逐字节一致（只允许 ndcg 数值行变化），否则拒绝写回
        if json.dumps(json.loads(raw), ensure_ascii=False, indent=2) + "\n" != raw:
            raise SystemExit(f"拒绝写回（原文件格式化与 json.dumps 不一致）：{path}")
        path.write_text(rendered, encoding="utf-8")

    return old_summary, new_summary, affected


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--dir", default="docs/eval")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    base = Path(args.dir)
    if not base.is_absolute():
        base = ROOT / base
    print(f"{'file':32} {'old summary':>12} {'new summary':>12}  affected questions")
    for path in sorted(base.glob("*.json")):
        outcome = recompute_file(path, args.dry_run)
        if outcome is None:
            continue
        old, new, affected = outcome
        marker = "" if abs(old - new) < 1e-12 else " *"
        print(f"{path.name:32} {old:12.6f} {new:12.6f}  {', '.join(affected) or '-'}{marker}")
    if args.dry_run:
        print("(dry-run：未写回)")


if __name__ == "__main__":
    main()