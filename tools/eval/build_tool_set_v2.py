"""从 app fixture 推导 docs/eval/tool-set-v2.json（期望答案）。

原则：expected 全部由 `docs/eval/tool-fixtures-app.json` 的真实数据算出，
不手填；生成后可用 `--check` 复核「文件里的 expected 与 fixture 推导一致」。

口径分歧（t23/t25/t50/t57/t58 等）用显式 id 映射处理，仍在映射内**计算**而非手抄数字。
"""
import argparse
import functools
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
_V1_BY_ID = {}

# D1.2（方案 A）：v1 冻结不改。拆表后：
#   roster3(5001,一年级三班花名册,2 行) / roster4(5007,一年级四班花名册,2 行)
#   mixed(5008,一年级花名册（三班/四班）,4 行) —— **只给 t61-t64 四道 filter 题用**
#   wide(5009,宽表演示表,25 列 c01-c25 × 2 行) —— **只给 t65/t66 两道宽表题用**
#     （25 列 > 候选块注入上限 20 列，覆盖「候选截断→补轮取 schema」路径）
# 班级题全部落在单班表（题面里的班名 = 表名，不靠 filter），
# 因此只有原本落在「混班 roster」的四班 lookup 题需要改表。
QUESTION_TABLE_OVERRIDE = {
    "t36": "roster4",   # 学号 005 的金额（王五，四班）
    "t37": "roster4",   # 学号 006 的日期（赵六，四班）
}
# t28「一年级三班金额前3」在三班表只有 2 行，语义上应回「前 2」→ 留在三班表并注明
CLASS_COLUMN = "班级"

# D1.4（2026-12-29）：消灭「依赖上文的指代题面」。
#   runner 逐题清会话，指代词（这张表/上表）没有指代对象 → 该题对任何臂都不公平，
#   会污染单题正确率。改为**显式点表名**，语义不变（仍是 ref 类：先锁定表再取数）。
#   v1 冻结不动，只在 v2 生成时覆盖题面。
#   写法约束：caption 必须是问句的**完整子串**（TableCardRepository.exactCandidates 用
#   `normalize(caption) in normalize(query)` + `caption LIKE %query%` 双向匹配），
#   所以统一成「<caption> + 自然问句」，既不指代上文、也能被表发现命中。
QUESTION_TEXT_OVERRIDE = {
    "t56": "一年级三班花名册一共有几行",   # 原「这张表一共几行」
    "t58": "采购合同台账有哪些金额",       # 原「上表中采购合同的金额」
    "t59": "一年级长名单一共有多少人",     # 原「这张表有多少人」
    "t60": "空白统计表一共有几行",         # 原「这张表一共几行」
}

# 题面里出现「X班」的班级限定（一字班名，覆盖一年级三班/三班/3班）
CLASS_RE = re.compile(r"([一二三四五六七八九十\d]+)班")
# 班级列的值形如「一年级三班」：抓末尾学年+班
VALUE_CLASS_RE = re.compile(r"([一二三四五六七八九十\d]+)班$")
CN_NUM = {"一": "1", "二": "2", "三": "3", "四": "4", "五": "5", "六": "6",
          "七": "7", "八": "8", "九": "9", "十": "10"}


@functools.lru_cache(maxsize=8)
def _load_cached(path_str):
    return json.loads(Path(path_str).read_text(encoding="utf-8"))


def load_json(path):
    return _load_cached(str(path))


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


def class_of(value):
    """「一年级三班」→ '3'；非班级值返回 None。"""
    m = VALUE_CLASS_RE.search(str(value))
    if not m:
        return None
    raw = m.group(1)
    return str(CN_NUM.get(raw, raw))


def question_class(question, table):
    """题面含「X班」且该表确有班级列 → '3'；否则 None（=全表口径）。"""
    headers = [c["header"] for c in table["columns"]]
    if CLASS_COLUMN not in headers:
        return None
    m = CLASS_RE.search(question or "")
    if not m:
        return None
    raw = m.group(1)
    return str(CN_NUM.get(raw, raw))


