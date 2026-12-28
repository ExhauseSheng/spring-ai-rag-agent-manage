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

默认只跑 `--ids`/`--limit` 指定的题；不给就是全量 60（成本较高，谨慎）。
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

CN_DIGITS = {"零": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6,
             "七": 7, "八": 8, "九": 9}
CN_UNITS = {"十": 10, "百": 100, "千": 1000}
REFUSAL_MARK = "未找到相关内容"


# ---------------------------------------------------------------- 归一化 / 判定

def cn_to_int(text):
    """把纯中文数字（十、二十三、一百零五…）转 int；非纯中文返回 None。"""
    if not text or not all(c in CN_DIGITS or c in CN_UNITS for c in text):
        return None
    total, section, digit = 0, 0, 0
    for c in text:
        if c in CN_DIGITS:
            digit = CN_DIGITS[c]
        else:
            unit = CN_UNITS[c]
            section += (digit if digit else 1) * unit
            digit = 0
    return total + section + digit


def to_number(token):
    """'1,200.50' / '120.50' / '¥120.5元' / '一百二十' → Decimal。"""
    token = token.strip().replace(",", "").replace("，", "")
    token = re.sub(r"[¥￥$元人民币个行条份人位]", "", token).strip()
    direct = cn_to_int(token)
    if direct is not None:
        return Decimal(direct)
    try:
        return Decimal(token)
    except InvalidOperation:
        return None


def numbers_in(text):
    """按出现顺序抽出文本里所有数值（含中文数字）。"""
    out = []
    for raw in re.findall(r"[-+]?\d[\d,]*\.?\d*", text):
        v = to_number(raw)
        if v is not None:
            out.append(v)
    if not out:
        for raw in re.findall(r"[零一二两三四五六七八九十百千]+", text):
            v = cn_to_int(raw)
            if v is not None:
                out.append(Decimal(v))
    return out


def norm_text(text):
    return re.sub(r"\s+", "", text or "").replace("：", ":").replace("，", ",")


def has_all(answer, needles):
    a = norm_text(answer)
    return all(norm_text(n) in a for n in needles)


def has_any(answer, needles):
    a = norm_text(answer)
    return any(norm_text(n) in a for n in needles)


def close_enough(a, b, tol):
    try:
        return abs(Decimal(str(a)) - Decimal(str(b))) <= Decimal(str(tol))
    except (InvalidOperation, TypeError):
        return False


