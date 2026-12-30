"""D1：Tool Agent app 级端到端评测 runner。

对 `docs/eval/tool-set-v2.json` 的每题，走与前端相同的 SSE 路径提问，记录答案、
meta.toolAgent 路由、耗时、usage/成本，并按与单测同口径的判定规则打对错。

前置（脚本**不负责起停服务**）：
  1) 起隔离 app 实例（e2e profile + 独立库 + 独立 Milvus 集合 + 独立端口），
     例如 `_leader/dispatch/b6rev/app-run-e2e.bat`，务必设置
     `APP_TOOL_AGENT_ENABLED=true` 与 `APP_TOOL_AGENT_KB_ALLOWLIST=<kbId>`。
  2) `--seed` 把 `docs/eval/tool-fixtures-app.json` 写进该库（表/列/行数据）。

用法：
  python tools/eval/run_tool_e2e.py --base-url http://127.0.0.1:8097 --db tool_d_1234 --seed
  python tools/eval/run_tool_e2e.py --ids t01,t16,t26,t34,t44        # 5 题冒烟
  python tools/eval/run_tool_e2e.py --limit 5 --out target/d1-smoke.jsonl

默认只跑 `--ids`/`--limit` 指定的题；不给就是全量 66（成本较高，谨慎）。
"""
import argparse
import json
import re
import statistics
import sys
import time
from decimal import Decimal, InvalidOperation
from pathlib import Path

import pymysql
import requests

ROOT = Path(__file__).resolve().parents[2]
DATASET = ROOT / "docs" / "eval" / "tool-set-v2.json"
FIXTURES = ROOT / "docs" / "eval" / "tool-fixtures-app.json"

# 判定统一走 tools/eval/tool_judge.py（D1.1 严格口径：enum 集合相等 / rank 成员+数值 /
# record 关键字段 + 同列其他值 / 数值额外值仅记录）。runner 与离线重判共用同一份实现。
from tool_judge import (  # noqa: E402
    REFUSAL_MARK, close_enough, cn_to_int, has_all, norm_text,
    numbers_in, to_number, judge_ex,
)


def _accepted_tables(q):
    """该题的选表接受集：v2 里的 tableId + acceptTableIds（数据等价的表）。

    D1.1b 方案 A 拆表后，三班题在「三班专属表」与「混班表 + 班级过滤」上答案相同，
    只认一张表会把正确行为随机记成 selectErrors —— 用数据等价集判定。
    """
    ids = []
    for raw in [q.get("tableId")] + list(q.get("acceptTableIds") or []):
        if raw is None:
            continue
        text = str(raw)
        if text not in ids:
            ids.append(text)
    return ids


def _probe_stats(rows):
    """filterProbe 组单独统计：这 5 题 = 产品「班级过滤」能力，不被总数稀释。"""
    probe = [r for r in rows if r.get("filterProbe")]
    if not probe:
        return {"total": 0, "correct": 0, "failed": []}
    return {"total": len(probe),
            "correct": sum(1 for r in probe if r["ok"]),
            "failed": [r["id"] for r in probe if not r["ok"]],
            "bypass": [r["id"] for r in probe if r.get("filterBypass")],
            "note": ("filterProbe 题点名混班表；bypass = 命中了单班表、绕过了过滤。"
                     "本轮判分只按答案正确率，bypass 单列供判断「过滤是否真被用上」")}


def judge(expected, answer, tol):
    ok, reason, _extras = judge_ex(expected, answer, tol)
    return ok, reason


# ---------------------------------------------------------------- app 交互

def login(base_url, username, password):
    resp = requests.post(base_url + "/api/auth/login",
                         json={"username": username, "password": password}, timeout=15)
    body = resp.json()
    if body.get("code") != 0 or not body.get("data"):
        raise SystemExit("LOGIN_FAIL %s %s" % (resp.status_code, body))
    return body["data"]["token"], body["data"]["user"]


