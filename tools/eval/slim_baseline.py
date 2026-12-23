#!/usr/bin/env python3
"""把 run_baseline.py 的全量基线瘦身为门禁判定所需字段。

全量基线含每题 question / hits[].content（知识库原文）/ kb_name / expected_spans，
入库会把业务文档固化为仓库内容。门禁实际只判定：
  summary: passed_count / recall_at_5 / mrr_at_5 / ndcg_at_5
  results: id / passed / ndcg_at_5

用法：
    python tools/eval/slim_baseline.py \
        --in target/gate-baseline-full.json \
        --out docs/eval/gate-baseline-v2.json

瘦身版仍保留 dataset/system/retrieval_mode/题数等非敏感元数据
（retrieval_mode 用于门禁默认检索模式），目标 ≤30KB。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
MAX_BYTES = 30 * 1024


class SlimError(Exception):
    """可预期错误：打印人话，退出码 2。"""


def resolve(path_arg: str) -> Path:
    path = Path(path_arg)
    return path if path.is_absolute() else ROOT / path


def load_source(path: Path) -> dict[str, Any]:
    if not path.exists():
        raise SlimError(f"全量基线不存在：{path}")
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        raise SlimError(
            f"全量基线不是合法 JSON：{path}（第 {exc.lineno} 行第 {exc.colno} 列：{exc.msg}）"
        ) from None
    if not isinstance(data, dict):
        raise SlimError(f"全量基线顶层必须是 JSON 对象：{path}")
    summary = data.get("summary")
    if not isinstance(summary, dict):
        raise SlimError(f"全量基线缺少 summary 对象：{path}")
    for field in ("recall_at_5", "mrr_at_5", "ndcg_at_5", "answer_question_count"):
        if not isinstance(summary.get(field), (int, float)):
            raise SlimError(f"全量基线 summary.{field} 缺失或非数字：{path}")
    effective = summary.get("effective")
    if not isinstance(effective, dict):
        raise SlimError(
            f"全量基线缺少 summary.effective（A2-b 实验参数段）：{path}；"
            "请用新版 run_baseline.py 重新生成")
    for field in ("probe_kb_id", "retrieval_mode", "rerank_applied_ratio",
                  "effective_top_n", "effective_threshold"):
        if effective.get(field) is None:
            raise SlimError(f"全量基线 summary.effective.{field} 缺失：{path}")
    results = data.get("results")
    if not isinstance(results, list) or not results:
        raise SlimError(f"全量基线缺少非空 results[]：{path}")
    return data


def slim(data: dict[str, Any]) -> dict[str, Any]:
    summary = data["summary"]
    rows = data["results"]
    slim_rows: list[dict[str, Any]] = []
    seen: set[str] = set()
    passed_count = 0
    ndcg_values: list[float] = []
    mrr_sum = 0.0
    for index, row in enumerate(rows, start=1):
        if not isinstance(row, dict):
            raise SlimError(f"results[{index}] 不是对象")
        qid = row.get("id")
        if qid is None or str(qid).strip() == "":
            raise SlimError(f"results[{index}] 缺少 id")
        key = str(qid)
        if key in seen:
            raise SlimError(f"results 中 id 重复：{key}")
        seen.add(key)
        if not isinstance(row.get("passed"), bool):
            raise SlimError(f"题 {key} 缺少布尔 passed（基线可能含检索失败行，请重新生成）")
        ndcg = row.get("ndcg_at_5")
        if not isinstance(ndcg, (int, float)):
            raise SlimError(
                f"题 {key} 的 ndcg_at_5 缺失或非数字（单题退化守卫会被静默关掉）；"
                "请用新版 run_baseline.py 重新生成")
        if row["passed"]:
            passed_count += 1
        ndcg_values.append(float(ndcg))
        if str(row.get("difficulty")) != "no_answer":
            rank = row.get("first_hit_rank")
            if isinstance(rank, (int, float)) and rank > 0:
                mrr_sum += 1.0 / float(rank)
        slim_rows.append({"id": key, "passed": row["passed"], "ndcg_at_5": float(ndcg)})

    canonical_results = json.dumps(slim_rows, ensure_ascii=False, sort_keys=True,
                                   separators=(",", ":"), allow_nan=False)
    results_sha256 = hashlib.sha256(canonical_results.encode("utf-8")).hexdigest()
    slim_summary: dict[str, Any] = {
        "dataset": summary.get("dataset"),
        "system": summary.get("system"),
        "retrieval_mode": summary.get("retrieval_mode"),
        "effective": summary.get("effective"),
        "question_count": len(slim_rows),
        "answer_question_count": summary.get("answer_question_count"),
        "no_answer_question_count": summary.get("no_answer_question_count"),
        "passed_count": passed_count,
        "recall_at_5": float(summary["recall_at_5"]),
        "mrr_at_5": float(summary["mrr_at_5"]),
        "ndcg_at_5": float(summary["ndcg_at_5"]),
        "ndcg_sum": sum(ndcg_values),
        "mrr_sum": mrr_sum,
        "results_sha256": results_sha256,
    }
    if summary.get("source_run_id") is not None:
        slim_summary["source_run_id"] = summary["source_run_id"]
    return {"summary": slim_summary, "results": slim_rows}


def main() -> None:
    parser = argparse.ArgumentParser(description="瘦身全量评测基线（去题目/命中原文）")
    parser.add_argument("--in", dest="src", required=True, help="run_baseline.py 生成的全量基线")
    parser.add_argument("--out", dest="dst", required=True, help="瘦身版输出（可入库）")
    parser.add_argument("--max-bytes", type=int, default=MAX_BYTES,
                        help=f"输出体积告警阈值（默认 {MAX_BYTES} 字节）")
    args = parser.parse_args()

    src = resolve(args.src)
    dst = resolve(args.dst)
    try:
        if src.resolve() == dst.resolve():
            raise SlimError("输入和输出不能是同一个文件（会丢失全量基线）")
        data = load_source(src)
        payload = slim(data)
        declared_passed = data["summary"].get("passed_count")
        recomputed_passed = payload["summary"]["passed_count"]
        if isinstance(declared_passed, int) and declared_passed != recomputed_passed:
            print(
                f"WARN: 全量基线 summary.passed_count={declared_passed} 与逐题统计="
                f"{recomputed_passed} 不一致（以逐题为准；上游生成有 bug？）",
                file=sys.stderr)
        dst.parent.mkdir(parents=True, exist_ok=True)
        dst.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        size = dst.stat().st_size
        print(f"source={src} ({src.stat().st_size} bytes)")
        print(f"output={dst} ({size} bytes)")
        print(f"questions={len(payload['results'])} passed_count={payload['summary']['passed_count']}")
        if size > args.max_bytes:
            print(f"WARN: 输出 {size} 字节，超过目标 {args.max_bytes} 字节", file=sys.stderr)
    except SlimError as exc:
        print(f"错误：{exc}", file=sys.stderr)
        sys.exit(2)


if __name__ == "__main__":
    main()