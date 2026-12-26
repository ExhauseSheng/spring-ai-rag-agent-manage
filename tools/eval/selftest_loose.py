#!/usr/bin/env python3
"""loose 口径自检：any/all、首命中、重复 span、radius=0 与严格口径逐位一致。

用法：python tools/eval/selftest_loose.py（退出码 0=通过，1=失败）
"""
from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import loose  # noqa: E402


def approx(a: float, b: float, tol: float = 1e-9) -> bool:
    return abs(a - b) <= tol


def check() -> list[str]:
    failures: list[str] = []

    # ① any：多 span 命中任一即 pass，rank 取首次命中
    res = loose.evaluate(["A", "B"], ["xxAxx", "hello"], "any")
    if not res["loose_passed"] or res["loose_first_hit_rank"] != 1:
        failures.append(f"any/首命中 不符：{res}")

    # ② all：必须全部 span 命中
    res = loose.evaluate(["A", "B"], ["xxAxx", "xxBxx"], "all")
    if not res["loose_passed"]:
        failures.append(f"all 全命中应为 pass：{res}")
    res = loose.evaluate(["A", "B"], ["xxAxx", "hello"], "all")
    if res["loose_passed"]:
        failures.append(f"all 缺 span 应为 fail：{res}")

    # ③ 重复 span：只算一次，nDCG 不得 >1
    ndcg_one = loose.ndcg(["xAx", "yAy"], ["A", "A"], "any")
    if not approx(ndcg_one, 1.0):
        failures.append(f"重复 span 的首命中 nDCG 应为 1.0：{ndcg_one}")
    ndcg_two = loose.ndcg(["xAx", "yBy"], ["A", "A"], "all")
    if ndcg_two > 1.0 + 1e-12:
        failures.append(f"nDCG 超 1：{ndcg_two}")

    # ④ 位置敏感：命中越靠后 nDCG 越小
    early = loose.ndcg(["xxA", "yyy"], ["A"], "any")
    late = loose.ndcg(["yyy", "xxA"], ["A"], "any")
    if not (early > late):
        failures.append(f"rank 位次应影响 nDCG：early={early} late={late}")

    # ⑤ radius=0 ⇒ 与严格口径（run_baseline.evaluate_answer/ndcg_at_5）逐位一致
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import run_baseline  # noqa: E402

    hits = [
        {"content": "第一段含 ANSWER1", "docId": "1", "chunkSeq": 1},
        {"content": "第二段无关", "docId": "1", "chunkSeq": 2},
        {"content": "第三段含 ANSWER2", "docId": "2", "chunkSeq": 7},
    ]
    question = {"difficulty": "direct", "expected_spans": [{"span": "ANSWER1"}, {"span": "ANSWER2"}],
                "match_mode": "all"}
    strict = run_baseline.evaluate_answer(question, hits)
    contents = loose.loose_contents(None, hits, 0)
    mine = loose.evaluate(["ANSWER1", "ANSWER2"], contents, "all")
    if strict["passed"] != mine["loose_passed"] or strict["first_hit_rank"] != mine["loose_first_hit_rank"]:
        failures.append(f"radius=0 与严格口径不一致：strict={strict} loose={mine}")
    if not approx(run_baseline.ndcg_at_5(hits, ["ANSWER1", "ANSWER2"], "all"),
                  loose.ndcg(contents, ["ANSWER1", "ANSWER2"], "all")):
        failures.append("radius=0 的 nDCG 与严格口径不一致")

    # ⑥ 邻居拼接只按 seq 升序（不跨文档；这里只校验顺序与拼接规则）
    class FakeCursor:
        def __init__(self) -> None:
            self.last = None

        def __enter__(self):
            return self

        def __exit__(self, *exc):
            return False

        def execute(self, sql, params):
            self.last = (sql, params)

        def fetchall(self):
            doc_id, low, high = 1, 2, 8
            assert self.last[1][1] == low and self.last[1][2] == high, self.last
            return [(3, "C"), (4, "D")]

    class FakeConn:
        def cursor(self):
            return FakeCursor()

    text = loose.neighbor_text(FakeConn(), {}, "1", 5, 3)
    if text != "C\nD":
        failures.append(f"邻居拼接应为按 seq 升序的 C\\nD：{text!r}")

    # ⑦ 库名黑名单（红线可执行化）：隔离库放行，线上/带教/证据库拒绝；空名拒绝
    for ok in ("b1a_1226", "b1diag_1226", "spring_ai_rag_agent_manage_test",
               "spring_ai_rag_agent_manage_e2e"):
        try:
            loose.assert_isolated_db(ok)
        except loose.LooseError as exc:
            failures.append(f"应放行 {ok}：{exc}")
    for bad in ("spring_ai_rag_agent_manage", "spring_ai_rag_agent_manage_ab_trainer",
                "b3rev_20251225", "spring_ai_rag_agent_manage_prod", "", None):
        try:
            loose.assert_isolated_db(bad)
            failures.append(f"应拒绝库名 {bad!r}，却放行了")
        except loose.LooseError:
            pass

    return failures


def main() -> None:
    failures = check()
    if failures:
        for item in failures:
            print(f"FAIL: {item}", file=sys.stderr)
        sys.exit(1)
    print("selftest_loose: OK（any/all/首命中/重复 span/位次/radius=0 等价/相邻拼接顺序/库名黑名单）")


if __name__ == "__main__":
    main()