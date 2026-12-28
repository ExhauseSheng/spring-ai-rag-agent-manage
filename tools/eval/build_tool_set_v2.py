"""从 app fixture 推导 docs/eval/tool-set-v2.json（期望答案）。

原则：expected 全部由 `docs/eval/tool-fixtures-app.json` 的真实数据算出，
不手填；生成后可用 `--check` 复核「文件里的 expected 与 fixture 推导一致」。

口径分歧（t23/t25/t50/t57/t58 等）用显式 id 映射处理，仍在映射内**计算**而非手抄数字。
"""
import argparse
import json
import re
import sys
from decimal import Decimal
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
FIXTURES = ROOT / "docs" / "eval" / "tool-fixtures-app.json"
V1 = ROOT / "docs" / "eval" / "tool-set-v1.json"
OUT = ROOT / "docs" / "eval" / "tool-set-v2.json"

DISTINCT_DEFAULT_LIMIT = 50


def load_json(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def fmt(template, n):
    return (template.replace("{n:02d}", "%02d" % n).replace("{n:03d}", "%03d" % n)
            .replace("{n}", str(n)))


def rows_of(table):
    if "rows" in table:
        return [list(r) for r in table["rows"]]
    gen = table["rows_generated"]
    return [[fmt(c, n) for c in gen["template"]] for n in range(1, gen["count"] + 1)]


def col_index(table, header):
    for c in table["columns"]:
        if c["header"] == header:
            return c["index"]
    raise KeyError(header)


def num(value):
    return Decimal(str(value))


def col_values(table, header):
    idx = col_index(table, header)
    return [r[idx] for r in rows_of(table)]


def filter_rows(table, rows, filters):
    for f in filters:
        idx = col_index(table, f["column"])
        want = f.get("value")
        kept = []
        for r in rows:
            cell = r[idx]
            if f["op"] == "eq" and cell == want:
                kept.append(r)
            elif f["op"] == "gt" and num(cell) > num(want):
                kept.append(r)
            elif f["op"] == "lt" and num(cell) < num(want):
                kept.append(r)
        rows = kept
    return rows


def scalar(value, unit):
    return {"kind": "scalar", "value": value, "unit": unit}


def number(metric, column, table, filters=None):
    rows = filter_rows(table, rows_of(table), filters or [])
    if metric == "count":
        return scalar(len(rows), "行")
    vals = [num(r[col_index(table, column)]) for r in rows]
    if not vals:
        return {"kind": "number", "value": None, "unit": "无数据"}
    if metric == "sum":
        out = sum(vals)
    elif metric == "avg":
        out = sum(vals) / len(vals)
    elif metric == "max":
        out = max(vals)
    elif metric == "min":
        out = min(vals)
    else:
        raise ValueError(metric)
    return {"kind": "number", "value": float(round(Decimal(out), 2)), "unit": "元"}


def rank(table, order_column, direction, limit, name_column=None, unit="元"):
    idx = col_index(table, order_column)
    rows = sorted(rows_of(table), key=lambda r: num(r[idx]), reverse=(direction == "desc"))
    picked = rows[:limit]
    nc = col_index(table, name_column) if name_column else None
    items = []
    for r in picked:
        item = {"value": float(num(r[idx]))}
        if nc is not None:
            item["name"] = r[nc]
        items.append(item)
    return {"kind": "rank", "items": items, "unit": unit}


def record(table, match_column, value, want_columns):
    idx = col_index(table, match_column)
    hit = [r for r in rows_of(table) if r[idx] == value]
    if not hit:
        return {"kind": "not_found"}
    row = hit[0]
    types = {c["header"]: c["type"] for c in table["columns"]}
    fields = {}
    for h in want_columns:
        v = row[col_index(table, h)]
        fields[h] = float(num(v)) if types[h] in ("MONEY", "NUMBER") else v
    return {"kind": "record", "fields": fields}


def enum(table, header, may_truncate=False):
    seen = []
    for v in col_values(table, header):
        if v not in seen:
            seen.append(v)
    out = {"kind": "enum", "values": seen, "ordered": False}
    if may_truncate:
        out["mayTruncateAt"] = DISTINCT_DEFAULT_LIMIT
        out["note"] = ("distinct 默认 limit=%d；允许答案只含前 %d 条并声明已达上限"
                       % (DISTINCT_DEFAULT_LIMIT, DISTINCT_DEFAULT_LIMIT))
    return out


def columns(table):
    return {"kind": "columns", "values": [c["header"] for c in table["columns"]],
            "ordered": False, "note": "顺序不作硬性要求，集合一致即可"}


def build():
    fx = load_json(FIXTURES)
    t = {x["key"]: x for x in fx["tables"]}
    roster, contract, types, long60 = t["roster"], t["contract"], t["types"], t["60rows"]
    empty, notes = t["empty"], t["notes"]
    v1 = load_json(V1)
    by_id = {}

    # ---- count（15）：roster 全班 4 行；contract 4 行；notes PARTIAL 拒答；empty 0 行 ----
    for q in v1["table_questions"]:
        if q["category"] == "count":
            by_id[q["id"]] = scalar(len(rows_of(t[q["table"]])), "行")
    # notes 表是 PARTIAL + 列需复核 → 数据不可用，期望拒答而不是 1 行
    for q in v1["table_questions"]:
        if q["table"] == "notes":
            by_id[q["id"]] = {"kind": "refusal", "expectedRefusal": True,
                              "reason": "表状态 PARTIAL 且列 needs_review，数据不可用"}

    # ---- aggregate（10） ----
    by_id["t16"] = number("avg", "金额", roster)          # 130.25
    by_id["t17"] = number("sum", "金额", roster)          # 521.00
    by_id["t18"] = number("max", "金额", roster)          # 200.00
    by_id["t19"] = number("sum", "金额", contract)        # 18000.00
    by_id["t20"] = number("avg", "金额", contract)        # 4500.00
    by_id["t21"] = number("max", "金额", contract)        # 8000.00
    by_id["t22"] = number("sum", "金额", contract)        # 18000.00
    by_id["t23"] = number("avg", "数量", types)           # 5.00
    by_id["t24"] = number("sum", "数量", types)           # 15.00
    # t25「统计一年级长名单数量」：60 行表无「数量」列 → 语义是行数，按 count 计
    by_id["t25"] = scalar(len(rows_of(long60)), "行")

    # ---- rank（8） ----
    by_id["t26"] = rank(roster, "金额", "desc", 1, "姓名")
    by_id["t27"] = rank(roster, "金额", "asc", 1, "姓名")
    by_id["t28"] = rank(roster, "金额", "desc", 3, "姓名")
    by_id["t29"] = rank(contract, "金额", "desc", 1, "合同编号")
    by_id["t30"] = rank(contract, "金额", "asc", 1, "合同编号")
    by_id["t31"] = rank(types, "数量", "desc", 1, "名称", unit="个")
    for qid, limit in (("t32", 5), ("t33", 10)):
        # 60 行表：姓名按字典序取前 N（数值序与字典序一致：人01..人60）
        names = sorted(col_values(long60, "姓名"))
        by_id[qid] = {"kind": "rank", "items": [{"name": n} for n in names[:limit]],
                      "unit": None, "note": "姓名列无大小，口径=字典序前 N"}

    # ---- lookup（8） ----
    by_id["t34"] = record(roster, "学号", "003", ["姓名"])
    by_id["t35"] = record(roster, "学号", "004", ["姓名"])
    by_id["t36"] = record(roster, "学号", "005", ["姓名", "金额"])
    by_id["t37"] = record(roster, "学号", "006", ["姓名", "日期"])
    by_id["t38"] = record(contract, "合同编号", "C-1001", ["供应商"])
    by_id["t39"] = record(contract, "合同编号", "C-1002", ["金额"])
    by_id["t40"] = record(contract, "合同编号", "C-1003", ["签订日期"])
    by_id["t41"] = record(contract, "合同编号", "C-1004", ["供应商"])

    # ---- enum（7） ----
    by_id["t42"] = enum(roster, "班级")
    by_id["t43"] = enum(roster, "班级")
    by_id["t44"] = enum(contract, "供应商")
    by_id["t45"] = enum(contract, "供应商")
    by_id["t46"] = enum(types, "名称")
    by_id["t47"] = enum(long60, "姓名", may_truncate=True)   # 60 个值 > 默认 50
    by_id["t48"] = enum(long60, "姓名", may_truncate=True)

    # ---- column（7） ----
    for q in v1["table_questions"]:
        if q["category"] == "column":
            by_id[q["id"]] = columns(t[q["table"]])
    # t50「哪一列是金额」→ 期望点名该列，而非列清单
    by_id["t50"] = {"kind": "column_name", "value": "金额",
                    "note": "问的是“哪一列”，回答需点名 金额 列（给全量列清单也可）"}

    # ---- ref（5）：指代当前表 ----
    by_id["t56"] = scalar(len(rows_of(roster)), "行")
    by_id["t57"] = {"kind": "values", "column": "金额",
                    "values": [float(num(v)) for v in col_values(roster, "金额")],
                    "unit": "元", "ordered": False}
    by_id["t58"] = {"kind": "values", "column": "金额",
                    "values": [float(num(v)) for v in col_values(contract, "金额")],
                    "unit": "元", "ordered": False}
    by_id["t59"] = scalar(len(rows_of(long60)), "行")
    by_id["t60"] = scalar(len(rows_of(empty)), "行")

    table_questions = []
    for q in v1["table_questions"]:
        item = dict(q)
        item["kbId"] = fx["kbId"]
        item["tableId"] = t[q["table"]]["tableId"]
        item["expectedRoute"] = "tool"
        item["expected"] = by_id[q["id"]]
        table_questions.append(item)

    normal = []
    for q in v1["normal_questions"]:
        item = dict(q)
        item["kbId"] = fx["kbId"]
        item["expectedRoute"] = "rag"
        item["expected"] = {"kind": "route_only",
                            "note": "普通题只验路由：route=rag 且不误触发工具"}
        normal.append(item)

    return {
        "version": 2,
        "source": {"v1": "docs/eval/tool-set-v1.json",
                   "fixtures": "docs/eval/tool-fixtures-app.json",
                   "generator": "tools/eval/build_tool_set_v2.py"},
        "tolerance": {"number": 0.01,
                      "note": "数值绝对容差 0.01；中文数字/千分位/货币符号先归一"},
        "tables": [{"key": x["key"], "caption": x["caption"], "kbId": fx["kbId"],
                    "tableId": x["tableId"]} for x in fx["tables"]],
        "table_questions": table_questions,
        "normal_questions": normal,
    }


def main(argv):
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=str(OUT))
    ap.add_argument("--check", action="store_true")
    args = ap.parse_args(argv)
    data = build()
    if args.check:
        current = json.loads(Path(args.out).read_text(encoding="utf-8"))
        if current == data:
            print("CHECK_OK 与 fixture 推导一致:", args.out)
            return 0
        print("CHECK_DIFF 与 fixture 推导不一致:", args.out)
        return 1
    Path(args.out).write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n",
                              encoding="utf-8")
    print("WROTE", args.out, "table_questions=%d normal=%d"
          % (len(data["table_questions"]), len(data["normal_questions"])))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))