def scoped_rows(table, question):
    """按题面的班级限定过滤行；无限定则全表。"""
    rows = rows_of(table)
    want = question_class(question, table)
    if want is None:
        return rows, None
    idx = col_index(table, CLASS_COLUMN)
    kept = [r for r in rows if class_of(r[idx]) == want]
    return kept, want


def scalar(value, unit):
    return {"kind": "scalar", "value": value, "unit": unit}


def number(metric, column, table, filters=None, rows=None):
    rows = (filter_rows(table, rows, filters or []) if rows is not None
            else filter_rows(table, rows_of(table), filters or []))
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


def rank(table, order_column, direction, limit, name_column=None, unit="元",
         rows=None, candidates=None):
    idx = col_index(table, order_column)
    rows = sorted(rows if rows is not None else rows_of(table),
                  key=lambda r: num(r[idx]), reverse=(direction == "desc"))
    picked = rows[:limit]
    nc = col_index(table, name_column) if name_column else None
    items = []
    for r in picked:
        item = {"value": float(num(r[idx]))}
        if nc is not None:
            item["name"] = r[nc]
        items.append(item)
    out = {"kind": "rank", "items": items, "unit": unit}
    if nc is not None:
        # D1.1：成员集合相等判定需要“该列全部候选”，否则“多出的成员”抓不到
        out["candidates"] = (candidates if candidates is not None
                             else col_values(table, table["columns"][nc]["header"]))
    return out


def record(table, match_column, value, want_columns, context_columns=None):
    """record 期望。

    D1.5：`want_columns` = **题面真正问到的字段**（判定通过条件）；`context_columns`
    是同一行的旁证字段（姓名等），只落进 `expected.contextFields` 常量与
    `contextExcludeValues`（该字段同列其他值），用于抓「张冠李戴」，**不要求答案出现**。
    依据产品 ANSWER_RULES「只回用户问到的值，不扩散未请求列」。
    """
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
    # D1.1：同一列其他实体的取值（答案里出现 = 串行/幻觉，判 FAIL）
    exclude = []
    for h in want_columns:
        if types[h] in ("MONEY", "NUMBER"):
            continue
        others = [x for x in col_values(table, h) if x != row[col_index(table, h)]]
        for x in others:
            if x not in exclude:
                exclude.append(x)
    out = {"kind": "record", "fields": fields, "excludeValues": exclude}
    if context_columns:
        ctx, ctx_exclude = {}, {}
        for h in context_columns:
            if h in fields:
                continue
            v = row[col_index(table, h)]
            ctx[h] = float(num(v)) if types[h] in ("MONEY", "NUMBER") else v
            if types[h] not in ("MONEY", "NUMBER"):
                others = [x for x in col_values(table, h) if x != v]
                if others:
                    ctx_exclude[h] = others
        if ctx:
            out["contextFields"] = ctx
        if ctx_exclude:
            out["contextExcludeValues"] = ctx_exclude
        out["note"] = ("fields=题面请求字段（判定条件）；contextFields=同行旁证字段"
                       "（只用于识别张冠李戴，不要求答案出现）")
    return out