def sse_ask(base_url, token, kb_id, question, timeout=180):
    started = time.time()
    resp = requests.post("%s/api/knowledge-bases/%d/chat/stream" % (base_url, kb_id),
                         headers={"Authorization": "Bearer " + token},
                         json={"question": question}, stream=True, timeout=timeout)
    text = resp.content.decode("utf-8", errors="replace")
    first_delta_at = None
    events, deltas = {}, []
    event_name = None
    for block in text.split("\n\n"):
        data_lines = []
        for line in block.splitlines():
            if line.startswith("event:"):
                event_name = line[len("event:"):].strip()
            elif line.startswith("data:"):
                data_lines.append(line[len("data:"):].strip())
        if not data_lines:
            continue
        try:
            data = json.loads("\n".join(data_lines))
        except json.JSONDecodeError:
            continue
        if event_name:
            events[event_name] = data
        if event_name == "delta":
            if first_delta_at is None:
                first_delta_at = time.time() - started
            deltas.append(data.get("content", ""))
        event_name = None
    elapsed = time.time() - started
    return {"httpStatus": resp.status_code, "elapsed": round(elapsed, 3),
            "firstDelta": None if first_delta_at is None else round(first_delta_at, 3),
            "meta": events.get("meta"), "done": events.get("done"),
            "answer": "".join(deltas), "events": sorted(events)}


def reset_session(base_url, token, kb_id):
    """新建对话：清空该 (user, kb) 会话历史。

    D3 修正：产品用固定 sessionId `chat-<uid>-<kb>`，所有题共用同一会话；
    连问 5 轮后会触发会话压缩并把前几题内容带进上下文（A/B 实测污染 t49/t65）。
    评测必须每题独立，故每题提问前调用产品自带的 chat-session reset 接口。
    """
    resp = requests.post("%s/api/knowledge-bases/%d/chat-session" % (base_url, kb_id),
                         headers={"Authorization": "Bearer " + token}, timeout=15)
    if resp.status_code != 200:
        return False
    try:
        return resp.json().get("code") == 0
    except ValueError:
        return False


# ---------------------------------------------------------------- 造数

def seed(base_url, db, fixtures_path):
    fx = json.loads(Path(fixtures_path).read_text(encoding="utf-8"))
    kb_id = fx["kbId"]
    conn = pymysql.connect(host="127.0.0.1", port=3306, user="root", password="root",
                           database=db, autocommit=True, charset="utf8mb4")
    cur = conn.cursor()
    cur.execute("SELECT id FROM sys_user WHERE username = 'admin' LIMIT 1")
    uid = cur.fetchone()[0]
    produced = {}
    for table in fx["tables"]:
        tid, did = table["tableId"], table["docId"]
        keys = {"table_id": tid, "doc_id": did}
        cur.execute("DELETE FROM document_table_cell WHERE table_id = %(table_id)s", keys)
        cur.execute("DELETE FROM document_table_row WHERE table_id = %(table_id)s", keys)
        cur.execute("DELETE FROM document_table_column WHERE table_id = %(table_id)s", keys)
        cur.execute("DELETE FROM document_table WHERE id = %(table_id)s", keys)
        cur.execute("DELETE FROM `document` WHERE id = %(doc_id)s", keys)
        cur.execute("DELETE FROM knowledge_base WHERE id = %s", (kb_id,))
        cur.execute("INSERT INTO knowledge_base (id, name, created_by) VALUES (%s, %s, %s)",
                    (kb_id, fx["kbName"], uid))
        cur.execute("""
            INSERT INTO `document` (id, kb_id, filename, ext, size_bytes, stored_path, status,
              split_strategy, split_target_length, split_overlap, split_heading_level, uploaded_by)
            VALUES (%s, %s, %s, 'docx', 1, 'p', 'SUCCESS',
              'RECURSIVE_SEPARATOR', 500, 50, 2, %s)""",
                    (did, kb_id, table["filename"], uid))
        rows = table.get("rows")
        if rows is None:
            gen = table["rows_generated"]

            def fmt(tpl, n):
                return (tpl.replace("{n:02d}", "%02d" % n).replace("{n:03d}", "%03d" % n)
                        .replace("{n}", str(n)))
            rows = [[fmt(c, n) for c in gen["template"]] for n in range(1, gen["count"] + 1)]
        cur.execute("""
            INSERT INTO document_table (id, kb_id, doc_id, table_index, caption, source_type,
              header_row_count, column_count, data_row_count, cell_count, status,
              extractor_version, schema_version)
            VALUES (%s, %s, %s, %s, %s, 'DOCX', 1, %s, %s, %s, %s, 'd1', 1)""",
                    (tid, kb_id, did, table.get("tableIndex", 0), table["caption"],
                     len(table["columns"]), len(rows),
                     len(rows) * len(table["columns"]), table["status"]))
        for col in table["columns"]:
            cur.execute("""
                INSERT INTO document_table_column (id, table_id, col_index, header_text,
                  normalized_name, inferred_type, semantic_group, needs_review, dictionary_source)
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s, 'D1_SEED')""",
                        (tid * 100 + col["index"], tid, col["index"], col["header"],
                         col["header"], col["type"], col["group"],
                         1 if col.get("needsReview") else 0))
        cell_id = tid * 10000 + 1
        for i, row in enumerate(rows, start=1):
            row_id = tid * 1000 + i
            cur.execute("""INSERT INTO document_table_row (id, table_id, row_index, source_row_no,
                row_type) VALUES (%s, %s, %s, %s, 'DATA')""", (row_id, tid, i, i))
            for col in table["columns"]:
                value = row[col["index"]]
                vt, num_v, date_v = "TEXT", None, None
                if col["type"] in ("MONEY", "NUMBER"):
                    num_v, vt = value, col["type"]
                elif col["type"] == "DATE":
                    date_v = value + " 00:00:00"
                    vt = "DATE"
                elif col["type"] == "BOOL":
                    vt = "BOOL"
                cur.execute("""
                    INSERT INTO document_table_cell (id, table_id, row_id, row_index, col_index,
                      value_text, value_num, value_date, value_type)
                    VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s)""",
                        (cell_id, tid, row_id, i, col["index"], value, num_v, date_v, vt))
                cell_id += 1
        produced[table["key"]] = {"tableId": tid, "rows": len(rows)}
    cur.close()
    conn.close()
    return produced, kb_id


