#!/usr/bin/env python3
"""A2 评测门禁：一条命令跑完 golden-set → 逐题对比基线 → 退出码判定。

用法（详细见 docs/eval/gate.md）：
    python tools/eval/gate.py \
        --base-url http://127.0.0.1:8090 \
        --dataset docs/eval/golden-set-v2.json \
        --baseline docs/eval/gate-baseline-v2.json

判定（三条全过才 PASS）：
  1. LOSE == 0    基线通过的题，本次不许变为不通过；
  2. REGRESS == 0 同一题 nDCG@5 不许下降（浮点容差 1e-9）；
  3. passed 数 / recall@5 / mrr@5 任一低于基线 → FAIL。

退出码：0=PASS，1=FAIL（指标/逐题退化），2=ERROR（配置/基线/连接/运行失败）。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(Path(__file__).resolve().parent))

import loose  # noqa: E402  (只读 DB 的 ±radius 邻接口径；仅诊断)

TOL = 1e-9
DEFAULT_OUT = "docs/eval/gate-last.json"


class GateError(Exception):
    """可预期错误：打印人话后以退出码 2 结束，不抛栈。"""


# ===== HTTP =====

def http_json(method: str, url: str, payload: Any = None, token: str | None = None,
              timeout: float = 60.0) -> tuple[int, dict[str, Any]]:
    headers = {"Accept": "application/json"}
    data = None
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as res:
            text = res.read().decode("utf-8")
            return res.status, (json.loads(text) if text else {})
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(body)
        except json.JSONDecodeError:
            parsed = {"raw": body}
        return exc.code, parsed
    except urllib.error.URLError as exc:
        raise GateError(f"无法连接 {url}（服务未启动、端口错误或被防火墙拦截）：{exc.reason}") from None
    except TimeoutError:
        raise GateError(f"请求超时：{method} {url}（{timeout:.0f}s）") from None


def unwrap(status: int, body: dict[str, Any], url: str) -> Any:
    if status != 200:
        message = body.get("message") or body.get("raw") or body
        raise GateError(f"{url} 返回 HTTP {status}：{message}")
    if body.get("code") not in (None, 0):
        raise GateError(f"{url} 业务错误 code={body.get('code')}：{body.get('message')}")
    return body.get("data")


# ===== 题库/基线 =====

def load_json(path_arg: str, what: str) -> tuple[dict[str, Any], Path]:
    path = Path(path_arg)
    if not path.is_absolute():
        path = ROOT / path
    if not path.exists():
        raise GateError(f"{what}文件不存在：{path}")
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        raise GateError(f"{what}文件不是合法 JSON：{path}（第 {exc.lineno} 行第 {exc.colno} 列：{exc.msg}）") from None
    except OSError as exc:
        raise GateError(f"{what}文件读取失败：{path}（{exc}）") from None
    if not isinstance(data, dict):
        raise GateError(f"{what}文件顶层必须是 JSON 对象：{path}")
    return data, path


def load_dataset(path_arg: str) -> tuple[dict[str, Any], Path, dict[str, dict[str, Any]]]:
    data, path = load_json(path_arg, "题库")
    questions = data.get("questions")
    if not isinstance(questions, list) or not questions:
        raise GateError(f"题库格式错误：{path} 缺少非空 questions[]")
    by_id: dict[str, dict[str, Any]] = {}
    for index, question in enumerate(questions, start=1):
        if not isinstance(question, dict):
            raise GateError(f"题库格式错误：第 {index} 题不是对象")
        qid = question.get("id")
        if qid is None or str(qid).strip() == "":
            raise GateError(f"题库格式错误：第 {index} 题缺少 id")
        key = str(qid)
        if key in by_id:
            raise GateError(f"题库格式错误：id 重复 {key}")
        if not question.get("question"):
            raise GateError(f"题库格式错误：题 {key} 缺少 question")
        if question.get("kb_id") is None:
            raise GateError(f"题库格式错误：题 {key} 缺少 kb_id")
        by_id[key] = question
    if not (data.get("dataset") or data.get("name")):
        raise GateError(f"题库格式错误：{path} 缺少 dataset/name")
    if data.get("version") is None:
        raise GateError(f"题库格式错误：{path} 缺少 version")
    return data, path, by_id


def load_baseline(path_arg: str) -> tuple[dict[str, Any], Path, dict[str, dict[str, Any]]]:
    data, path = load_json(path_arg, "基线")
    results = data.get("results")
    if not isinstance(results, list) or not results:
        raise GateError(f"基线格式错误：{path} 缺少非空 results[]")
    summary = data.get("summary")
    if not isinstance(summary, dict):
        raise GateError(f"基线格式错误：{path} 缺少 summary 对象")
    for field in ("recall_at_5", "mrr_at_5", "ndcg_at_5", "ndcg_sum", "mrr_sum",
                  "passed_count", "question_count", "answer_question_count"):
        if not isinstance(summary.get(field), (int, float)):
            raise GateError(f"基线格式错误：{path} summary.{field} 缺失或非数字")
    effective = summary.get("effective")
    if not isinstance(effective, dict):
        raise GateError(
            f"基线格式错误：{path} 缺少 summary.effective（A2-b 实验参数段）；"
            "请用新版 run_baseline.py + slim_baseline.py 重新生成")
    for field in ("probe_kb_id", "retrieval_mode", "rerank_applied_ratio",
                  "effective_top_n", "effective_threshold"):
        if effective.get(field) is None:
            raise GateError(f"基线格式错误：{path} summary.effective.{field} 缺失")
    if not isinstance(effective.get("effective_top_n"), int):
        raise GateError(f"基线格式错误：{path} summary.effective.effective_top_n 必须是整数")
    if not isinstance(effective.get("effective_threshold"), (int, float)):
        raise GateError(f"基线格式错误：{path} summary.effective.effective_threshold 必须是数字")
    if not isinstance(effective.get("rerank_applied_ratio"), (int, float)):
        raise GateError(f"基线格式错误：{path} summary.effective.rerank_applied_ratio 必须是数字")
    if not isinstance(summary.get("results_sha256"), str) or not summary["results_sha256"]:
        raise GateError(
            f"基线格式错误：{path} 缺少 summary.results_sha256（A2-e 逐题校验和）；"
            "请用新版 slim_baseline.py 重新生成")
    canonical_results = json.dumps(results, ensure_ascii=False, sort_keys=True,
                                   separators=(",", ":"), allow_nan=False)
    actual_results_sha = hashlib.sha256(canonical_results.encode("utf-8")).hexdigest()
    if actual_results_sha != summary["results_sha256"]:
        raise GateError(
            "基线不是 run_baseline/slim_baseline 产物（逐题校验和不符），请重新生成："
            f"实际={actual_results_sha} 基线={summary['results_sha256']}")
    # B1-A v3：严格投影指纹（只含 {id,passed,ndcg_at_5}）必须自洽；跨版本对比用 strict 指纹
    if not isinstance(summary.get("strict_results_sha256"), str) \
            or not summary["strict_results_sha256"]:
        raise GateError(
            f"基线不是 v3（{path} 缺少 summary.strict_results_sha256）；"
            "请用 run_baseline.py --table-route off --loose-radius 3 + slim_baseline.py 生成 v3")
    strict_projection = [{"id": str(row.get("id")), "passed": bool(row.get("passed")),
                          "ndcg_at_5": float(row.get("ndcg_at_5"))} for row in results]
    actual_strict_sha = hashlib.sha256(json.dumps(
        strict_projection, ensure_ascii=False, sort_keys=True, separators=(",", ":"),
        allow_nan=False).encode("utf-8")).hexdigest()
    if actual_strict_sha != summary["strict_results_sha256"]:
        raise GateError(
            "基线严格指纹不符（逐题 passed/ndcg 被改过？）："
            f"实际={actual_strict_sha} 基线={summary['strict_results_sha256']}")
    if summary.get("loose_radius") not in (None, 0):
        if not isinstance(summary.get("recall_at_5_loose"), (int, float)):
            raise GateError(f"基线格式错误：{path} summary.recall_at_5_loose 缺失（v3 诊断字段）")
    by_id: dict[str, dict[str, Any]] = {}
    for index, row in enumerate(results, start=1):
        if not isinstance(row, dict):
            raise GateError(f"基线格式错误：results[{index}] 不是对象")
        qid = row.get("id")
        if qid is None or str(qid).strip() == "":
            raise GateError(f"基线格式错误：results[{index}] 缺少 id")
        key = str(qid)
        if key in by_id:
            raise GateError(f"基线格式错误：id 重复 {key}")
        if not isinstance(row.get("passed"), bool):
            raise GateError(f"基线格式错误：题 {key} 缺少布尔 passed")
        if not isinstance(row.get("ndcg_at_5"), (int, float)):
            raise GateError(
                f"基线格式错误：题 {key} 缺少逐题 ndcg_at_5（单题退化守卫会被静默关掉），"
                "请用 slim_baseline.py 重新生成")
        by_id[key] = row

    # 基线自洽校验前移到 load 阶段（不白跑 99 题 / 不白建 run）。
    computed_passed = sum(1 for row in by_id.values() if row.get("passed"))
    if int(summary["passed_count"]) != computed_passed:
        raise GateError(
            f"基线自相矛盾：summary.passed_count={summary['passed_count']}，"
            f"但 results 统计={computed_passed}。基线禁止手改，"
            "请用 run_baseline.py + slim_baseline.py 重新生成。")
    if int(summary["question_count"]) != len(by_id):
        raise GateError(
            f"基线自相矛盾：summary.question_count={summary['question_count']}，"
            f"但 results 有 {len(by_id)} 题。基线禁止手改，"
            "请用 run_baseline.py + slim_baseline.py 重新生成。")
    answer_count = int(summary["answer_question_count"])
    if answer_count <= 0:
        raise GateError(f"基线格式错误：summary.answer_question_count={answer_count} 必须 > 0")
    recall_expected = computed_passed / answer_count
    if abs(float(summary["recall_at_5"]) - recall_expected) >= 1e-12:
        raise GateError(
            "基线自相矛盾（recall_at_5 与 passed_count/answer_question_count 不符，疑似手改）："
            f"{summary['recall_at_5']!r} vs {recall_expected!r}")
    if abs(float(summary["mrr_sum"]) / answer_count - float(summary["mrr_at_5"])) >= TOL:
        raise GateError(
            "基线自相矛盾（mrr_sum/answer_question_count 与 mrr_at_5 不符，疑似手改）："
            f"{float(summary['mrr_sum']) / answer_count!r} vs {summary['mrr_at_5']!r}")
    row_ndcg_sum = sum(float(row["ndcg_at_5"]) for row in by_id.values())
    if abs(row_ndcg_sum - float(summary["ndcg_sum"])) >= TOL:
        raise GateError(
            "基线自相矛盾（逐题 ndcg 之和与 summary.ndcg_sum 不符，疑似手改）："
            f"Σ逐题={row_ndcg_sum!r} summary.ndcg_sum={summary['ndcg_sum']!r}")
    if abs(float(summary["ndcg_sum"]) / answer_count - float(summary["ndcg_at_5"])) >= TOL:
        raise GateError(
            "基线自相矛盾（ndcg_sum/answer_question_count 与 ndcg_at_5 不符，疑似手改）："
            f"{float(summary['ndcg_sum']) / answer_count!r} vs {summary['ndcg_at_5']!r}")
    return data, path, by_id


def expected_spans(question: dict[str, Any]) -> list[str]:
    """与 run_baseline.py / EvalService.expectedOf 同口径。"""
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


def ndcg_at_5(hits: list[dict[str, Any]], spans: list[str], mode: str) -> float:
    """与 run_baseline.py / EvalMetrics.scoreCase 完全一致（同一 span 只首次计分）。"""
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
    ideal_count = len(unique_spans) if str(mode).lower() == "all" else 1
    ideal_hits = min(ideal_count, 5)
    idcg = sum(1.0 / math.log2(rank + 1) for rank in range(1, ideal_hits + 1))
    return min(dcg / idcg, 1.0) if idcg else 0.0


# ===== 服务交互 =====

def login(base_url: str, username: str, password: str) -> str:
    url = base_url + "/api/auth/login"
    status, body = http_json("POST", url, {
        "username": username, "password": password,
        "captchaId": "eval", "captchaCode": "eval",
    }, timeout=30)
    data = unwrap(status, body, url)
    token = (data or {}).get("token")
    if not token:
        raise GateError(f"登录失败：{url} 未返回 token（检查账号密码与 captcha 配置）")
    return str(token)


def ensure_dataset(base_url: str, token: str, dataset: dict[str, Any]) -> int:
    name = str(dataset.get("dataset") or dataset.get("name")).strip()
    version = str(dataset.get("version")).strip()
    expected_cases = len(dataset["questions"])
    list_url = base_url + "/api/admin/eval/datasets"
    datasets = unwrap(*http_json("GET", list_url, token=token), list_url) or []
    matches = [d for d in datasets
               if str(d.get("name")) == name and str(d.get("version")) == version]
    if not matches:
        import_url = base_url + "/api/admin/eval/datasets/import"
        payload = {
            "name": name,
            "version": version,
            "description": dataset.get("description"),
            "questions": dataset["questions"],
        }
        status, body = http_json("POST", import_url, payload, token=token, timeout=120)
        if status == 409:
            datasets = unwrap(*http_json("GET", list_url, token=token), list_url) or []
            matches = [d for d in datasets
                       if str(d.get("name")) == name and str(d.get("version")) == version]
            if not matches:
                raise GateError(f"数据集导入冲突（409）但列表仍找不到 {name} v{version}")
        else:
            data = unwrap(status, body, import_url)
            print(f"已导入数据集 {name} v{version}，datasetId={data.get('datasetId')}")
            datasets = unwrap(*http_json("GET", list_url, token=token), list_url) or []
            matches = [d for d in datasets
                       if str(d.get("name")) == name and str(d.get("version")) == version]
            if not matches:
                raise GateError(f"数据集导入成功但列表找不到 {name} v{version}")
    dataset_id = int(matches[0]["id"])
    case_count = int(matches[0].get("caseCount") or 0)
    if case_count != expected_cases:
        raise GateError(
            f"数据集同名同版本已存在但题目数不符：{name} v{version} 现有 {case_count} 题，"
            f"文件是 {expected_cases} 题。请提升 version 或清理 eval_dataset 后重试。")
    return dataset_id


def start_run(base_url: str, token: str, dataset_id: int, config: dict[str, Any],
              label: str) -> int:
    url = base_url + "/api/admin/eval/runs"
    status, body = http_json("POST", url, {
        "datasetId": dataset_id, "label": label, "config": config,
    }, token=token, timeout=60)
    data = unwrap(status, body, url) or {}
    run_id = data.get("runId")
    if run_id is None:
        raise GateError(f"{url} 未返回 runId：{body}")
    return int(run_id)


def wait_run(base_url: str, token: str, run_id: int, timeout_s: float,
             poll_s: float) -> tuple[dict[str, Any], float]:
    url = base_url + f"/api/admin/eval/runs/{run_id}"
    started = time.time()
    last_status = None
    last_print = 0.0
    while True:
        elapsed = time.time() - started
        if elapsed > timeout_s:
            raise GateError(f"评测超时（{timeout_s:.0f}s）runId={run_id} status={last_status}；"
                            f"可用 --timeout 放宽")
        status, body = http_json("GET", url, token=token, timeout=60)
        detail = unwrap(status, body, url) or {}
        current = detail.get("status")
        cases = detail.get("cases") or []
        if current != last_status:
            print(f"run {run_id} status={current} cases={len(cases)} elapsed={elapsed:.1f}s")
            last_status = current
            last_print = elapsed
        elif elapsed - last_print >= 10:
            print(f"run {run_id} status={current} cases={len(cases)} elapsed={elapsed:.1f}s")
            last_print = elapsed
        if current == "DONE":
            return detail, time.time() - started
        if current == "FAILED":
            raise GateError(f"评测运行失败（status=FAILED）runId={run_id}")
        time.sleep(poll_s)


# ===== 对比 =====

def current_rows(detail: dict[str, Any], question_by_id: dict[str, dict[str, Any]]) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    seen: set[str] = set()
    for case in detail.get("cases") or []:
        qid = str(case.get("qid") or "")
        if qid in seen:
            raise GateError(f"评测结果出现重复题号：qid={qid}（数据集导入异常）")
        seen.add(qid)
        question = question_by_id.get(qid)
        if question is None:
            raise GateError(f"评测结果出现题库里没有的题：qid={qid}（数据集与题库文件不一致）")
        case_question = str(case.get("question") or "").strip()
        golden_question = str(question.get("question") or "").strip()
        if case_question and golden_question and case_question != golden_question:
            raise GateError(
                f"数据集内容与题库文件不一致：题 {qid} 的问题是「{case_question[:40]}…」，"
                f"文件是「{golden_question[:40]}…」。请提升 version 或清理 eval_dataset 后重试。")
        case_difficulty = str(case.get("difficulty") or "")
        golden_difficulty = str(question.get("difficulty") or "")
        if case_difficulty and golden_difficulty and case_difficulty != golden_difficulty:
            raise GateError(
                f"数据集内容与题库文件不一致：题 {qid} 的 difficulty="
                f"{case_difficulty}，文件是 {golden_difficulty}。请提升 version 或清理 eval_dataset。")
        spans = expected_spans(question)
        mode = str(question.get("match_mode") or "any")
        rows.append({
            "id": qid,
            "difficulty": case.get("difficulty") or question.get("difficulty"),
            "passed": bool(case.get("passed")),
            "rank": int(case.get("rank") or 0),
            "ndcg": ndcg_at_5(case.get("hits") or [], spans, mode),
            "no_hits": not bool(case.get("hits") or []),
            "hits": case.get("hits") or [],
        })
    return rows


def compare(baseline_summary: dict[str, Any], baseline_by_id: dict[str, dict[str, Any]],
            rows: list[dict[str, Any]], reported: dict[str, Any],
            min_strict_passed: int | None = None,
            min_table_passed: int | None = None,
            min_multihop_passed: int | None = None) -> dict[str, Any]:
    current_by_id = {row["id"]: row for row in rows}
    baseline_ids = set(baseline_by_id)
    current_ids = set(current_by_id)
    if baseline_ids != current_ids:
        missing = sorted(baseline_ids - current_ids)
        extra = sorted(current_ids - baseline_ids)
        raise GateError(
            "题库与基线题号不一致，无法逐题对比："
            f"缺少 {missing[:10]}{'…' if len(missing) > 10 else ''}；"
            f"多出 {extra[:10]}{'…' if len(extra) > 10 else ''}。"
            "请确认 --dataset 与 --baseline 来自同一题库版本。")

    answers = [row for row in rows if row["difficulty"] != "no_answer"]
    answer_count = len(answers)
    passed_count = sum(1 for row in answers if row["passed"])
    recall = passed_count / answer_count if answer_count else 0.0
    mrr = sum(1.0 / row["rank"] for row in answers if row["rank"] > 0) / answer_count \
        if answer_count else 0.0
    ndcg = sum(row["ndcg"] for row in answers) / answer_count if answer_count else 0.0

    baseline_passed = int(baseline_summary["passed_count"])  # load_baseline 已校验与逐题一致
    current_metrics = {"passed_count": passed_count, "recall_at_5": recall,
                       "mrr_at_5": mrr, "ndcg_at_5": ndcg}
    baseline_metrics = {"passed_count": baseline_passed,
                        "recall_at_5": float(baseline_summary["recall_at_5"]),
                        "mrr_at_5": float(baseline_summary["mrr_at_5"]),
                        "ndcg_at_5": float(baseline_summary["ndcg_at_5"])}

    lose = [{"id": qid} for qid in current_by_id
            if baseline_by_id[qid].get("passed") and not current_by_id[qid]["passed"]]
    regress = []
    for qid, row in current_by_id.items():
        old = float(baseline_by_id[qid]["ndcg_at_5"])
        new = float(row["ndcg"])
        if new < old - TOL:
            regress.append({"id": qid, "baseline_ndcg": old, "current_ndcg": new,
                            "delta": new - old})

    violations = []
    if passed_count < baseline_metrics["passed_count"]:
        violations.append({"metric": "passed_count",
                           "baseline": baseline_metrics["passed_count"],
                           "current": passed_count})
    for metric in ("recall_at_5", "mrr_at_5"):
        if current_metrics[metric] < baseline_metrics[metric] - TOL:
            violations.append({"metric": metric, "baseline": baseline_metrics[metric],
                               "current": current_metrics[metric]})
    # B1-A：严格验收按**整数题数**判定（48/79=0.60759494 < 0.6076，浮点直接比会误判 5e-6）
    strict_target = int(min_strict_passed) if min_strict_passed is not None else None
    if strict_target is not None and passed_count < strict_target:
        violations.append({"metric": "min_strict_passed", "baseline": strict_target,
                           "current": passed_count})
    # B1-A：拒答不得下降（防路由把 no_answer 变成有命中）
    no_answer_rows = [row for row in rows if str(row.get("difficulty")) == "no_answer"]
    current_refusal = (sum(1 for row in no_answer_rows if row.get("no_hits")) / len(no_answer_rows)) \
        if no_answer_rows else 0.0
    baseline_refusal = float(baseline_summary.get("correct_refusal_rate") or 0.0)
    if current_refusal < baseline_refusal - TOL:
        violations.append({"metric": "correct_refusal_rate", "baseline": baseline_refusal,
                           "current": current_refusal})
    # B1-A（深审 P2）：表题组必须单独达标——"表题 1/4 + 其它题 +3" 也能凑到 48，不能放过
    table_rows = [row for row in rows if str(row.get("difficulty")) == "table"]
    table_passed = sum(1 for row in table_rows if row["passed"])
    table_target = int(min_table_passed) if min_table_passed is not None else None
    if table_target is not None and table_passed < table_target:
        violations.append({"metric": "min_table_passed", "baseline": table_target,
                           "current": table_passed})
    # B1-B：多跳组（multi_doc+multi_segment）单独达标 + direct/paraphrase 不得低于基线
    groups = {"multihop": ("multi_doc", "multi_segment"), "direct": ("direct",),
              "paraphrase": ("paraphrase",)}
    group_stats = {}
    for name, difficulties in groups.items():
        subset = [row for row in rows if str(row.get("difficulty")) in difficulties]
        group_stats[name] = {"passed": sum(1 for row in subset if row["passed"]),
                             "count": len(subset)}
    multihop_target = int(min_multihop_passed) if min_multihop_passed is not None else None
    if multihop_target is not None and group_stats["multihop"]["passed"] < multihop_target:
        violations.append({"metric": "min_multihop_passed", "baseline": multihop_target,
                           "current": group_stats["multihop"]["passed"]})
    baseline_groups = baseline_summary.get("group_counts") or {}
    for name, stat in group_stats.items():
        base = baseline_groups.get(name) or {}
        if isinstance(base.get("passed"), int) and stat["passed"] < base["passed"]:
            violations.append({"metric": f"{name}_passed", "baseline": base["passed"],
                               "current": stat["passed"]})

    warnings = []
    for metric in ("recall_at_5", "mrr_at_5", "ndcg_at_5"):
        reported_value = reported.get(metric)
        if isinstance(reported_value, (int, float)) and abs(
                float(reported_value) - current_metrics[metric]) > 1e-6:
            warnings.append(
                f"{metric} 重算值 {current_metrics[metric]:.9f} 与接口报告 "
                f"{float(reported_value):.9f} 不一致（以重算值为准）")

    question_diff = []
    for qid in sorted(current_by_id):
        old = float(baseline_by_id[qid]["ndcg_at_5"])
        new = float(current_by_id[qid]["ndcg"])
        question_diff.append({
            "id": qid,
            "difficulty": current_by_id[qid]["difficulty"],
            "baseline_passed": bool(baseline_by_id[qid].get("passed")),
            "current_passed": current_by_id[qid]["passed"],
            "baseline_ndcg": old,
            "current_ndcg": new,
            "delta_ndcg": new - old,
        })

    return {
        "baseline": baseline_metrics,
        "current": current_metrics,
        "delta": {key: current_metrics[key] - baseline_metrics[key] for key in current_metrics},
        "lose": lose,
        "regress": regress,
        "violations": violations,
        "warnings": warnings,
        "questions": question_diff,
        "answer_count": answer_count,
        "no_answer_count": len(rows) - answer_count,
        "correct_refusal_rate": current_refusal,
        "baseline_correct_refusal_rate": baseline_refusal,
        "min_strict_passed": strict_target,
        "table_passed": table_passed,
        "table_count": len(table_rows),
        "min_table_passed": table_target,
        "min_multihop_passed": multihop_target,
        "group_counts": group_stats,
        "verdict": "PASS" if not lose and not regress and not violations else "FAIL",
    }


# ===== 输出 =====

def print_summary(result: dict[str, Any], dataset_name: str, baseline_path: str,
                  baseline_sha256: str, baseline_mtime: str,
                  source_run_id: Any, run_id: int, elapsed: float) -> None:
    base = result["baseline"]
    cur = result["current"]
    print("\n===== A2 评测门禁 =====")
    print(f"数据集: {dataset_name}（{result['answer_count'] + result['no_answer_count']} 题）")
    baseline_line = (f"基线:   {baseline_path}  sha256={baseline_sha256[:16]}"
                     f"  mtime={baseline_mtime}")
    if source_run_id is not None:
        baseline_line += f"  source_run_id={source_run_id}"
    print(baseline_line)
    print(f"runId:  {run_id}（DONE，{elapsed:.1f}s）")
    print(f"{'指标':<14}{'基线':>12}{'本次':>12}{'差值':>12}")
    print(f"{'passed 数':<12}{base['passed_count']:>12d}{cur['passed_count']:>12d}"
          f"{cur['passed_count'] - base['passed_count']:>+12d}")
    for metric in ("recall_at_5", "mrr_at_5", "ndcg_at_5"):
        print(f"{metric:<14}{base[metric]:>12.6f}{cur[metric]:>12.6f}"
              f"{cur[metric] - base[metric]:>+12.6f}")
    print(f"LOSE={len(result['lose'])}  REGRESS={len(result['regress'])}")
    for warning in result["warnings"]:
        print(f"WARN: {warning}")
    if result["lose"]:
        print(f"\nLOSE（基线通过 → 本次不通过）{len(result['lose'])} 题：")
        for item in result["lose"][:20]:
            print(f"  {item['id']}")
        if len(result["lose"]) > 20:
            print(f"  … 其余 {len(result['lose']) - 20} 题见 gate-last.json")
    if result["regress"]:
        print(f"\nREGRESS（单题 nDCG@5 下降 > {TOL:g}）{len(result['regress'])} 题：")
        for item in result["regress"][:20]:
            print(f"  {item['id']}  {item['baseline_ndcg']:.6f} → "
                  f"{item['current_ndcg']:.6f}（{item['delta']:+.6f}）")
        if len(result["regress"]) > 20:
            print(f"  … 其余 {len(result['regress']) - 20} 题见 gate-last.json")
    if result["violations"]:
        print("\n汇总指标低于基线：")
        for item in result["violations"]:
            print(f"  {item['metric']}: {item['baseline']} → {item['current']}")
    print(f"\n判定: {result['verdict']}（退出码 {0 if result['verdict'] == 'PASS' else 1}）")


def write_report(path_arg: str, report: dict[str, Any]) -> Path:
    path = Path(path_arg)
    if not path.is_absolute():
        path = ROOT / path
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return path


# ===== 主流程 =====

def _probe_one(base_url: str, token: str, question: dict[str, Any],
               kb_eff: dict[str, Any], declared_mode: str,
               declared_rerank: bool) -> dict[str, Any]:
    kb_id = str(question["kb_id"])
    url = f"{base_url}/api/knowledge-bases/{kb_id}/recall-test"
    try:
        status, body = http_json("POST", url, {"question": question["question"]},
                                 token=token, timeout=60)
        data = unwrap(status, body, url) or {}
    except GateError as exc:
        raise GateError(
            f"实验探针失败（kb={kb_id}，无法确认本次实验参数，不许静默跳过）：{exc}") from None
    if data.get("retrievalMode") is None or data.get("topN") is None \
            or data.get("threshold") is None or data.get("rerankApplied") is None:
        raise GateError(
            f"实验探针响应缺少 retrievalMode/topN/threshold/rerankApplied（kb={kb_id}）：{url}")
    actual_mode = str(data.get("retrievalMode")).strip().lower()
    if actual_mode not in ("vector", "hybrid"):
        raise GateError(f"实验探针返回非法 retrievalMode={actual_mode}（kb={kb_id}）：{url}")
    actual = {
        "question_id": question["id"],
        "kb_id": kb_id,
        "retrieval_mode": actual_mode,
        "mode_degraded": bool(data.get("modeDegraded")),
        "top_n": int(data.get("topN")),
        "threshold": float(data.get("threshold")),
        "rerank_applied": bool(data.get("rerankApplied")),
        "reranked_count": int(data.get("rerankedCount") or 0),
        "table_route_applied": bool(data.get("tableRouteApplied")),
        "context_enabled": bool(data.get("contextEnabled")),
        "table_route_fallback": bool(data.get("tableRouteFallback")),
    }
    if actual["table_route_applied"]:
        # B1-A：路由题允许 基线 vector → 本次 hybrid（或 hybrid 失败回退 vector）；
        # 其它情况仍按「实验设置不一致」ERROR
        if actual["table_route_fallback"] and actual["retrieval_mode"] != "vector":
            raise GateError(
                f"实验设置错误（ERROR，非 FAIL）：题 {question['id']} tableRouteFallback=true "
                f"但实测 mode={actual['retrieval_mode']}（回退应落 vector）：{url}")
        if not actual["table_route_fallback"] and actual["retrieval_mode"] != "hybrid":
            raise GateError(
                f"实验设置错误（ERROR，非 FAIL）：题 {question['id']} tableRouteApplied=true "
                f"且未回退，但实测 mode={actual['retrieval_mode']}（路由题应走 hybrid）：{url}")
    elif actual["retrieval_mode"] != declared_mode:
        degraded = "（实测已降级 modeDegraded=true）" if actual["mode_degraded"] else ""
        raise GateError(
            f"实验设置错误（ERROR，非 FAIL）：声明 mode={declared_mode}，"
            f"kb={kb_id} 实测 retrievalMode={actual['retrieval_mode']}{degraded}；"
            "这不是基线那套实验，请先修正服务/库配置或重新生成基线")
    baseline_ratio = float(kb_eff["rerank_applied_ratio"])
    if abs(baseline_ratio) > TOL and abs(baseline_ratio - 1.0) > TOL:
        raise GateError(
            f"基线 kb={kb_id} 的 rerank_applied_ratio={baseline_ratio} 非 0/1，"
            "无法判定同一实验；请用一致 rerank 配置重新生成基线")
    baseline_rerank = baseline_ratio >= 0.5
    if actual["rerank_applied"] != declared_rerank:
        raise GateError(
            f"实验设置错误（ERROR，非 FAIL）：声明 rerank={str(declared_rerank).lower()}，"
            f"kb={kb_id} 实测 rerankApplied={str(actual['rerank_applied']).lower()}"
            "（侧车不可用/熔断或服务未启用 rerank？）")
    mismatches: list[str] = []
    if not actual["table_route_applied"] and actual["retrieval_mode"] != str(kb_eff["retrieval_mode"]).lower():
        mismatches.append(
            f"mode 基线={kb_eff['retrieval_mode']} 本次={actual['retrieval_mode']}")
    if actual["top_n"] != int(kb_eff["top_n"]):
        mismatches.append(f"top_n 基线={kb_eff['top_n']} 本次={actual['top_n']}")
    if abs(actual["threshold"] - float(kb_eff["threshold"])) > TOL:
        mismatches.append(
            f"threshold 基线={kb_eff['threshold']} 本次={actual['threshold']}")
    if not actual["table_route_applied"] and actual["rerank_applied"] != baseline_rerank:
        mismatches.append(
            f"rerank 基线={str(baseline_rerank).lower()} "
            f"本次={str(actual['rerank_applied']).lower()}")
    if mismatches:
        raise GateError(
            f"本次实验参数与基线不同（ERROR，非 FAIL）：kb={kb_id} "
            + "；".join(mismatches)
            + "。请恢复环境，或按当前环境重新生成基线")
    return actual


def probe_effective(base_url: str, token: str, question_by_id: dict[str, dict[str, Any]],
                    effective: dict[str, Any], declared_mode: str,
                    declared_rerank: bool) -> tuple[list[dict[str, Any]], str, bool]:
    """对题库里每个 kb 用一题打召回接口，确认“本次真的是基线那套实验”。

    只传 question，不传 topN/threshold（跟随库配置）；读响应里的实测值。
    单题探针只能守住它所属的 kb，因此按 `effective.by_kb` 逐库探。
    任何不一致都按 ERROR（实验设置错）处理，不能降级成 FAIL。
    """
    first_by_kb: dict[str, dict[str, Any]] = {}
    for question in question_by_id.values():
        first_by_kb.setdefault(str(question["kb_id"]), question)
    by_kb = effective.get("by_kb")
    entries: dict[str, dict[str, Any]] = {}
    if isinstance(by_kb, dict) and by_kb:
        for kb_id in first_by_kb:
            kb_eff = by_kb.get(kb_id)
            if not isinstance(kb_eff, dict):
                raise GateError(
                    f"基线 effective.by_kb 缺少题库用到的 kb={kb_id}；"
                    "请用新版 run_baseline.py + slim_baseline.py 重新生成基线")
            entries[kb_id] = kb_eff
    else:
        probe_kb = str(effective.get("probe_kb_id"))
        if probe_kb not in first_by_kb:
            raise GateError(
                f"基线 probe_kb_id={probe_kb} 不在题库中，无法探针；"
                "请确认 --dataset 与基线来自同一题库版本")
        entries[probe_kb] = {
            "retrieval_mode": effective["retrieval_mode"],
            "rerank_applied_ratio": effective["rerank_applied_ratio"],
            "top_n": effective["effective_top_n"],
            "threshold": effective["effective_threshold"],
        }
    declared_mode = str(declared_mode).strip().lower()
    probes = []
    for kb_id, question in first_by_kb.items():
        if kb_id not in entries:
            continue
        probes.append(_probe_one(base_url, token, question, entries[kb_id],
                                 declared_mode, declared_rerank))
    return probes, declared_mode, declared_rerank


def gate_loose_contents(hits, conn, radius: int, cache):
    """优先用 API 里的 contextText（与产品 prompt 同一份，不连 DB）。"""
    top = list(hits)[:5]
    if not top:
        return []
    if all("contextText" in h for h in top):
        return [str(h.get("contextText") or "") for h in top]
    if conn is None:
        return [str(h.get("content") or "") for h in top]
    return loose.loose_contents(conn, hits, radius, cache)


def compute_loose_diag(args: argparse.Namespace, rows: list[dict[str, Any]],
                       question_by_id: dict[str, dict[str, Any]]) -> dict[str, Any]:
    """B1-A 宽松口径诊断（只报告，不参与 PASS/FAIL）：只读隔离库取 seq±radius 邻居。"""
    radius = loose.check_radius(args.loose_radius)
    context_only = all(all("contextText" in h for h in (row.get("hits") or []))
                       for row in rows if row.get("hits"))
    conn = None if context_only else loose.connect(
        args.db_host, args.db_port, args.db_user,
        args.db_password or os.environ.get("EVAL_DB_PASSWORD"), args.db_name)
    try:
        cache: dict[tuple[str, int, int], str] = {}
        passed = 0
        ndcg_sum = 0.0
        count = 0
        for row in rows:
            question = question_by_id[row["id"]]
            spans = expected_spans(question)
            if not spans:
                continue
            mode = str(question.get("match_mode") or "any")
            contents = gate_loose_contents(row.get("hits") or [], conn, radius, cache)
            result = loose.evaluate(spans, contents, mode)
            count += 1
            passed += 1 if result["loose_passed"] else 0
            ndcg_sum += loose.ndcg(contents, spans, mode)
        return {
            "loose_radius": radius,
            "loose_passed_count": passed,
            "recall_at_5_loose": (passed / count) if count else None,
            "loose_ndcg_at_5": (ndcg_sum / count) if count else None,
        }
    finally:
        if conn is not None:
            conn.close()


def run(args: argparse.Namespace) -> int:
    base_url = args.base_url.rstrip("/")
    stamp = time.strftime("%Y-%m-%dT%H:%M:%S%z")
    report: dict[str, Any] = {
        "timestamp": stamp, "base_url": base_url, "verdict": "ERROR", "exit_code": 2,
        "dataset": str(args.dataset), "baseline": str(args.baseline),
    }
    try:
        username = args.username or os.environ.get("RAG_ADMIN_USER") or "admin"
        password = args.password or os.environ.get("RAG_ADMIN_PASSWORD")
        if not password:
            raise GateError("缺少管理员密码：请用 --password 或环境变量 RAG_ADMIN_PASSWORD 传入")
        dataset, dataset_path, question_by_id = load_dataset(args.dataset)
        baseline, baseline_path, baseline_by_id = load_baseline(args.baseline)
        baseline_summary = baseline.get("summary") or {}
        expected_questions = len(question_by_id)
        expected_answers = sum(1 for q in question_by_id.values()
                               if str(q.get("difficulty") or "") != "no_answer")
        if int(baseline_summary["question_count"]) != expected_questions:
            raise GateError(
                f"基线 question_count={baseline_summary['question_count']} 与 --dataset "
                f"题数 {expected_questions} 不符（疑似改分母/换题库），请重新生成基线")
        if int(baseline_summary["answer_question_count"]) != expected_answers:
            raise GateError(
                f"基线 answer_question_count={baseline_summary['answer_question_count']} "
                f"与 --dataset 非 no_answer 题数 {expected_answers} 不符（疑似改分母），"
                "请重新生成基线")
        baseline_file = Path(baseline_path)
        baseline_raw = baseline_file.read_bytes().replace(b"\r\n", b"\n").replace(b"\r", b"\n")
        baseline_sha256 = hashlib.sha256(baseline_raw).hexdigest()
        baseline_mtime = datetime.fromtimestamp(
            baseline_file.stat().st_mtime).astimezone().isoformat(timespec="seconds")
        source_run_id = baseline_summary.get("source_run_id")
        if args.kb_id:
            foreign = sorted({str(q.get("kb_id")) for q in question_by_id.values()
                              if str(q.get("kb_id")) != str(args.kb_id)})
            if foreign:
                raise GateError(f"--kb-id={args.kb_id} 与题库不一致：题库还包含 kb_id={foreign[:5]}")
        dataset_name = f"{dataset.get('dataset') or dataset.get('name')} v{dataset.get('version')}"
        report.update({"dataset_path": str(dataset_path), "dataset_name": dataset_name,
                       "baseline_path": str(baseline_path),
                       "baseline_sha256": baseline_sha256,
                       "baseline_mtime": baseline_mtime,
                       "question_count": len(question_by_id)})
        if source_run_id is not None:
            report["source_run_id"] = source_run_id

        token = login(base_url, username, password)
        dataset_id = ensure_dataset(base_url, token, dataset)

        effective = (baseline.get("summary") or {}).get("effective") or {}
        declared_mode = args.mode or str(effective["retrieval_mode"]).lower()
        if args.rerank is None:
            ratio = float(effective["rerank_applied_ratio"])
            if abs(ratio) <= TOL:
                declared_rerank = False
            elif abs(ratio - 1.0) <= TOL:
                declared_rerank = True
            else:
                raise GateError(
                    f"基线 rerank_applied_ratio={ratio} 非 0/1，无法确定声明值；"
                    "请用 --rerank 显式声明，或用一致 rerank 配置重新生成基线")
        else:
            declared_rerank = args.rerank == "true"
        print(f"datasetId={dataset_id} 声明 mode={declared_mode} rerank={declared_rerank}"
              "（run 不覆盖服务/库配置，仅做声明校验）")

        run_id = start_run(base_url, token, dataset_id, {}, args.label or f"gate-{stamp}")
        detail, elapsed = wait_run(base_url, token, run_id, args.timeout, args.poll_interval)
        if detail.get("status") != "DONE":
            raise GateError(f"评测未以 DONE 结束：status={detail.get('status')} runId={run_id}")

        probes, declared_mode, declared_rerank = probe_effective(
            base_url, token, question_by_id, effective, declared_mode, declared_rerank)
        mode_degraded = any(probe["mode_degraded"] for probe in probes)
        if mode_degraded:
            print("WARN: 探针 modeDegraded=true（hybrid 配置实际降级为 vector；"
                  "同一实验，但降级已显形）")

        rows = current_rows(detail, question_by_id)
        result = compare(baseline.get("summary") or {}, baseline_by_id, rows,
                         detail.get("metrics") or {}, args.min_strict_passed,
                         args.min_table_passed, args.min_multihop_passed)
        loose_diag = None
        needs_loose = float(baseline_summary.get("loose_radius") or 0) > 0
        if needs_loose:
            # P1-2 证真：v4 的 loose 口径必须真的走了 ±3 上下文
            if not all(p.get("context_enabled") for p in probes):
                raise GateError(
                    "v4 基线要求 context 开启，但实测 contextEnabled=false："
                    "拒绝把 strict 当 loose（请用 --app.retrieval.context.enabled=true 重启服务）")
            loose_diag = compute_loose_diag(args, rows, question_by_id)
        elif args.db_name:
            loose_diag = compute_loose_diag(args, rows, question_by_id)
        report.update({
            "run_id": run_id,
            "elapsed_s": round(elapsed, 1),
            "declared": {"mode": declared_mode, "rerank": declared_rerank},
            "probe": probes,
            "mode_degraded": mode_degraded,
            "baseline_effective": effective,
            "metrics": {"baseline": result["baseline"], "current": result["current"],
                        "delta": result["delta"]},
            "answer_question_count": result["answer_count"],
            "no_answer_question_count": result["no_answer_count"],
            "lose": result["lose"],
            "regress": result["regress"],
            "questions": result["questions"],
            "metric_violations": result["violations"],
            "correct_refusal_rate": result["correct_refusal_rate"],
            "baseline_correct_refusal_rate": result["baseline_correct_refusal_rate"],
            "min_strict_passed": result["min_strict_passed"],
            # B1-A：表题组验收证据落盘（判定与终端打印早就有，报告 JSON 之前缺这三个键）
            "table_passed": result["table_passed"],
            "min_multihop_passed": result.get("min_multihop_passed"),
            "group_counts": result.get("group_counts"),
            "table_count": result["table_count"],
            "min_table_passed": result["min_table_passed"],
            "loose": loose_diag,
            "strict_results_sha256": baseline_summary.get("strict_results_sha256"),
            "warnings": result["warnings"],
            "verdict": result["verdict"],
            "exit_code": 0 if result["verdict"] == "PASS" else 1,
        })
        print_summary(result, dataset_name, str(baseline_path), baseline_sha256,
                      baseline_mtime, source_run_id, run_id, elapsed)
        if result.get("min_strict_passed") is not None:
            print(f"严格验收线: passed ≥ {result['min_strict_passed']}"
                  f"（本次 {result['current']['passed_count']}）")
        if result.get("min_table_passed") is not None:
            print(f"表题: {result['table_passed']}/{result['table_count']}"
                  f"（验收线 ≥ {result['min_table_passed']}）")
        for group_name, stat in (result.get("group_counts") or {}).items():
            print(f"{group_name}: {stat['passed']}/{stat['count']}")
        print(f"拒答: 基线 {result['baseline_correct_refusal_rate']:.4f} → "
              f"本次 {result['correct_refusal_rate']:.4f}（≥基线才算通过）")
        print(f"strict_results_sha256={str(baseline_summary.get('strict_results_sha256'))[:16]}")
        if loose_diag:
            value = loose_diag.get("recall_at_5_loose")
            shown = "n/a" if value is None else f"{float(value):.6f}"
            print(f"loose（诊断，不参与判定）: radius={loose_diag['loose_radius']} "
                  f"recall@5_loose={shown} "
                  f"（{loose_diag['loose_passed_count']}/{result['answer_count']}）")
        out = write_report(args.out, report)
        print(f"报告: {out}")
        return report["exit_code"]

    except GateError as exc:
        report["error"] = str(exc)
        out = write_report(args.out, report)
        print(f"判定: ERROR（退出码 2）：{exc}")
        print(f"错误：{exc}", file=sys.stderr)
        print(f"报告: {out}", file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        raise
    except Exception as exc:  # noqa: BLE001 - 兜底：任何未预期异常都不得静默 PASS
        report["error"] = f"{type(exc).__name__}: {exc}"
        out = write_report(args.out, report)
        print(f"判定: ERROR（退出码 2）：{type(exc).__name__}: {exc}")
        print(f"未预期错误：{type(exc).__name__}: {exc}", file=sys.stderr)
        if args.debug:
            raise
        print(f"报告: {out}", file=sys.stderr)
        return 2


def main() -> None:
    parser = argparse.ArgumentParser(description="A2 评测门禁：跑 99 题 → 对比基线 → PASS/FAIL")
    parser.add_argument("--base-url", default="http://127.0.0.1:8090")
    parser.add_argument("--dataset", default="docs/eval/golden-set-v2.json")
    parser.add_argument("--baseline", required=True,
                        help="基线 JSON（必须由 run_baseline.py 在同一 DB/配置上生成）")
    parser.add_argument("--kb-id", default=None,
                        help="可选：校验题库全部属于该 kb；默认按题库每题自带 kb_id")
    parser.add_argument("--mode", choices=["vector", "hybrid"], default=None,
                        help="声明本次实际检索模式（不覆盖服务配置）；默认取基线 effective")
    parser.add_argument("--rerank", choices=["true", "false"], default=None,
                        help="声明本次 rerank 是否实际生效（不覆盖服务配置）；默认取基线 effective")
    parser.add_argument("--timeout", type=float, default=900.0, help="等待评测完成的秒数")
    parser.add_argument("--poll-interval", type=float, default=1.0)
    parser.add_argument("--out", default=DEFAULT_OUT, help="结果落盘路径")
    parser.add_argument("--username", default=None,
                        help="管理员用户名；默认取 RAG_ADMIN_USER，兜底 admin")
    parser.add_argument("--password", default=None,
                        help="管理员密码；必须用 --password 或环境变量 RAG_ADMIN_PASSWORD 传入，"
                             "脚本不内置默认口令")
    parser.add_argument("--label", default=None)
    parser.add_argument("--min-strict-passed", type=int, default=48,
                        help="B1-A 严格验收线（按整数题数判；默认 48/79，浮点 0.6076 会差 5e-6 误判）")
    parser.add_argument("--loose-radius", type=int, default=loose.DEFAULT_RADIUS,
                        help="宽松口径诊断半径（默认 3；±5 仅对照；不参与 PASS/FAIL）")
    parser.add_argument("--db-host", default="127.0.0.1", help="只读隔离库 host（loose 诊断用）")
    parser.add_argument("--db-port", type=int, default=3306)
    parser.add_argument("--db-user", default="root")
    parser.add_argument("--db-password", default=None,
                        help="只读隔离库口令；取 --db-password 或环境变量 EVAL_DB_PASSWORD（必填，不兜底 root）")
    parser.add_argument("--db-name", default=None,
                        help="隔离库名（给了才算 loose 诊断；只读 SELECT document_chunk，拒绝线上/带教库）")
    parser.add_argument("--min-multihop-passed", type=int, default=0,
                        help="B1-B 多跳组（multi_doc+multi_segment）验收线；B 验收显式传 10")
    parser.add_argument("--min-table-passed", type=int, default=4,
                        help="B1-A 表题验收线（table 组 passed 少于该值即 FAIL；默认 4）")
    parser.add_argument("--debug", action="store_true", help="未预期异常时打印栈")
    args = parser.parse_args()
    sys.exit(run(args))


if __name__ == "__main__":
    main()