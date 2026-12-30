"""D1.1 共享判定库（runner 与离线重判共用，避免两套口径）。

严格口径（组长 D1.1 决议）：
- 数值题：容差命中即可，但答案里出现的**额外关键数值**要记录到 extras（不判 FAIL）。
- enum：小集合必须**集合相等**（多一个即 FAIL）；只有声明 `mayTruncateAt` 的题允许子集，
  且答案里不得出现期望外的候选值（幻觉值一律 FAIL）。
- rank：成员集合相等 + 每个成员数值要命中（多/少/错值都 FAIL）。
- record/lookup：关键字段全对，且答案里不得出现**同一列的其他实体值**（如学号003答"李四"）。
- columns：集合相等（列清单）。
"""
import re
from decimal import Decimal, InvalidOperation

CN_DIGITS = {"零": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6,
             "七": 7, "八": 8, "九": 9}
CN_UNITS = {"十": 10, "百": 100, "千": 1000}
REFUSAL_MARK = "未找到相关内容"


def cn_to_int(text):
    """纯中文数字（十、二十三、一百零五…）→ int；非纯中文返回 None。"""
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
    token = str(token).strip().replace(",", "").replace("，", "")
    token = re.sub(r"[¥￥$元人民币个行条份人位]", "", token).strip()
    direct = cn_to_int(token)
    if direct is not None:
        return Decimal(direct)
    try:
        return Decimal(token)
    except InvalidOperation:
        return None


def numbers_in(text):
    out = []
    for raw in re.findall(r"[-+]?\d[\d,]*\.?\d*", text or ""):
        v = to_number(raw)
        if v is not None:
            out.append(v)
    if not out:
        for raw in re.findall(r"[零一二两三四五六七八九十百千]+", text or ""):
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


def _mentioned(answer, candidate):
    """候选值是否在答案里出现（归一化后子串匹配）。"""
    return norm_text(candidate) in norm_text(answer)


SPLIT_RE = re.compile(r"[、,，;；/]|和|与|及")
STRIP_RE = re.compile(r"[\[\]（）()【】\"'“”‘’\s。.]|\d+")


def _common_suffixes(candidates, min_len=2):
    """从候选值推断实体后缀（如 公司/班/型/号），用于识别答案里凭空多出的实体。

    只对“全部候选共享同一后缀”的列生效；共享后缀可含数字（人01…人60）。"""
    if len(candidates) < 2:
        return []
    cands = [str(c) for c in candidates]
    for size in range(4, min_len - 1, -1):
        tails = {c[-size:] for c in cands if len(c) >= size}
        if len(tails) == 1:
            return [tails.pop()]
    # 姓名类：去掉尾部数字后共享前缀不减，按“前缀+数字”处理
    prefix = None
    for c in cands:
        m = re.match(r"^(.*?)(\d+)$", c)
        if not m:
            return []
        if prefix is None:
            prefix = m.group(1)
        elif prefix != m.group(1):
            return []
    return ["<num>"]


def _segments(answer):
    out = []
    for seg in SPLIT_RE.split(re.sub(r"\s+", " ", answer or "")):
        seg = STRIP_RE.sub("", seg)
        if seg:
            out.append(seg)
    return out


# 短值（≤3 字符，如 A/B/C、编号类）做 token 级白名单校验；长中文实体走后缀/子串规则
SHORT_VALUE_MAXLEN = 3
STRUCT_WORDS = ("共", "有", "个", "条", "项", "行", "人", "值", "列", "表", "其中",
                "分别", "包括", "如下", "合计", "总计", "以及", "和", "与", "等")


RANGE_RE = re.compile(r"([A-Za-z]{1,4}\d{1,3})\s*(?:至|到|-|~|—)\s*([A-Za-z]{1,4}\d{1,3})")


