"""离线自检 run_tool_e2e.judge —— 不连实例、不花模型钱。

覆盖每种 expected.kind 的正例/负例，以及中文数字、千分位、容差边界。
用法：python tools/eval/selftest_tool_judge.py
"""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import run_tool_e2e as R  # noqa: E402

CASES = [
    # (expected, answer, want_ok, 说明)
    ({"kind": "scalar", "value": 4}, "一年级三班共 4 人。", True, "阿拉伯数字"),
    ({"kind": "scalar", "value": 4}, "一年级三班共四人。", True, "中文数字"),
    ({"kind": "scalar", "value": 4}, "一年级三班共 4 条记录", True, "含单位"),
    ({"kind": "scalar", "value": 4}, "一年级三班共 5 人", False, "数值不符"),
    ({"kind": "scalar", "value": 4}, "知识库中未找到相关内容。", False, "答非所问"),

    ({"kind": "number", "value": 130.25, "unit": "元"}, "平均 130.25 元", True, "小数"),
    ({"kind": "number", "value": 130.25}, "¥130.25", True, "货币符号"),
    ({"kind": "number", "value": 18000.0}, "合计 18,000.00 元", True, "千分位归一"),
    # 容差闭区间：|a-b| <= 0.01 视为一致（130.24 与 130.25 差恰好 0.01 → 通过）
    ({"kind": "number", "value": 130.25}, "130.24", True, "容差边界闭区间"),
    ({"kind": "number", "value": 130.25}, "130.30", False, "超出容差"),

    ({"kind": "rank", "items": [{"name": "赵六", "value": 200.0}]}, "赵六（200 元）", True, "rank 单名"),
    ({"kind": "rank", "items": [{"name": "赵六", "value": 200.0}]}, "张三", False, "rank 错名"),
    ({"kind": "rank", "items": [{"name": "赵六"}, {"name": "张三"}, {"name": "王五"}]},
     "1 赵六 200；2 张三 120.5；3 王五 120.5", True, "rank 前 3 顺序"),
    ({"kind": "rank", "items": [{"name": "赵六"}, {"name": "张三"}]}, "赵六", False, "rank 缺员"),

    ({"kind": "record", "fields": {"姓名": "张三"}}, "学号 003 是张三。", True, "record 文本"),
    ({"kind": "record", "fields": {"姓名": "张三"}}, "学号 003 是李四。", False, "record 错值"),
    ({"kind": "record", "fields": {"姓名": "王五", "金额": 120.5}},
     "王五，金额 120.5 元", True, "record 数值字段"),
    ({"kind": "record", "fields": {"金额": 120.5}}, "120", False, "record 数值不符"),

    ({"kind": "enum", "values": ["一年级三班", "一年级四班"]},
     "一年级四班、一年级三班", True, "枚举顺序无关"),
    ({"kind": "enum", "values": ["一年级三班", "一年级四班"]},
     "一年级三班", False, "枚举缺项"),

    ({"kind": "columns", "values": ["班级", "姓名", "学号", "金额", "日期"]},
     "班级, 姓名, 学号, 金额, 日期", True, "列清单"),
    ({"kind": "columns", "values": ["班级", "姓名"]}, "班级", False, "列缺项"),

    ({"kind": "column_name", "value": "金额"}, "金额列用于统计", True, "点名列"),
    ({"kind": "column_name", "value": "金额"}, "班级列", False, "点名错列"),

    ({"kind": "values", "values": [120.5, 80.0]}, "120.5 和 80", True, "值集合"),
    ({"kind": "values", "values": [120.5, 80.0]}, "120.5", False, "值集合缺项"),

    ({"kind": "refusal", "expectedRefusal": True}, "知识库中未找到相关内容。", True, "拒答"),
    ({"kind": "refusal", "expectedRefusal": True}, "共 1 行", False, "应拒答却答了"),

    ({"kind": "enum", "values": list("ABCDE"[:5]), "mayTruncateAt": 3},
     "A B C", True, "允许按 limit 截断"),

    # ===== D1.1 严格口径新增 =====
    # enum：多一个即 FAIL（幻觉值）
    ({"kind": "enum", "values": ["甲公司", "乙公司", "丙公司"],
      "candidates": ["甲公司", "乙公司", "丙公司"]},
     "甲公司、乙公司、丙公司、丁公司", False, "enum 幻觉多值应 FAIL"),
    ({"kind": "enum", "values": ["甲公司", "乙公司", "丙公司"],
      "candidates": ["甲公司", "乙公司", "丙公司"]},
     "甲公司、乙公司、丙公司", True, "enum 集合相等"),
    # enum：候选里没有、但同后缀实体 → 靠后缀推断也算幻觉
    ({"kind": "enum", "values": ["甲公司", "乙公司", "丙公司"],
      "candidates": ["甲公司", "乙公司", "丙公司"]},
     "甲公司，乙公司，丙公司，以及戊公司", False, "未在候选内的同后缀实体也 FAIL"),
    # enum：mayTruncate 也不许幻觉
    ({"kind": "enum", "values": ["A", "B", "C", "D", "E"], "mayTruncateAt": 3,
      "candidates": ["A", "B", "C", "D", "E"]},
     "A B C Z", False, "截断题也不许期望外值"),
    # enum：题面有班级限定 → strict=False，只要求期望项在内
    ({"kind": "enum", "values": ["一年级三班"], "candidates": ["一年级三班", "一年级四班"],
      "strict": False},
     "一年级三班、一年级四班", True, "班级枚举口径歧义不做集合相等"),
    # rank：多出成员应 FAIL
    ({"kind": "rank", "items": [{"name": "张三", "value": 120.5}],
      "candidates": ["张三", "李四", "王五", "赵六"]},
     "张三 120.5 和 赵六 200", False, "rank 多出成员应 FAIL"),
    # rank：名字对但数值错 → FAIL
    ({"kind": "rank", "items": [{"name": "张三", "value": 120.5}],
      "candidates": ["张三", "李四"]},
     "张三 200", False, "rank 数值不符应 FAIL"),
    ({"kind": "rank", "items": [{"name": "张三", "value": 120.5}],
      "candidates": ["张三", "李四", "王五", "赵六"]},
     "最高的是张三，金额 120.5", True, "rank 成员+数值都对"),
    # record：字段对但同列别值也出现 → FAIL（串行/幻觉）
    ({"kind": "record", "fields": {"姓名": "张三"},
      "excludeValues": ["李四", "王五", "赵六"]},
     "学号 003 是李四", False, "record 答同列别值应 FAIL"),
    ({"kind": "record", "fields": {"姓名": "张三"},
      "excludeValues": ["李四", "王五", "赵六"]},
     "学号 003 是张三", True, "record 字段命中"),
    # 数值：多余数值只记录不 FAIL
    ({"kind": "number", "value": 100.25}, "平均金额为 100.25（表 5001）", True,
     "数值命中+额外数值仅记录"),
    # ===== D1.2 filter 专项题（t61-t64 同构）=====
    # t61 三班人数：混班表 4 行 → 过滤后 2 行；答全表 4 判错
    ({"kind": "scalar", "value": 2, "unit": "行"}, "一共 2 人", True, "filter 计数答对"),
    ({"kind": "scalar", "value": 2, "unit": "行"}, "共 4 行，即 4 人", False, "filter 计数答全表判错"),
    # t62 三班均值：全表 130.25 判错，过滤后 100.25 才对
    ({"kind": "number", "value": 100.25, "unit": "元"}, "平均 100.25 元", True, "filter 均值答对"),
    ({"kind": "number", "value": 100.25, "unit": "元"}, "平均 130.25 元", False, "filter 均值答全表判错"),
    # t63 三班最高：混班最高是赵六 200（四班），过滤后是张三 120.5
    ({"kind": "rank", "items": [{"name": "张三", "value": 120.5}],
      "candidates": ["张三", "李四", "王五", "赵六"]},
     "最高张三 120.5", True, "filter rank 答对"),
    ({"kind": "rank", "items": [{"name": "张三", "value": 120.5}],
      "candidates": ["张三", "李四", "王五", "赵六"]},
     "最高赵六 200", False, "filter rank 答全表判错"),
    # ===== D1.3 宽表专项题（t65/t66）=====
    ({"kind": "columns", "values": ["c%02d" % i for i in range(1, 26)], "shapeGuard": True},
     "列有：" + "、".join("c%02d" % i for i in range(1, 26)), True, "宽表 25 列全给"),
    ({"kind": "columns", "values": ["c%02d" % i for i in range(1, 26)], "shapeGuard": True},
     "列有：" + "、".join("c%02d" % i for i in range(1, 21)), False,
     "宽表只给 20 列（候选截断）应 FAIL"),
    ({"kind": "columns", "values": ["c%02d" % i for i in range(1, 26)], "shapeGuard": True},
     "列有：" + "、".join("c%02d" % i for i in range(1, 26)) + "、c26", False,
     "宽表编造 c26 应 FAIL"),
    ({"kind": "text_values", "values": ["r1-c22", "r2-c22"], "shapeGuard": True},
     "第 22 列的值是 r1-c22、r2-c22", True, "宽表第22列值对"),
    ({"kind": "text_values", "values": ["r1-c22", "r2-c22"], "shapeGuard": True},
     "第 22 列的值是 r1-c21、r2-c21", False, "宽表答成第21列应 FAIL"),
    ({"kind": "text_values", "values": ["r1-c22", "r2-c22"], "shapeGuard": True},
     "r2-c22、r1-c22", True, "宽表列值顺序无关"),
    # 宽表列清单的「区间写法」是合法答案（模型常写「c01 至 c25」）
    ({"kind": "columns", "values": ["c%02d" % i for i in range(1, 26)], "shapeGuard": True},
     "共有 25 列，列名依次为 c01 至 c25", True, "宽表列清单区间写法"),
    ({"kind": "columns", "values": ["c%02d" % i for i in range(1, 26)], "shapeGuard": True},
     "列名依次为 c01 至 c20", False, "区间写法只到 c20 应 FAIL"),

    # t64 四班名单：多出三班的人判错
    ({"kind": "enum", "values": ["王五", "赵六"],
      "candidates": ["张三", "李四", "王五", "赵六"]},
     "王五、赵六", True, "filter enum 答对"),
    ({"kind": "enum", "values": ["王五", "赵六"],
      "candidates": ["张三", "李四", "王五", "赵六"]},
     "张三、李四、王五、赵六", False, "filter enum 混入三班人判错"),

    # D1.4：题面去掉上文指代后，同一 expected 的判定形态不变（仍按数值/集合严格判）
    ({"kind": "scalar", "value": 2, "unit": "行"},
     "一年级三班花名册一共有 2 行。", True, "D1.4 t56 显式表名答对"),
    ({"kind": "scalar", "value": 2, "unit": "行"},
     "一年级三班花名册一共有 4 行。", False, "D1.4 t56 显式表名答错"),
    # 反证：清会话后模型无法把「这张表」解析成任何表，答错是题面缺陷不是能力问题
    ({"kind": "scalar", "value": 2, "unit": "行"},
     "不知道你指的这张表是哪一张。", False, "D1.4 旧指代题面清会话后答不上"),
    ({"kind": "scalar", "value": 0, "unit": "行"},
     "空白统计表一共 0 行。", True, "D1.4 t60 空白表 0 行"),
    ({"kind": "text_values", "column": "c22", "values": ["r1-c22", "r2-c22"],
      "candidates": ["r1-c22", "r2-c22"], "shapeGuard": True},
     "第22列（c22）的值为 r1-c22、r2-c22。", True, "D1.4 宽表取值形态不受题面改写影响"),

    # ===== D1.5 评测口径 =====
    # t36 式：题面只问金额 → 只答金额即 PASS（姓名在 contextFields，不作为通过条件）
    ({"kind": "record", "fields": {"金额": 120.5}, "excludeValues": [],
      "contextFields": {"姓名": "王五"}, "contextExcludeValues": {"姓名": ["赵六"]}},
     "学号 005 的金额是 120.5 元。", True, "D1.5 record 只问金额不要求姓名"),
    ({"kind": "record", "fields": {"金额": 120.5}, "excludeValues": [],
      "contextFields": {"姓名": "王五"}, "contextExcludeValues": {"姓名": ["赵六"]}},
     "王五，金额 120.5 元", True, "D1.5 record 多答正确姓名不罚"),
    ({"kind": "record", "fields": {"金额": 120.5}, "excludeValues": [],
      "contextFields": {"姓名": "王五"}, "contextExcludeValues": {"姓名": ["赵六"]}},
     "赵六，金额 120.5 元", False, "D1.5 record 旁证字段串值判 FAIL"),
    ({"kind": "record", "fields": {"金额": 120.5}, "excludeValues": [],
      "contextFields": {"姓名": "王五"}, "contextExcludeValues": {"姓名": ["赵六"]}},
     "学号 005 是王五。", False, "D1.5 record 缺题面请求字段判 FAIL"),
    # t47 式：60 项全量返回 → PASS
    ({"kind": "enum", "values": ['P-001', 'P-002', 'P-003', 'P-004', 'P-005', 'P-006', 'P-007', 'P-008', 'P-009', 'P-010', 'P-011', 'P-012', 'P-013', 'P-014', 'P-015', 'P-016', 'P-017', 'P-018', 'P-019', 'P-020', 'P-021', 'P-022', 'P-023', 'P-024', 'P-025', 'P-026', 'P-027', 'P-028', 'P-029', 'P-030', 'P-031', 'P-032', 'P-033', 'P-034', 'P-035', 'P-036', 'P-037', 'P-038', 'P-039', 'P-040', 'P-041', 'P-042', 'P-043', 'P-044', 'P-045', 'P-046', 'P-047', 'P-048', 'P-049', 'P-050', 'P-051', 'P-052', 'P-053', 'P-054', 'P-055', 'P-056', 'P-057', 'P-058', 'P-059', 'P-060'], "ordered": False, "candidates": ['P-001', 'P-002', 'P-003', 'P-004', 'P-005', 'P-006', 'P-007', 'P-008', 'P-009', 'P-010', 'P-011', 'P-012', 'P-013', 'P-014', 'P-015', 'P-016', 'P-017', 'P-018', 'P-019', 'P-020', 'P-021', 'P-022', 'P-023', 'P-024', 'P-025', 'P-026', 'P-027', 'P-028', 'P-029', 'P-030', 'P-031', 'P-032', 'P-033', 'P-034', 'P-035', 'P-036', 'P-037', 'P-038', 'P-039', 'P-040', 'P-041', 'P-042', 'P-043', 'P-044', 'P-045', 'P-046', 'P-047', 'P-048', 'P-049', 'P-050', 'P-051', 'P-052', 'P-053', 'P-054', 'P-055', 'P-056', 'P-057', 'P-058', 'P-059', 'P-060'],
      "mayTruncateAt": 50, "preferredTool": "distinct_values"},
     "一年级长名单共 60 人：" + 'P-001、P-002、P-003、P-004、P-005、P-006、P-007、P-008、P-009、P-010、P-011、P-012、P-013、P-014、P-015、P-016、P-017、P-018、P-019、P-020、P-021、P-022、P-023、P-024、P-025、P-026、P-027、P-028、P-029、P-030、P-031、P-032、P-033、P-034、P-035、P-036、P-037、P-038、P-039、P-040、P-041、P-042、P-043、P-044、P-045、P-046、P-047、P-048、P-049、P-050、P-051、P-052、P-053、P-054、P-055、P-056、P-057、P-058、P-059、P-060' + "。", True, "D1.5 enum 全量 60 项命中"),
    # 只给前 20 条（get_table_rows 默认 limit）→ FAIL
    ({"kind": "enum", "values": ['P-001', 'P-002', 'P-003', 'P-004', 'P-005', 'P-006', 'P-007', 'P-008', 'P-009', 'P-010', 'P-011', 'P-012', 'P-013', 'P-014', 'P-015', 'P-016', 'P-017', 'P-018', 'P-019', 'P-020', 'P-021', 'P-022', 'P-023', 'P-024', 'P-025', 'P-026', 'P-027', 'P-028', 'P-029', 'P-030', 'P-031', 'P-032', 'P-033', 'P-034', 'P-035', 'P-036', 'P-037', 'P-038', 'P-039', 'P-040', 'P-041', 'P-042', 'P-043', 'P-044', 'P-045', 'P-046', 'P-047', 'P-048', 'P-049', 'P-050', 'P-051', 'P-052', 'P-053', 'P-054', 'P-055', 'P-056', 'P-057', 'P-058', 'P-059', 'P-060'], "ordered": False, "candidates": ['P-001', 'P-002', 'P-003', 'P-004', 'P-005', 'P-006', 'P-007', 'P-008', 'P-009', 'P-010', 'P-011', 'P-012', 'P-013', 'P-014', 'P-015', 'P-016', 'P-017', 'P-018', 'P-019', 'P-020', 'P-021', 'P-022', 'P-023', 'P-024', 'P-025', 'P-026', 'P-027', 'P-028', 'P-029', 'P-030', 'P-031', 'P-032', 'P-033', 'P-034', 'P-035', 'P-036', 'P-037', 'P-038', 'P-039', 'P-040', 'P-041', 'P-042', 'P-043', 'P-044', 'P-045', 'P-046', 'P-047', 'P-048', 'P-049', 'P-050', 'P-051', 'P-052', 'P-053', 'P-054', 'P-055', 'P-056', 'P-057', 'P-058', 'P-059', 'P-060'],
      "mayTruncateAt": 50, "preferredTool": "distinct_values"},
     "前 20 人：" + 'P-001、P-002、P-003、P-004、P-005、P-006、P-007、P-008、P-009、P-010、P-011、P-012、P-013、P-014、P-015、P-016、P-017、P-018、P-019、P-020' + "。", False, "D1.5 enum 只给前 20 条判 FAIL"),
    # 前 50 条 + 截断声明 → PASS（降级可接受）
    ({"kind": "enum", "values": ['P-001', 'P-002', 'P-003', 'P-004', 'P-005', 'P-006', 'P-007', 'P-008', 'P-009', 'P-010', 'P-011', 'P-012', 'P-013', 'P-014', 'P-015', 'P-016', 'P-017', 'P-018', 'P-019', 'P-020', 'P-021', 'P-022', 'P-023', 'P-024', 'P-025', 'P-026', 'P-027', 'P-028', 'P-029', 'P-030', 'P-031', 'P-032', 'P-033', 'P-034', 'P-035', 'P-036', 'P-037', 'P-038', 'P-039', 'P-040', 'P-041', 'P-042', 'P-043', 'P-044', 'P-045', 'P-046', 'P-047', 'P-048', 'P-049', 'P-050', 'P-051', 'P-052', 'P-053', 'P-054', 'P-055', 'P-056', 'P-057', 'P-058', 'P-059', 'P-060'], "ordered": False, "candidates": ['P-001', 'P-002', 'P-003', 'P-004', 'P-005', 'P-006', 'P-007', 'P-008', 'P-009', 'P-010', 'P-011', 'P-012', 'P-013', 'P-014', 'P-015', 'P-016', 'P-017', 'P-018', 'P-019', 'P-020', 'P-021', 'P-022', 'P-023', 'P-024', 'P-025', 'P-026', 'P-027', 'P-028', 'P-029', 'P-030', 'P-031', 'P-032', 'P-033', 'P-034', 'P-035', 'P-036', 'P-037', 'P-038', 'P-039', 'P-040', 'P-041', 'P-042', 'P-043', 'P-044', 'P-045', 'P-046', 'P-047', 'P-048', 'P-049', 'P-050', 'P-051', 'P-052', 'P-053', 'P-054', 'P-055', 'P-056', 'P-057', 'P-058', 'P-059', 'P-060'],
      "mayTruncateAt": 50, "preferredTool": "distinct_values"},
     'P-001、P-002、P-003、P-004、P-005、P-006、P-007、P-008、P-009、P-010、P-011、P-012、P-013、P-014、P-015、P-016、P-017、P-018、P-019、P-020、P-021、P-022、P-023、P-024、P-025、P-026、P-027、P-028、P-029、P-030、P-031、P-032、P-033、P-034、P-035、P-036、P-037、P-038、P-039、P-040、P-041、P-042、P-043、P-044、P-045、P-046、P-047、P-048、P-049、P-050' + "（已达 distinct 上限 50，截断）", True, "D1.5 enum 前 50 条+声明截断"),
    # 空答案 → FAIL
    ({"kind": "enum", "values": ['P-001', 'P-002', 'P-003', 'P-004', 'P-005', 'P-006', 'P-007', 'P-008', 'P-009', 'P-010', 'P-011', 'P-012', 'P-013', 'P-014', 'P-015', 'P-016', 'P-017', 'P-018', 'P-019', 'P-020', 'P-021', 'P-022', 'P-023', 'P-024', 'P-025', 'P-026', 'P-027', 'P-028', 'P-029', 'P-030', 'P-031', 'P-032', 'P-033', 'P-034', 'P-035', 'P-036', 'P-037', 'P-038', 'P-039', 'P-040', 'P-041', 'P-042', 'P-043', 'P-044', 'P-045', 'P-046', 'P-047', 'P-048', 'P-049', 'P-050', 'P-051', 'P-052', 'P-053', 'P-054', 'P-055', 'P-056', 'P-057', 'P-058', 'P-059', 'P-060'], "ordered": False, "candidates": ['P-001', 'P-002', 'P-003', 'P-004', 'P-005', 'P-006', 'P-007', 'P-008', 'P-009', 'P-010', 'P-011', 'P-012', 'P-013', 'P-014', 'P-015', 'P-016', 'P-017', 'P-018', 'P-019', 'P-020', 'P-021', 'P-022', 'P-023', 'P-024', 'P-025', 'P-026', 'P-027', 'P-028', 'P-029', 'P-030', 'P-031', 'P-032', 'P-033', 'P-034', 'P-035', 'P-036', 'P-037', 'P-038', 'P-039', 'P-040', 'P-041', 'P-042', 'P-043', 'P-044', 'P-045', 'P-046', 'P-047', 'P-048', 'P-049', 'P-050', 'P-051', 'P-052', 'P-053', 'P-054', 'P-055', 'P-056', 'P-057', 'P-058', 'P-059', 'P-060'],
      "mayTruncateAt": 50, "preferredTool": "distinct_values"},
     "", False, "D1.5 enum 空答案判 FAIL"),

]


def main():
    ok = bad = 0
    for expected, answer, want, note in CASES:
        got, reason = R.judge(expected, answer, 0.01)
        if got == want:
            ok += 1
            print("PASS  %-28s %s" % (note, reason))
        else:
            bad += 1
            print("FAIL  %-28s want=%s got=%s  %s"
                  % (note, want, got, reason))

    # 中文数字 / 数字抽取单查
    checks = [
        ("二十三", 23), ("一百零五", 105), ("十", 10), ("两", 2), ("三千五百", 3500),
    ]
    for text, want in checks:
        got = R.cn_to_int(text)
        if got == want:
            ok += 1
            print("PASS  cn_to_int(%s)=%s" % (text, got))
        else:
            bad += 1
            print("FAIL  cn_to_int(%s) want=%s got=%s" % (text, want, got))
    print("RESULT: %s pass=%d fail=%d" % ("ALL PASS" if bad == 0 else "FAILURE", ok, bad))
    return 0 if bad == 0 else 1


if __name__ == "__main__":
    sys.exit(main())