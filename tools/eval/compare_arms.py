#!/usr/bin/env python3
"""
Compare retrieval-eval arms produced by run_baseline.py and emit the S5 gate table.

Usage:
    python tools/eval/compare_arms.py ^
        --arm A=docs/eval/joint-vector.json ^
        --arm B=docs/eval/joint-hybrid.json ^
        --arm C=docs/eval/joint-hybrid-rerank.json ^
        --arm D=docs/eval/joint-hybrid-degraded.json ^
        --base A --verdict C --degraded D --hybrid B ^
        --markdown docs/eval/joint-g1g2-v1.md

Gate (S5, not relaxable):
  1. verdict arm Recall@5 >= 0.85, or >= base Recall@5 + 0.10
  2. table stratum must stay 1.00
  3. paraphrase stratum >= 0.667
  4. verdict P95 - base P95 <= 1000 ms
  5. degraded arm within 1 question of the hybrid arm and P95 well under 690 ms

This tool only reads arm JSONs; it never calls the API.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
DIFFICULTIES = ("direct", "paraphrase", "table", "multi_doc")


def load(path: str) -> dict[str, Any]:
    p = Path(path)
    if not p.is_absolute():
        p = ROOT / p
    return json.loads(p.read_text(encoding="utf-8"))


def fmt(value: Any, digits: int = 4) -> str:
    if value is None:
        return "-"
    if isinstance(value, float):
        return f"{value:.{digits}f}"
    return str(value)


def duplicate_of(left_arm: dict[str, Any], right_arm: dict[str, Any]) -> bool:
    left = left_arm.get("summary", {})
    right = right_arm.get("summary", {})
    return (left.get("recall_at_5"), left.get("mrr_at_5")) == (
        right.get("recall_at_5"),
        right.get("mrr_at_5"),
    )


def arm_table(arms: dict[str, dict[str, Any]]) -> str:
    order = list(arms)
    head = "| 指标 | " + " | ".join(order) + " |"
    sep = "|---|" + "---:|" * len(order)
    rows: list[str] = []

    def row(label: str, getter) -> str:
        return "| " + label + " | " + " | ".join(fmt(getter(arms[a])) for a in order) + " |"

    rows.append(row("Recall@5", lambda s: s["summary"]["recall_at_5"]))
    rows.append(row("MRR@5", lambda s: s["summary"]["mrr_at_5"]))
    rows.append(row("nDCG@5", lambda s: s["summary"]["ndcg_at_5"]))
    rows.append(row("refusal", lambda s: s["summary"]["correct_refusal_rate"]))
    rows.append(row("P50 ms", lambda s: s["summary"]["latency_ms"]["p50"]))
    rows.append(row("P95 ms", lambda s: round(s["summary"]["latency_ms"]["p95"], 1)))
    return "\n".join([head, sep] + rows)


def stratum_table(arms: dict[str, dict[str, Any]]) -> str:
    order = list(arms)
    head = "| difficulty | " + " | ".join(order) + " |"
    sep = "|---|" + "---:|" * len(order)
    rows: list[str] = []
    for difficulty in DIFFICULTIES:
        cells = []
        for arm in order:
            block = arms[arm]["summary"]["by_difficulty"].get(difficulty) or {}
            cells.append(fmt(block.get("recall_at_5")))
        rows.append(f"| {difficulty} | " + " | ".join(cells) + " |")
    return "\n".join([head, sep] + rows)


def per_question_delta(base: dict[str, Any], target: dict[str, Any]) -> list[dict[str, Any]]:
    b = {q["id"]: q for q in base["results"]}
    t = {q["id"]: q for q in target["results"]}
    out = []
    for qid, left in b.items():
        right = t.get(qid)
        if right is None:
            continue
        if (left.get("passed") != right.get("passed")
                or left.get("first_hit_rank") != right.get("first_hit_rank")):
            out.append({
                "id": qid,
                "difficulty": left.get("difficulty"),
                "base_passed": left.get("passed"),
                "target_passed": right.get("passed"),
                "base_rank": left.get("first_hit_rank"),
                "target_rank": right.get("first_hit_rank"),
            })
    return out


def delta_table(rows: list[dict[str, Any]]) -> str:
    if not rows:
        return "_no change: per-question passed / first_hit_rank identical._"
    head = "| id | difficulty | base | target | rank |"
    sep = "|---|---|---|---|---|"
    body = []
    for r in rows:
        body.append(
            f"| {r['id']} | {r['difficulty']} | {r['base_passed']}({r['base_rank']}) "
            f"| {r['target_passed']}({r['target_rank']}) | {r['base_rank']}->{r['target_rank']} |"
        )
    return "\n".join([head, sep] + body)


def gate(base, verdict, hybrid, degraded):
    checks = []
    b_recall = base["summary"]["recall_at_5"]
    v_recall = verdict["summary"]["recall_at_5"]
    checks.append((
        "gate1 Recall@5",
        v_recall >= 0.85 or v_recall >= b_recall + 0.10,
        f"{v_recall:.2f} vs base {b_recall:.2f} ({(v_recall - b_recall) * 100:+.0f}pp); need >=0.85 or >={b_recall + 0.10:.2f}",
    ))
    table = (verdict["summary"]["by_difficulty"].get("table") or {}).get("recall_at_5")
    checks.append(("gate2 table=1.00", table is not None and table >= 0.9999, fmt(table)))
    para = (verdict["summary"]["by_difficulty"].get("paraphrase") or {}).get("recall_at_5")
    checks.append(("gate3 paraphrase>=0.667", para is not None and para >= 0.6666, fmt(para)))
    delta = verdict["summary"]["latency_ms"]["p95"] - base["summary"]["latency_ms"]["p95"]
    checks.append(("gate4 P95 delta<=1000ms", delta <= 1000, f"{delta:+.0f} ms"))
    if hybrid is not None and degraded is not None:
        h = hybrid["summary"]["recall_at_5"]
        d = degraded["summary"]["recall_at_5"]
        gap = abs(h - d) * 25
        p95 = degraded["summary"]["latency_ms"]["p95"]
        checks.append((
            "gate5 degraded~hybrid",
            gap <= 1.0 and p95 < 400,
            f"recall gap {gap:.1f} questions (need <=1); degraded P95 {p95:.0f} ms (need well under 690)",
        ))
    return checks


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--arm", action="append", default=[], metavar="NAME=PATH")
    parser.add_argument("--base", default="A")
    parser.add_argument("--verdict", default="C")
    parser.add_argument("--degraded", default="D")
    parser.add_argument("--hybrid", default="B")
    parser.add_argument("--markdown", default=None)
    args = parser.parse_args()

    arms = {}
    for spec in args.arm:
        name, _, path = spec.partition("=")
        arms[name] = load(path)
    if args.base not in arms or args.verdict not in arms:
        raise SystemExit(f"need arms {args.base} and {args.verdict}; got {list(arms)}")

    # B and the degraded arm are *expected* to match; only flag other pairs.
    expected_pairs = {frozenset((args.hybrid, args.degraded))}
    order = list(arms)
    for i, left in enumerate(order):
        for right in order[i + 1:]:
            if frozenset((left, right)) in expected_pairs:
                continue
            if duplicate_of(arms[left], arms[right]):
                print(f"WARN: {left} and {right} share Recall/MRR - a config may not have applied")

    checks = gate(arms[args.base], arms[args.verdict],
                  arms.get(args.hybrid), arms.get(args.degraded))

    lines = ["## Four-arm comparison", "", arm_table(arms), "",
             "## Stratified Recall@5", "", stratum_table(arms), ""]
    lines += ["## Per-question delta (" + args.base + " -> " + args.verdict + ")", "",
              delta_table(per_question_delta(arms[args.base], arms[args.verdict])), ""]
    lines += ["## Gate", "", "| check | result | evidence |", "|---|---|---|"]
    for name, ok, evidence in checks:
        lines.append(f"| {name} | **{'PASS' if ok else 'FAIL'}** | {evidence} |")
    verdict_line = "PASS" if all(c[1] for c in checks) else "FAIL"
    lines += ["", f"**Overall: {verdict_line}** (verdict arm {args.verdict}, base arm {args.base})", ""]

    text = "\n".join(lines)
    print(text)
    if args.markdown:
        out = Path(args.markdown)
        if not out.is_absolute():
            out = ROOT / out
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(text, encoding="utf-8")
        print(f"written={out}")


if __name__ == "__main__":
    main()