# ---------------------------------------------------------------- 主流程

def percentile(values, pct):
    if not values:
        return None
    ordered = sorted(values)
    if len(ordered) == 1:
        return ordered[0]
    k = (len(ordered) - 1) * pct / 100.0
    lo, hi = int(k), min(int(k) + 1, len(ordered) - 1)
    return round(ordered[lo] + (ordered[hi] - ordered[lo]) * (k - lo), 3)


def rejudge(jsonl_path, dataset, tol, out_path, report_path):
    """用当前严格口径重判历史答案（不连实例）。用于对比「宽松 2/5」与「严格 N/5」。"""
    all_q = {q["id"]: q for q in
             list(dataset["table_questions"]) + list(dataset["normal_questions"])}
    rows = []
    # 历史 JSONL 可能带 BOM（曾用 PowerShell 拼装），utf-8-sig 兼容两者
    for line in Path(jsonl_path).read_text(encoding="utf-8-sig").splitlines():
        if not line.strip():
            continue
        raw = json.loads(line)
        q = all_q.get(raw.get("id"))
        if not q:
            continue
        ok, reason, extras = judge_ex(q["expected"], raw.get("answer"), tol)
        # D3-fix：rag 题 route=None 等价 rag（toolAgent 只在 tool 路由下发）
        if q.get("expectedRoute") == "rag" and raw.get("route") in (None, "rag"):
            ok, reason = True, "route=rag"
        # 选表错误仍优先判 FAIL（保持与在线判分一致）
        accept = _accepted_tables(q)
        tids = [str(x) for x in (raw.get("tableIds") or [])]
        if q.get("expectedRoute") == "tool" and accept and tids \
                and not set(accept) & set(tids):
            ok, reason = False, "选表错误 want=%s got=%s" % (accept, tids)
        row = dict(raw)
        row.update({"preferredTool": q["expected"].get("preferredTool"),
                    "ok": ok, "reason": reason, "extras": extras,
                    "judgeMode": "strict-D1.1b",
                    "acceptTableIds": _accepted_tables(q),
                    "filterProbe": bool(q.get("filterProbe")),
                    "filterBypass": bool(
                        q.get("filterProbe") and tids
                        and str(q.get("tableId")) not in tids)})
        rows.append(row)
    table_rows = [r for r in rows if r.get("expectedRoute") == "tool"]
    normal_rows = [r for r in rows if r.get("expectedRoute") == "rag"]
    by_category = {}
    for r in table_rows:
        b = by_category.setdefault(r.get("category"), {"total": 0, "correct": 0})
        b["total"] += 1
        b["correct"] += 1 if r["ok"] else 0
    elapsed = [r["elapsed"] for r in rows if r.get("elapsed")]

    def pct(vals, p):
        if not vals:
            return None
        vals = sorted(vals)
        k = max(1, int(round(p / 100.0 * len(vals))))
        return round(vals[min(k, len(vals)) - 1], 3)

    summary = {
        "dataset": "rejudge:" + str(jsonl_path),
        "judgeMode": "strict-D1.1b",
        "total": len(rows),
        "correct": sum(1 for r in rows if r["ok"]),
        "tableTotal": len(table_rows),
        "tableCorrect": sum(1 for r in table_rows if r["ok"]),
        "normalTotal": len(normal_rows),
        "normalCorrect": sum(1 for r in normal_rows if r["ok"]),
        "byCategory": by_category,
        "filterProbe": _probe_stats(rows),
        "failed": [{"id": r["id"], "reason": r["reason"], "answer": (r.get("answer") or "")[:120],
                    "toolNames": r.get("toolNames"), "tableIds": r.get("tableIds")}
                   for r in rows if not r["ok"]],
        "withExtras": [r["id"] for r in rows if r.get("extras")],
        "p50": pct(elapsed, 50),
        "p95": pct(elapsed, 95),
    }
    out = Path(out_path) if out_path else Path(jsonl_path).with_suffix(".strict.jsonl")
    out.parent.mkdir(parents=True, exist_ok=True)
    with out.open("w", encoding="utf-8") as fh:
        for r in rows:
            fh.write(json.dumps(r, ensure_ascii=False) + "\n")
    rep = Path(report_path) if report_path else out.with_name(out.stem + "-summary.json")
    rep.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    for r in rows:
        print("%s %-4s %-9s ok=%s  %s" % ("PASS" if r["ok"] else "FAIL", r["id"],
                                          r.get("category"), r["ok"], r["reason"]))
    print("\nREJUDGE " + json.dumps(
        {k: summary[k] for k in ("total", "correct", "tableCorrect", "tableTotal",
                                 "normalCorrect", "normalTotal", "withExtras")},
        ensure_ascii=False))
    print("JSONL=" + str(out))
    print("SUMMARY_FILE=" + str(rep))
    return 0


