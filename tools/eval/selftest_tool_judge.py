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