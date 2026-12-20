# -*- coding: utf-8 -*-
"""S42 runtime acceptance: recall-test (retrieval passed set) + chat (generation refusal).

Usage:
  python s42_runtime_eval.py --arm hybrid --out target/s42-arm-hybrid.json
  python s42_runtime_eval.py --arm ffix   --out target/s42-arm-ffix.json
"""
import argparse
import json
import time
import urllib.request

BASE = "http://localhost:8091"


def post(path, payload, token=None, timeout=120):
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {"Content-Type": "application/json; charset=utf-8"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(BASE + path, data=data, method="POST", headers=headers)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--arm", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--limit", type=int, default=0)
    args = ap.parse_args()

    token = post("/api/auth/login", {"username": "admin", "password": "admin123"})["data"]["token"]
    golden = json.load(open("docs/eval/golden-set-v2.json", encoding="utf-8"))
    questions = golden["questions"]
    if args.limit:
        questions = questions[: args.limit]

    rows = []
    t0 = time.time()
    for i, q in enumerate(questions, 1):
        qid = q["id"]
        rec = {"id": qid, "difficulty": q.get("difficulty")}
        # 1) retrieval
        try:
            rt = post(f"/api/knowledge-bases/{q['kb_id']}/recall-test",
                      {"question": q["question"]}, token, timeout=120)["data"]
            hits = rt.get("hits") or []
            rec["hits"] = len(hits)
            rec["hit1"] = hits[0].get("score") if hits else None
            rec["bm25"] = [h.get("bm25Score") for h in hits[:5]]
            spans = [s for s in (q.get("expected_spans") or []) if s]
            contents = [(h.get("content") or "") for h in hits[:5]]
            if not spans:
                rec["passed"] = None
            elif str(q.get("match_mode") or "any").lower() == "all":
                rec["passed"] = all(any(s in c for c in contents) for s in spans)
            else:
                rec["passed"] = any(any(s in c for c in contents) for s in spans)
            rec["hit_preview"] = [
                {"chunkId": h.get("chunkId"), "seq": h.get("chunkSeq"), "score": h.get("score"),
                 "bm25": h.get("bm25Score"), "source": h.get("source"),
                 "content": (h.get("content") or "")[:120]}
                for h in hits[:5]
            ]
        except Exception as e:
            rec["recall_error"] = f"{type(e).__name__}: {e}"
        # 2) generation (chat)
        try:
            t = time.time()
            ans = post(f"/api/knowledge-bases/{q['kb_id']}/chat",
                       {"question": q["question"]}, token, timeout=180)["data"]
            rec["chat_ms"] = round((time.time() - t) * 1000)
            rec["refusal"] = bool(ans.get("refusal"))
            rec["answer"] = (ans.get("answer") or "")[:300]
            rec["citations"] = len(ans.get("citations") or [])
        except Exception as e:
            rec["chat_error"] = f"{type(e).__name__}: {e}"
        rows.append(rec)
        if i % 10 == 0:
            print(f"[{args.arm}] {i}/{len(questions)} elapsed={time.time()-t0:.0f}s", flush=True)

    summary = {"arm": args.arm, "count": len(rows), "elapsed_s": round(time.time() - t0)}
    noans = [r for r in rows if r["difficulty"] == "no_answer"]
    answers = [r for r in rows if r["difficulty"] != "no_answer"]
    summary["no_answer"] = len(noans)
    summary["refused"] = sum(1 for r in noans if r.get("refusal") is True)
    summary["refused_ids"] = [r["id"] for r in noans if r.get("refusal") is True]
    summary["not_refused_ids"] = [r["id"] for r in noans if r.get("refusal") is not True]
    summary["answer_count"] = len(answers)
    summary["retrieval_passed"] = sum(1 for r in answers if r.get("passed"))
    summary["wrong_refusal_ids"] = [r["id"] for r in answers if r.get("refusal") is True]
    summary["table_passed"] = [r["id"] for r in answers if r["difficulty"] == "table" and r.get("passed")]
    summary["table_failed"] = [r["id"] for r in answers if r["difficulty"] == "table" and not r.get("passed")]
    chat_ms = [r["chat_ms"] for r in rows if r.get("chat_ms")]
    if chat_ms:
        chat_ms.sort()
        summary["chat_ms_p50"] = chat_ms[len(chat_ms) // 2]
        summary["chat_ms_p95"] = chat_ms[int(len(chat_ms) * 0.95) - 1]
    out = {"summary": summary, "rows": rows}
    json.dump(out, open(args.out, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()