def main(argv):
    ap = argparse.ArgumentParser()
    ap.add_argument("--base-url", default="http://127.0.0.1:8097")
    ap.add_argument("--dataset", default=str(DATASET))
    ap.add_argument("--fixtures", default=str(FIXTURES))
    ap.add_argument("--db", default=None, help="--seed 时要写入的库名（必须显式给）")
    ap.add_argument("--seed", action="store_true", help="先把 fixtures 落库")
    ap.add_argument("--ids", default=None, help="逗号分隔的题号，如 t01,t16")
    ap.add_argument("--limit", type=int, default=0, help="只跑前 N 题（0=全量）")
    ap.add_argument("--out", default="target/d1-tool-e2e.jsonl")
    ap.add_argument("--report", default=None, help="汇总 JSON（默认与 --out 同目录）")
    ap.add_argument("--tolerance", type=float, default=0.01)
    ap.add_argument("--profile", default="default", choices=["default", "full", "compact"],
                    help="只打标签，用于 S2 full/compact A/B 区分 JSONL 来源；不改服务端配置")
    ap.add_argument("--username", default="admin")
    ap.add_argument("--password", default="admin123")
    ap.add_argument("--sleep", type=float, default=0.4, help="题间间隔，避免压垮实例")
    ap.add_argument("--no-reset-session", action="store_true",
                    help="不逐题清会话（默认每题前 reset，保证题间无上下文污染）")
    ap.add_argument("--rejudge", default=None,
                    help="离线重判：给定历史 JSONL（不连实例、不花模型钱），用当前严格口径重算")
    args = ap.parse_args(argv)

    dataset = json.loads(Path(args.dataset).read_text(encoding="utf-8"))
    tol = args.tolerance

    if args.rejudge:
        return rejudge(args.rejudge, dataset, tol, args.out, args.report)

    # 先做数据集/题号校验，再连实例：非法题号不该先撞一次登录失败
    all_questions = list(dataset["table_questions"]) + list(dataset["normal_questions"])
    if args.ids:
        wanted = {x.strip() for x in args.ids.split(",") if x.strip()}
        unknown = wanted - {q["id"] for q in all_questions}
        if unknown:
            raise SystemExit("未知题号: %s" % sorted(unknown))

    seeded = None
    if args.seed:
        if not args.db:
            raise SystemExit("--seed 必须同时给 --db（隔离库名）")
        seeded, kb_id = seed(args.base_url, args.db, args.fixtures)
        print("SEED_OK db=%s kb=%s %s" % (args.db, kb_id,
                                          json.dumps(seeded, ensure_ascii=False)))

    token, user = login(args.base_url, args.username, args.password)
    print("LOGIN_OK user=%s uid=%s base=%s"
          % (user.get("username"), user.get("id"), args.base_url))

    questions = all_questions
    if args.ids:
        questions = [q for q in questions if q["id"] in wanted]
    if args.limit:
        questions = questions[: args.limit]

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    rows = []
    with out_path.open("w", encoding="utf-8") as fh:
        for q in questions:
            started = time.time()
            try:
                if not args.no_reset_session:
                    reset_session(args.base_url, token, q["kbId"])
                res = sse_ask(args.base_url, token, q["kbId"], q["question"])
            except Exception as exc:  # 网络/实例异常都落一条 error 记录
                res = {"httpStatus": None, "elapsed": round(time.time() - started, 3),
                       "firstDelta": None, "meta": None, "done": None,
                       "answer": "", "events": [], "error": str(exc)}
            meta = res.get("meta") or {}
            done = res.get("done") or {}
            tool_agent = meta.get("toolAgent") or done.get("toolAgent") or {}
            route = tool_agent.get("route")
            table_ids = [str(x) for x in tool_agent.get("tableIds") or []]
            usage = done.get("usage") or {}
            expected_route = q.get("expectedRoute")
            extras = []   # D3-fix: 非 tool 路由/异常分支不经过 judge_ex，避免 UnboundLocal

            # D3-fix：产品只在 tool 路由下发 meta.toolAgent，rag 时整块省略 →
            # SSE 侧 route=None 等价于 rag（服务端 event=tool_agent 记 route=rag）。
            route_ok = route == expected_route or (
                expected_route == "rag" and route in (None, "rag"))
            if expected_route == "rag":
                ok, reason = route_ok, ("route=rag" if route_ok else "误触发 route=%s" % route)
            else:
                if not route_ok:
                    ok, reason = False, "route=%s 非 tool" % route
                else:
                    accept = _accepted_tables(q)
                    table_ok = (not accept) or bool(set(accept) & set(table_ids)) \
                        or not table_ids
                    ok, reason, extras = judge_ex(q["expected"], res.get("answer"), tol)
                    if not table_ok:
                        ok, reason = False, "选表错误 want=%s got=%s" % (accept, table_ids)
                    elif ok:
                        reason = reason + ("；表=%s" % (table_ids or "未给"))
            filter_bypass = bool(
                q.get("filterProbe") and table_ids
                and str(q.get("tableId")) not in table_ids)
            row = {
                "id": q["id"], "category": q.get("category", "normal"),
                "profile": args.profile,
                "question": q["question"], "expectedRoute": expected_route,
                "route": route, "rule": tool_agent.get("rule"),
                "calls": tool_agent.get("calls"),
                "toolNames": tool_agent.get("toolNames"),
                "rounds": tool_agent.get("rounds"),
                "singleRound": tool_agent.get("singleRound"),
                "stage1Ms": tool_agent.get("stage1Ms"),
                "tableIds": table_ids, "expectedTableId": q.get("tableId"),
                "acceptTableIds": _accepted_tables(q),
                "preferredTool": q["expected"].get("preferredTool"),
                "filterProbe": bool(q.get("filterProbe")),
                "filterBypass": filter_bypass,
                "ok": ok, "reason": reason, "extras": extras,
                "answer": res.get("answer"),
                "elapsed": res.get("elapsed"), "firstDelta": res.get("firstDelta"),
                "httpStatus": res.get("httpStatus"),
                "usage": usage, "costUsd": usage.get("costUsd"),
                "refusal": bool(meta.get("refusal", done.get("refusal"))),
                "error": res.get("error"),
            }
            rows.append(row)
            fh.write(json.dumps(row, ensure_ascii=False) + "\n")
            print("%s %-4s %-9s route=%-5s %5ss ok=%s  %s"
                  % ("PASS" if ok else "FAIL", row["id"], row["category"], route,
                     row["elapsed"], ok, reason))
            time.sleep(args.sleep)

    table_rows = [r for r in rows if r["expectedRoute"] == "tool"]
    normal_rows = [r for r in rows if r["expectedRoute"] == "rag"]
    elapsed = [r["elapsed"] for r in rows if r["elapsed"]]
    costs = [r["costUsd"] for r in rows if isinstance(r["costUsd"], (int, float))]
    by_category = {}
    for r in table_rows:
        bucket = by_category.setdefault(r["category"], {"total": 0, "correct": 0})
        bucket["total"] += 1
        bucket["correct"] += 1 if r["ok"] else 0
    select_errors = [r["id"] for r in table_rows
                     if r["route"] == "tool" and r["acceptTableIds"]
                     and r["tableIds"]
                     and not set(map(str, r["acceptTableIds"])) & set(r["tableIds"])]
    false_triggers = [r["id"] for r in normal_rows if r["route"] == "tool"]
    summary = {
        "dataset": args.dataset,
        "profile": args.profile,
        "db": args.db,
        "startedAt": time.strftime("%Y-%m-%dT%H:%M:%S"),
        "total": len(rows),
        "correct": sum(1 for r in rows if r["ok"]),
        "tableTotal": len(table_rows),
        "tableCorrect": sum(1 for r in table_rows if r["ok"]),
        "normalTotal": len(normal_rows),
        "normalCorrect": sum(1 for r in normal_rows if r["ok"]),
        "byCategory": by_category,
        "selectErrors": select_errors,
        "filterProbe": _probe_stats(rows),
        "selectErrorRate": (round(len(select_errors) / len(table_rows), 4)
                            if table_rows else None),
        "falseTriggers": false_triggers,
        "withExtras": [r["id"] for r in rows if r.get("extras")],
        "p50": percentile(elapsed, 50),
        "p95": percentile(elapsed, 95),
        "firstDeltaP50": percentile([r["firstDelta"] for r in rows if r["firstDelta"]], 50),
        "costTotalUsd": round(sum(costs), 8) if costs else None,
        "costPerQuestionUsd": round(sum(costs) / len(costs), 8) if costs else None,
        "costMissing": sum(1 for r in rows if r["costUsd"] is None),
        "errors": [r["id"] for r in rows if r["error"] or not r["httpStatus"] == 200],
    }
    report_path = Path(args.report) if args.report else out_path.with_name(
        out_path.stem.replace(".jsonl", "") + "-summary.json")
    report_path.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n",
                           encoding="utf-8")
    print("\nSUMMARY " + json.dumps(
        {k: summary[k] for k in ("total", "correct", "tableCorrect", "tableTotal",
                                 "normalCorrect", "normalTotal", "selectErrors",
                                 "falseTriggers", "p50", "p95", "costPerQuestionUsd")},
        ensure_ascii=False))
    print("JSONL=" + str(out_path))
    print("SUMMARY_FILE=" + str(report_path))
    return 0 if summary["correct"] == summary["total"] else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))