def _expand_ranges(answer, allowed):
    """把「c01 至 c25」这类区间写法展开成端点，供集合相等判定。

    只在**两端都在 allowed 里**且两端同前缀时才展开（避免把 3-5 之类普通区间当列名）。
    返回 (new_answer, expanded_tokens)。
    """
    allowed = {norm_text(v) for v in allowed}
    expanded = []

    def repl(m):
        lo, hi = norm_text(m.group(1)), norm_text(m.group(2))
        if lo not in allowed or hi not in allowed:
            return m.group(0)
        p_lo = re.sub(r"\d+$", "", lo)
        p_hi = re.sub(r"\d+$", "", hi)
        if p_lo != p_hi:
            return m.group(0)
        a = int(re.sub(r"^\D+", "", lo))
        b = int(re.sub(r"^\D+", "", hi))
        if a > b:
            a, b = b, a
        width = len(re.sub(r"^\D+", "", lo))
        whole = "%s%0*d" % (p_lo, width, a) in allowed and "%s%0*d" % (p_lo, width, b) in allowed
        if not whole:
            return m.group(0)
        names = ["%s%0*d" % (p_lo, width, i) for i in range(a, b + 1)]
        if any(n not in allowed for n in names):
            return m.group(0)
        expanded.extend(names)
        return "、".join(names)

    return RANGE_RE.sub(repl, answer or ""), expanded


def _short_token_guard(answer, allowed):
    """期望值全是短 token 时，答案里出现白名单外的短 token 视为幻觉。

    只对 `all(len(v) <= SHORT_VALUE_MAXLEN)` 的列生效，避免长中文实体误伤。"""
    allowed = [str(v) for v in allowed]
    if not allowed or any(len(v) > SHORT_VALUE_MAXLEN for v in allowed):
        return []
    ok_tokens = {norm_text(v) for v in allowed}
    bad = []
    tokens = re.split(r"[\s、,，;；/]+", (answer or "").strip())
    for token in tokens:
        seg_n = norm_text(STRIP_RE.sub("", token))
        if not seg_n or seg_n.isdigit():
            continue
        if seg_n in ok_tokens:
            continue
        # D3-fix：token 内含白名单值（如「家：丙公司」「赵六（学号006）」）只是表述形态，
        # 不算幻觉；否则「共 3 家：丙公司、乙公司、甲公司」「王五（学号005）」会被误判多值。
        if any(v and v in seg_n for v in ok_tokens):
            continue
        if any(w in seg_n for w in STRUCT_WORDS):
            continue
        bad.append(token)
    return bad


def _unknown_entities(answer, candidates):
    """答案里出现、但不属于候选集的实体名（幻觉）。"""
    suffixes = _common_suffixes(candidates)
    if not suffixes:
        return []
    cands = [norm_text(str(c)) for c in candidates]
    seen = []
    # 关键：先按原始分隔符切开再用单值判定。
    # 若 3 个候选共享后缀「公司」，而答案整体归一化成「甲公司乙公司丙公司」，
    # 整段做 endswith 会误判为"未知实体"——必须逐值检查。
    for seg in _segments(answer):
        for token in re.split(r"[、,，;；/]|和|与|及", seg) or [seg]:
            t = norm_text(STRIP_RE.sub("", token))
            if not t or t.isdigit():
                continue
            if any(t in c or c in t for c in cands):
                continue
            if any(t.endswith(norm_text(s)) for s in suffixes if s != "<num>"):
                seen.append(token)
            elif "<num>" in suffixes and re.search(r"\d+$", t) and "人" in t:
                seen.append(token)
    return seen