def judge(expected, answer, tol):
    """返回 (ok, reason)。与单测同口径：数值容差、枚举顺序无关、拒答判定。"""
    kind = expected.get("kind")
    ans = answer or ""
    if kind == "refusal":
        ok = REFUSAL_MARK in ans
        return ok, ("命中拒答话术" if ok else "未拒答（期望拒答）")
    if expected.get("expectedRefusal"):
        ok = REFUSAL_MARK in ans
        return ok, ("命中拒答话术" if ok else "未拒答")
    if kind == "route_only":
        return True, "只验路由"
    if kind == "scalar":
        want = expected.get("value")
        if want is None:
            return REFUSAL_MARK in ans, "空值应拒答"
        nums = numbers_in(ans)
        ok = any(close_enough(n, want, tol) for n in nums)
        return ok, ("数值 %s 命中" % want if ok else "答案数值 %s 不含 %s"
                    % ([str(n) for n in nums][:6], want))
    if kind == "number":
        want = expected.get("value")
        if want is None:
            return REFUSAL_MARK in ans, "无数据应拒答"
        nums = numbers_in(ans)
        ok = any(close_enough(n, want, tol) for n in nums)
        return ok, ("数值 %s 命中" % want if ok else "答案数值 %s 不含 %s"
                    % ([str(n) for n in nums][:6], want))
    if kind == "rank":
        items = expected.get("items") or []
        names = [i["name"] for i in items if i.get("name")]
        values = [i["value"] for i in items if "value" in i]
        if names:
            ok = has_all(ans, names)
            return ok, ("顺序/成员命中 %s" % names if ok else "答案缺 %s"
                        % [n for n in names if norm_text(n) not in norm_text(ans)])
        nums = numbers_in(ans)
        ok = all(any(close_enough(n, v, tol) for n in nums) for v in values)
        return ok, ("数值成员命中" if ok else "答案数值不全")
    if kind == "record":
        fields = expected.get("fields") or {}
        missing = []
        for name, want in fields.items():
            if isinstance(want, float):
                nums = numbers_in(ans)
                if not any(close_enough(n, want, tol) for n in nums):
                    missing.append("%s=%s" % (name, want))
            else:
                if norm_text(str(want)) not in norm_text(ans):
                    missing.append("%s=%s" % (name, want))
        return not missing, ("字段命中" if not missing else "缺 %s" % missing)
    if kind == "enum":
        want = expected.get("values") or []
        if expected.get("mayTruncateAt"):
            limit = expected["mayTruncateAt"]
            # 允许只给前 limit 条（并声明已截断），但不许漏前 limit 条里的值
            subset = want[:limit]
            ok = has_all(ans, subset)
            return ok, ("前 %d 条命中（允许截断）" % limit if ok else "前 %d 条有缺失" % limit)
        ok = has_all(ans, want)
        return ok, ("枚举 %d 项命中" % len(want) if ok else "枚举缺项 %d" % len(want))
    if kind == "columns":
        want = expected.get("values") or []
        ok = has_all(ans, want)
        return ok, ("列 %d 项命中" % len(want) if ok else "列缺项")
    if kind == "column_name":
        ok = norm_text(expected["value"]) in norm_text(ans)
        return ok, ("点名 %s" % expected["value"] if ok else "未点名 %s" % expected["value"])
    if kind == "values":
        vals = expected.get("values") or []
        nums = numbers_in(ans)
        ok = all(any(close_enough(n, v, tol) for n in nums) for v in vals)
        return ok, ("值集合命中（%d 项）" % len(vals) if ok else "值集合不全")
    return False, "未知 expected.kind=%s" % kind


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
                    (tid, kb_id, did, table["key"], table["caption"], len(table["columns"]),
                     len(rows), len(rows) * len(table["columns"]), table["status"]))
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
    ap.add_argument("--username", default="admin")
    ap.add_argument("--password", default="admin123")
    ap.add_argument("--sleep", type=float, default=0.4, help="题间间隔，避免压垮实例")
    args = ap.parse_args(argv)

    dataset = json.loads(Path(args.dataset).read_text(encoding="utf-8"))
    tol = args.tolerance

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

            route_ok = route == expected_route
            if expected_route == "rag":
                ok, reason = route_ok, ("route=rag" if route_ok else "误触发 route=%s" % route)
            else:
                if not route_ok:
                    ok, reason = False, "route=%s 非 tool" % route
                else:
                    want_table = str(q.get("tableId")) if q.get("tableId") else None
                    table_ok = want_table is None or want_table in table_ids or not table_ids
                    ok, reason = judge(q["expected"], res.get("answer"), tol)
                    if not table_ok:
                        ok, reason = False, "选表错误 want=%s got=%s" % (want_table, table_ids)
                    elif ok:
                        reason = reason + ("；表=%s" % (table_ids or "未给"))
            row = {
                "id": q["id"], "category": q.get("category", "normal"),
                "question": q["question"], "expectedRoute": expected_route,
                "route": route, "rule": tool_agent.get("rule"),
                "calls": tool_agent.get("calls"),
                "toolNames": tool_agent.get("toolNames"),
                "tableIds": table_ids, "expectedTableId": q.get("tableId"),
                "ok": ok, "reason": reason,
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
                     if r["route"] == "tool" and r["expectedTableId"]
                     and r["tableIds"] and str(r["expectedTableId"]) not in r["tableIds"]]
    false_triggers = [r["id"] for r in normal_rows if r["route"] == "tool"]
    summary = {
        "dataset": args.dataset,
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
        "selectErrorRate": (round(len(select_errors) / len(table_rows), 4)
                            if table_rows else None),
        "falseTriggers": false_triggers,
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