def enum(table, header, may_truncate=False, rows=None, candidates=None,
         preferred_tool=None, all_requested=False):
    seen = []
    for v in (col_values_of(rows, table, header) if rows is not None
              else col_values(table, header)):
        if v not in seen:
            seen.append(v)
    out = {"kind": "enum", "values": seen, "ordered": False}
    # D1.1：候选全集用于识别“期望外的幻觉值”；有班级限定的题不做集合相等（题面歧义）
    raw_cands = list(candidates if candidates is not None else col_values(table, header))
    out["candidates"] = list(dict.fromkeys(raw_cands))
    # D1.1b：方案 A 拆表后所有 enum 题都是单班表 / 无班级列，不再需要 strict:false（保留参数备用）
    if may_truncate:
        out["mayTruncateAt"] = DISTINCT_DEFAULT_LIMIT
        if all_requested:
            # D1.5：题面要“全部”时，正确工具是 distinct_values（maxDistinct=200），
            #   get_table_rows 默认 limit=20 / 上限 50 物理上拿不全。preferredTool 只记录不参与判定。
            out["preferredTool"] = preferred_tool or "distinct_values"
            out["note"] = ("题面要求列出全部 %d 项：期望 distinct_values 全量返回"
                           "（maxDistinct=200 ≥ %d）；允许退化为前 %d 条并声明截断；"
                           "答案为空或只给前 20 条（get_table_rows 默认 limit）判 FAIL"
                           % (len(seen), len(seen), DISTINCT_DEFAULT_LIMIT))
        else:
            out["note"] = ("distinct 默认 limit=%d；允许答案只含前 %d 条并声明已达上限"
                           % (DISTINCT_DEFAULT_LIMIT, DISTINCT_DEFAULT_LIMIT))
    return out


def columns(table):
    return {"kind": "columns", "values": [c["header"] for c in table["columns"]],
            "ordered": False, "note": "顺序不作硬性要求，集合一致即可"}


def q_of(qid):
    """按题号取 v1 题面（build 前已加载到 _V1_BY_ID）。"""
    return _V1_BY_ID[qid]["question"]


def col_values_of(rows, table, header):
    idx = col_index(table, header)
    return [r[idx] for r in rows]