def judge_ex(expected, answer, tol=0.01):
    """返回 (ok, reason, extras)。extras = 答案里出现的期望外关键值（用于记录）。

    D1.5：expected.contextFields 只做旁证校验（不许串值），expected.preferredTool
    由 runner 记录到行里供「工具选择」诊断，不改变判定。
    """
    kind = expected.get("kind")
    ans = answer or ""
    extras = []
    if kind == "refusal" or expected.get("expectedRefusal"):
        ok = REFUSAL_MARK in ans
        return ok, ("命中拒答话术" if ok else "未拒答（期望拒答）"), extras
    if kind == "route_only":
        return True, "只验路由", extras
    if kind in ("scalar", "number"):
        want = expected.get("value")
        if want is None:
            ok = REFUSAL_MARK in ans
            return ok, ("空值应拒答" if ok else "无数据却作答"), extras
        nums = numbers_in(ans)
        hit = any(close_enough(n, want, tol) for n in nums)
        extra_nums = [str(n) for n in nums if not close_enough(n, want, tol)]
        if extra_nums:
            extras = extra_nums[:6]
        if not hit:
            return False, "答案数值 %s 不含 %s" % ([str(n) for n in nums][:6], want), extras
        reason = "数值 %s 命中" % want
        if extra_nums:
            reason += "；额外数值 %s（仅记录）" % extra_nums[:4]
        return True, reason, extras
    if kind == "rank":
        items = expected.get("items") or []
        names = [i["name"] for i in items if i.get("name")]
        want_vals = [i["value"] for i in items if "value" in i]
        # 1) 成员集合必须相等：期望名字全在，且答案里不得出现候选集内的其他名字
        missing = [n for n in names if not _mentioned(ans, n)]
        allowed = set(names)
        cands = list(expected.get("candidates") or names)
        extra_names = [c for c in cands if c not in allowed and _mentioned(ans, c)]
        if not extra_names:
            extra_names = _unknown_entities(ans, cands)
        if missing:
            return False, "缺成员 %s" % missing, extras
        if extra_names:
            return False, "多出成员 %s（成员集合应相等）" % extra_names, extras
        # 2) 每个期望数值都要命中
        nums = numbers_in(ans)
        bad_vals = [v for v in want_vals if not any(close_enough(n, v, tol) for n in nums)]
        if bad_vals:
            return False, "期望数值 %s 未命中（答案 %s）" % (bad_vals, [str(n) for n in nums]), extras
        return True, "成员 %s + 数值全部命中" % names, extras
    if kind == "record":
        fields = expected.get("fields") or {}
        # D1.5：contextFields 是「同一行的旁证字段」，只做记录，不作为通过条件
        #   —— 产品口径「只回问到的值」，题面没问姓名就不要求答案里出现姓名。
        #   这里只用它做「串值」负向校验：答案里出现旁证字段的**其他同列值** → 张冠李戴。
        context_fields = expected.get("contextFields") or {}
        missing = []
        for name, want in fields.items():
            if isinstance(want, (int, float)):
                nums = numbers_in(ans)
                if not any(close_enough(n, want, tol) for n in nums):
                    missing.append("%s=%s" % (name, want))
            elif not _mentioned(ans, str(want)):
                missing.append("%s=%s" % (name, want))
        if missing:
            return False, "缺 %s" % missing, extras
        # 同一列的“其他实体值”出现在答案里 → 串行/幻觉，判 FAIL
        other = [v for v in (expected.get("excludeValues") or [])
                 if v not in fields.values() and _mentioned(ans, v)]
        if other:
            return False, "答案出现同列其他值 %s" % other, extras
        # D1.5：contextFields 只做「不许张冠李戴」的负向校验，**不作为通过条件**；
        #   产品口径是「只回问到的值」，题面没问姓名就不该因缺姓名判 FAIL。
        for name in context_fields:
            ctx_other = [v for v in (expected.get("contextExcludeValues") or {}).get(name, [])
                         if _mentioned(ans, str(v))]
            if ctx_other:
                return False, ("旁证字段 %s 出现同列其他值 %s（张冠李戴）"
                               % (name, ctx_other)), extras
        return True, "关键字段命中", extras
    if kind == "enum":
        want = list(expected.get("values") or [])
        # D1.5：mayTruncateAt 现语义 = 允许「恰好前 at 条」或「全量」，二选一都可
        #  （前置是 products 必须支持 distinct_values maxDistinct=200 > 60，所以「全量」是本轮期望）
        at = expected.get("mayTruncateAt")
        candidates = list(expected.get("candidates") or want)
        if at:
            # 允许只给前 at 条，但必须声明截断；且不得出现期望外候选值
            subset = want[:at]
            missing = [v for v in subset if not _mentioned(ans, v)]
            if missing:
                return False, "前 %d 条缺失 %s" % (at, missing), extras
            allow = set(want)
            extra = [c for c in candidates if c not in allow and _mentioned(ans, c)]
            if not extra:
                extra = _unknown_entities(ans, candidates)
            if not extra:
                extra = _short_token_guard(ans, allow)
            if extra:
                return False, "出现期望外值 %s（截断题也不许幻觉）" % extra, extras
            full = [v for v in want if not _mentioned(ans, v)]
            if not full:
                return True, "全量 %d 项命中（未截断）" % len(want), extras
            truncated_hint = any(k in ans for k in ("截断", "上限", "仅列出", "前 50", "只列"))
            reason = "前 %d 条命中（允许截断）" % at
            if not truncated_hint:
                reason += "；未声明截断（仅记录）"
            return True, reason, extras
        missing = [v for v in want if not _mentioned(ans, v)]
        if missing:
            return False, "枚举缺项 %s" % missing, extras
        if expected.get("strict") is False:
            return True, "枚举 %d 项命中（本题不做集合相等：题面/口径有歧义）" % len(want), extras
        extra = [c for c in candidates if c not in set(want) and _mentioned(ans, c)]
        if not extra:
            extra = _unknown_entities(ans, candidates)
        if not extra:
            extra = _short_token_guard(ans, want)
        if extra:
            return False, "枚举多出 %s（应集合相等）" % extra, extras
        return True, "枚举 %d 项集合相等" % len(want), extras
    if kind == "columns":
        want = list(expected.get("values") or [])
        if expected.get("shapeGuard"):
            # 区间写法（「c01 至 c25」）是合法答案形态：先把区间展开再判集合相等
            ans, _ = _expand_ranges(ans, want)
        missing = [v for v in want if not _mentioned(ans, v)]
        if missing:
            return False, "列缺项 %s" % missing, extras
        if expected.get("shapeGuard"):
            # D1.3 宽表：列清单必须**集合相等**。只答前 20 列（候选块截断）或缺列都判错；
            # 编造列名（c26 及以后）也判错。用占位符形态匹配，避免中文说明里的数字误伤。
            allowed = {norm_text(v) for v in want}
            bogus = []
            for token in re.findall(r"[A-Za-z]{1,4}\d{1,3}", ans):
                if norm_text(token) not in allowed:
                    bogus.append(token)
            if bogus:
                return False, "列多出 %s（宽表列集合应相等）" % bogus, extras
        # 列清单：非宽表题若有候选全集，允许多说（部分答案会附带说明），但记录
        return True, "列 %d 项命中" % len(want), extras
    if kind == "text_values":
        vals = [str(v) for v in (expected.get("values") or [])]
        missing = [v for v in vals if not _mentioned(ans, v)]
        if missing:
            return False, "值缺 %s" % missing, extras
        if expected.get("shapeGuard"):
            allowed = {norm_text(v) for v in vals}
            bogus = [t for t in re.findall(r"[A-Za-z]{1,4}\d{0,3}-[A-Za-z]{1,4}\d{0,3}", ans)
                     if norm_text(t) not in allowed]
            if bogus:
                return False, "值多出 %s（宽表列值应相等）" % bogus, extras
        return True, "文本值 %d 项命中" % len(vals), extras
    if kind == "column_name":
        ok = _mentioned(ans, expected["value"])
        return ok, ("点名 %s" % expected["value"] if ok else "未点名 %s" % expected["value"]), extras
    if kind == "values":
        vals = list(expected.get("values") or [])
        nums = numbers_in(ans)
        missing = [v for v in vals if not any(close_enough(n, v, tol) for n in nums)]
        if missing:
            return False, "值集合缺 %s" % missing, extras
        catalogs = expected.get("candidates")
        if catalogs:
            extra = [str(v) for v in catalogs
                     if v not in vals and any(close_enough(n, v, tol) for n in nums)]
            if extra:
                return False, "值集合多出 %s" % extra, extras
        return True, "值集合命中（%d 项）" % len(vals), extras
    return False, "未知 expected.kind=%s" % kind, extras


def judge(expected, answer, tol=0.01):
    ok, reason, _ = judge_ex(expected, answer, tol)
    return ok, reason