def build():
    fx = load_json(FIXTURES)
    t = {x["key"]: x for x in fx["tables"]}
    roster3, roster4 = t["roster3"], t["roster4"]
    mixed, contract, types = t["mixed"], t["contract"], t["types"]
    long60 = t["60rows"]
    empty, notes = t["empty"], t["notes"]
    v1 = load_json(V1)
    global _V1_BY_ID
    _V1_BY_ID = {q["id"]: q for q in v1["table_questions"]}
    by_id = {}
    # 方案 A：题目实际指向的表（默认沿用 v1 的 table 字段）
    # v1 的 table 字段里 `roster` 现叫 `roster3`（拆表后改名），其余 key 不变
    V1_TABLE_ALIAS = {"roster": "roster3"}
    qt = {q["id"]: t[QUESTION_TABLE_OVERRIDE.get(
              q["id"], V1_TABLE_ALIAS.get(q["table"], q["table"]))]
          for q in v1["table_questions"]}

    # D1.2：4 道 filter 专项题（v1 之外新增；题面自带班名 + 混班表名）
    FILTER_QUESTIONS = [
        ("t61", "count", "一年级花名册里三班有多少人"),
        ("t62", "aggregate", "一年级花名册里三班平均金额"),
        ("t63", "rank", "一年级花名册里三班金额最高"),
        ("t64", "enum", "一年级花名册里四班有哪些人"),
    ]

    # D1.3：2 道宽表专项题（25 列；v1 之外新增）
    # t65 列清单（集合相等 + 形状守卫：只答 20 列 / 编造 c26 都判错）
    # t66 第 22 列的两行值（文本值集合相等，靠行序无关判定）
    WIDE_QUESTIONS = [
        ("t65", "column", "宽表演示表有哪些列"),
        ("t66", "lookup", "宽表演示表第22列的值"),
    ]

    # ---- count（15）：roster3 2 行；contract 4 行；notes PARTIAL 拒答；empty 0 行 ----
    for q in v1["table_questions"]:
        if q["category"] == "count":
            # 单班表直接数全表（不再需要 filter）
            tb = qt[q["id"]]
            by_id[q["id"]] = scalar(len(scoped_rows(tb, q["question"])[0]), "行")
    # notes 表是 PARTIAL + 列需复核 → 数据不可用，期望拒答而不是 1 行
    for q in v1["table_questions"]:
        if qt[q["id"]]["key"] == "notes":
            by_id[q["id"]] = {"kind": "refusal", "expectedRefusal": True,
                              "reason": "表状态 PARTIAL 且列 needs_review，数据不可用"}

    # ---- aggregate（10） ----
    # D1.2：班级题落在单班表，不靠 filter；filter 语义由 t61-t64 专测（见下）。
    by_id["t16"] = number("avg", "金额", qt["t16"], rows=scoped_rows(qt["t16"], q_of("t16"))[0])
    by_id["t17"] = number("sum", "金额", qt["t17"], rows=scoped_rows(qt["t17"], q_of("t17"))[0])
    by_id["t18"] = number("max", "金额", qt["t18"], rows=scoped_rows(qt["t18"], q_of("t18"))[0])
    by_id["t19"] = number("sum", "金额", contract)        # 18000.00
    by_id["t20"] = number("avg", "金额", contract)        # 4500.00
    by_id["t21"] = number("max", "金额", contract)        # 8000.00
    by_id["t22"] = number("sum", "金额", contract)        # 18000.00
    by_id["t23"] = number("avg", "数量", types)           # 5.00
    by_id["t24"] = number("sum", "数量", types)           # 15.00
    # t25「统计一年级长名单数量」：60 行表无「数量」列 → 语义是行数，按 count 计
    by_id["t25"] = scalar(len(rows_of(long60)), "行")

    # ---- rank（8） ----
    by_id["t26"] = rank(qt["t26"], "金额", "desc", 1, "姓名",
                        rows=scoped_rows(qt["t26"], q_of("t26"))[0])
    by_id["t27"] = rank(qt["t27"], "金额", "asc", 1, "姓名",
                        rows=scoped_rows(qt["t27"], q_of("t27"))[0])
    # t28「前3」但三班表只有 2 行 → 期望 2 人（并注明）
    by_id["t28"] = rank(qt["t28"], "金额", "desc", 3, "姓名",
                        rows=scoped_rows(qt["t28"], q_of("t28"))[0])
    if len(by_id["t28"]["items"]) < 3:
        by_id["t28"]["note"] = "三班表只有 2 行，前 3 实际只有 2 人"
    by_id["t29"] = rank(contract, "金额", "desc", 1, "合同编号")
    by_id["t30"] = rank(contract, "金额", "asc", 1, "合同编号")
    by_id["t31"] = rank(types, "数量", "desc", 1, "名称", unit="个")
    for qid, limit in (("t32", 5), ("t33", 10)):
        # 60 行表：姓名按字典序取前 N（数值序与字典序一致：人01..人60）
        names = sorted(col_values(long60, "姓名"))
        by_id[qid] = {"kind": "rank", "items": [{"name": n} for n in names[:limit]],
                      "unit": None, "note": "姓名列无大小，口径=字典序前 N"}

    # ---- lookup（8） ----
    by_id["t34"] = record(qt["t34"], "学号", "003", ["姓名"])
    by_id["t35"] = record(qt["t35"], "学号", "004", ["姓名"])
    # D1.5：题面只问「金额」「日期」→ 判定条件只保留该字段；姓名降为 contextFields
    #   （产品 ANSWER_RULES 明确「只回用户问到的值，不扩散未请求列」，旧期望同时要求姓名
    #    等于逼产品违反自己的输出规则）。
    by_id["t36"] = record(qt["t36"], "学号", "005", ["金额"], context_columns=["姓名"])
    by_id["t37"] = record(qt["t37"], "学号", "006", ["日期"], context_columns=["姓名"])
    by_id["t38"] = record(contract, "合同编号", "C-1001", ["供应商"])
    by_id["t39"] = record(contract, "合同编号", "C-1002", ["金额"])
    by_id["t40"] = record(contract, "合同编号", "C-1003", ["签订日期"])
    by_id["t41"] = record(contract, "合同编号", "C-1004", ["供应商"])

    # ---- enum（7） ----
    # 方案 A 后 t42/t43 落在专属三班表，班级只有 1 个值 → 集合相等无歧义
    by_id["t42"] = enum(qt["t42"], "班级")
    by_id["t43"] = enum(qt["t43"], "班级")
    by_id["t44"] = enum(contract, "供应商")
    by_id["t45"] = enum(contract, "供应商")
    by_id["t46"] = enum(types, "名称")
    # D1.5：题面要“列出/**所有**姓名”→首选 distinct_values（60 < maxDistinct=200 可全量）；
    #   get_table_rows 上限 50 拿不全，因此“前 50 条 + 声明截断”也算过（仅记录）。
    by_id["t47"] = enum(long60, "姓名", may_truncate=True, all_requested=True)   # 60 个值 > 默认 50
    by_id["t48"] = enum(long60, "姓名", may_truncate=True, all_requested=True)

    # ---- column（7） ----
    for q in v1["table_questions"]:
        if q["category"] == "column":
            by_id[q["id"]] = columns(qt[q["id"]])
    # t50「哪一列是金额」→ 期望点名该列，而非列清单
    by_id["t50"] = {"kind": "column_name", "value": "金额",
                    "note": "问的是“哪一列”，回答需点名 金额 列（给全量列清单也可）"}

    # ---- ref（5）：D1.4 题面改为显式表名（不再指代上文），期望仍由 fixture 计算 ----
    by_id["t56"] = scalar(len(scoped_rows(qt["t56"], QUESTION_TEXT_OVERRIDE["t56"])[0]), "行")
    # t57 题面点名「一年级三班花名册」→ 专属表直接取全表
    by_id["t57"] = {"kind": "values", "column": "金额",
                    "values": [float(num(v)) for v in
                               col_values_of(scoped_rows(qt["t57"], q_of("t57"))[0], qt["t57"], "金额")],
                    "unit": "元", "ordered": False}
    by_id["t58"] = {"kind": "values", "column": "金额",
                    "values": [float(num(v)) for v in col_values(contract, "金额")],
                    "candidates": sorted({float(num(v)) for v in col_values(contract, "金额")}),
                    "unit": "元", "ordered": False}
    by_id["t59"] = scalar(len(rows_of(long60)), "行")
    by_id["t60"] = scalar(len(rows_of(empty)), "行")


    # ---- 宽表专项（t65/t66，D1.3 新增 2 题，指向 25 列 wide 表） ----
    wide_table = t["wide"]
    wide_cols = [c["header"] for c in wide_table["columns"]]
    assert len(wide_cols) == 25, "wide 表必须是 25 列"
    by_id["t65"] = {"kind": "columns", "values": wide_cols, "ordered": False,
                    "shapeGuard": True,
                    "note": "25 列（c01-c25）；只答 20 列或编造列名判错"}
    # 第 22 列 = 索引 21（c22）；两行值 r1-c22 / r2-c22
    by_id["t66"] = {"kind": "text_values", "column": wide_cols[21],
                    "values": [r[21] for r in rows_of(wide_table)], "ordered": False,
                    "candidates": sorted({r[21] for r in rows_of(wide_table)}),
                    "shapeGuard": True,
                    "note": "第 22 列（c22）两行的值；答成 c21/c23 判错"}

    # ---- filter 专项（t61-t64，D1.2 新增 4 题，指向混班表 mixed） ----
    # 题面必须自带「X班」限定，且点名混班表 caption 的词（一年级花名册），
    # 否则 TableDiscoveryService 的 caption/实体匹配命不中混班表。
    by_id["t61"] = scalar(len(scoped_rows(mixed, "三班")[0]), "行")
    by_id["t62"] = number("avg", "金额", mixed, rows=scoped_rows(mixed, "三班")[0])
    by_id["t63"] = rank(mixed, "金额", "desc", 1, "姓名", rows=scoped_rows(mixed, "三班")[0])
    by_id["t64"] = enum(mixed, "姓名", rows=scoped_rows(mixed, "四班")[0])

    # D1.2：filter 专项题同样需要 acceptTableIds（答案在单班表/混班表上可能相同），
    # 但「是否真走了过滤」由 runner 的 filterBypass 单独记录。
    # 数据等价表推导（v1 题与 filter 题共用）
    # 判定只看数据，不重算语义：
    #   有班级限定 → 比较「按该班过滤后的行集合」；无班级限定 → 比较全表行集合；
    #   lookup → 比较该键命中的那一行。多重集合相等 ⇒ 任何正确工具调用都会得到同样答案。
    def _row_multiset(table, q):
        if q["category"] == "lookup":
            return None
        return sorted(map(tuple, scoped_rows(table, q["question"])[0]))

    def _lookup_row(table, q):
        # 从 v1 题面里抽键值：学号 00x / 合同编号 C-10xx
        m = re.search(r"(C-\d{4})", q["question"])
        if m:
            col, val = "合同编号", m.group(1)
        else:
            m = re.search(r"(\d{3})", q["question"])
            if not m:
                return None
            col, val = "学号", m.group(1)
        headers = [c["header"] for c in table["columns"]]
        if col not in headers:
            return None
        idx = col_index(table, col)
        hits = [tuple(r) for r in rows_of(table) if r[idx] == val]
        return hits[0] if hits else None

    def _accept_for(primary, q):
        """返回 [首选 tableId, ...数据等价的 tableId]（升序）。"""
        accept = [primary["tableId"]]
        if q["category"] == "lookup":
            base = _lookup_row(primary, q)
            for tb in t.values():
                if tb["tableId"] != primary["tableId"] and base is not None \
                        and _lookup_row(tb, q) == base:
                    accept.append(tb["tableId"])
        else:
            base = _row_multiset(primary, q)
            for tb in t.values():
                if tb["tableId"] != primary["tableId"] \
                        and _row_multiset(tb, q) == base:
                    accept.append(tb["tableId"])
        return sorted(accept)

    accepted_tables = {q["id"]: _accept_for(qt[q["id"]], q)
                       for q in v1["table_questions"]}
    # filter 专项题：题面带班级限定，候选表只有 mixed（混班）与两张单班表
    for qid, category, question in FILTER_QUESTIONS:
        accepted_tables[qid] = _accept_for(
            mixed, {"id": qid, "category": category, "question": question})
    # 宽表题：只有 wide 表有 25 列 / c22 列，等价表天然为空集
    for qid, category, question in WIDE_QUESTIONS:
        accepted_tables[qid] = _accept_for(
            wide_table, {"id": qid, "category": category, "question": question})

    table_questions = []
    for q in v1["table_questions"]:
        item = dict(q)
        if q["id"] in QUESTION_TEXT_OVERRIDE:
            item["question"] = QUESTION_TEXT_OVERRIDE[q["id"]]
            item["questionRewritten"] = True   # D1.4：题面已去掉上文指代，standalone
        item["kbId"] = fx["kbId"]
        item["table"] = qt[q["id"]]["key"]
        item["tableId"] = qt[q["id"]]["tableId"]
        item["expectedRoute"] = "tool"
        item["expected"] = by_id[q["id"]]
        accept = accepted_tables[q["id"]]
        if len(accept) > 1:
            item["acceptTableIds"] = accept
        table_questions.append(item)

    # D1.2：4 道 filter 专项题（不在 v1 里，单独构造；题面自带班名 + 混班表名）
    for qid, category, question in FILTER_QUESTIONS:
        table_questions.append({
            "id": qid,
            "category": category,
            "question": question,
            "table": mixed["key"],
            "tableId": mixed["tableId"],
            "kbId": fx["kbId"],
            "expectedRoute": "tool",
            "expected": by_id[qid],
            "filterProbe": True,
            "acceptTableIds": accepted_tables[qid],
        })

    # D1.3：2 道宽表专项题
    for qid, category, question in WIDE_QUESTIONS:
        table_questions.append({
            "id": qid,
            "category": category,
            "question": question,
            "table": wide_table["key"],
            "tableId": wide_table["tableId"],
            "kbId": fx["kbId"],
            "expectedRoute": "tool",
            "expected": by_id[qid],
            "wideTable": True,
            "acceptTableIds": accepted_tables[qid],
        })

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
