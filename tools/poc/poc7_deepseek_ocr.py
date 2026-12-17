#!/usr/bin/env python
"""
POC-7: DeepSeek vision OCR on the same 5 synthetic scan samples as POC-3.

Run (DEEPSEEK_API_KEY must be in env; never printed or written):
  python tools/poc/poc7_deepseek_ocr.py

- Tests whether `deepseek-chat` (legacy alias) accepts image_url input; then runs
  `deepseek-flash` with prompt A (plain transcription) and prompt B (Markdown table)
  on all 5 pages.
- Reuses the same char-accuracy algorithm as POC-3 (difflib SequenceMatcher over
  whitespace-stripped text).
- Writes %TEMP%/p1poc/ocr_samples/deepseek_outputs.json (not in repo).
- Prices (deepseek-flash, per 1M tokens): input miss $0.15/$0.30, hit $0.003/$0.006,
  output $0.6/$1.2 (off-peak/peak; peak = UTC Mon-Fri 01:00-04:00 & 06:00-10:00).
"""
import base64
import difflib
import json
import os
import re
import time
import urllib.error
import urllib.request

SAMPLES = r"C:\Users\AslanLin\AppData\Local\Temp\p1poc\ocr_samples"
ENDPOINT = "https://api.deepseek.com/chat/completions"
KEY = os.environ.get("DEEPSEEK_API_KEY", "")
if not KEY:
    raise SystemExit("DEEPSEEK_API_KEY not set")
USD_CNY = 7.2

PROMPT_A = "只输出图中文字，不要解释，保持原有阅读顺序。"
PROMPT_B = ("请提取图片中的全部文字，按原有阅读顺序输出；"
            "如果包含表格，请用 Markdown 表格输出；不要添加任何解释或总结。")


def norm(s):
    return "".join(ch for ch in s if not ch.isspace())


def char_accuracy(pred, truth):
    a, b = norm(pred), norm(truth)
    return round(difflib.SequenceMatcher(None, a, b).ratio(), 4), len(a), len(b)


def price(usage):
    pt = usage.get("prompt_tokens", 0) or 0
    ct = usage.get("completion_tokens", 0) or 0
    hit = usage.get("prompt_cache_hit_tokens", 0) or 0
    miss = usage.get("prompt_cache_miss_tokens", max(pt - hit, 0)) or max(pt - hit, 0)
    off = hit / 1e6 * 0.003 + miss / 1e6 * 0.15 + ct / 1e6 * 0.6
    peak = hit / 1e6 * 0.006 + miss / 1e6 * 0.30 + ct / 1e6 * 1.2
    return {
        "prompt_tokens": pt,
        "completion_tokens": ct,
        "total_tokens": usage.get("total_tokens"),
        "cache_hit_tokens": hit,
        "cache_miss_tokens": miss,
        "cost_offpeak_usd": round(off, 6),
        "cost_peak_usd": round(peak, 6),
        "cost_offpeak_cny": round(off * USD_CNY, 5),
        "cost_peak_cny": round(peak * USD_CNY, 5),
    }


def call(model, img_path, prompt, max_tokens=2048):
    b64 = base64.b64encode(open(img_path, "rb").read()).decode()
    content = [
        {"type": "image_url", "image_url": {"url": "data:image/png;base64," + b64}},
        {"type": "text", "text": prompt},
    ]
    body = json.dumps({
        "model": model,
        "messages": [{"role": "user", "content": content}],
        "temperature": 0,
        "max_tokens": max_tokens,
        "stream": False,
    }).encode()
    req = urllib.request.Request(
        ENDPOINT, data=body,
        headers={"Authorization": "Bearer " + KEY, "Content-Type": "application/json"},
        method="POST",
    )
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=300) as r:
            data = json.loads(r.read())
        elapsed = time.perf_counter() - t0
        text = data.get("choices", [{}])[0].get("message", {}).get("content", "") or ""
        usage = data.get("usage", {}) or {}
        return {
            "ok": True,
            "seconds": round(elapsed, 2),
            "text": text,
            "usage": usage,
            "cost": price(usage),
            "response_model": data.get("model"),
        }
    except urllib.error.HTTPError as e:
        body_text = e.read(1000).decode("utf-8", "ignore")
        return {"ok": False, "http_status": e.code, "error": body_text}
    except Exception as e:
        return {"ok": False, "error": f"{type(e).__name__}: {str(e)[:300]}"}


def parse_markdown_table(text):
    lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
    rows = []
    for ln in lines:
        if "|" not in ln:
            continue
        cells = [c.strip() for c in ln.strip("|").split("|")]
        if all(re.fullmatch(r":?-{2,}:?", c.replace(" ", "")) for c in cells if c):
            continue
        rows.append(cells)
    if not rows:
        return None
    return rows


def compare_table(text, headers, expected_rows):
    parsed = parse_markdown_table(text)
    if not parsed:
        return {"markdown_table": False, "cells_correct": 0, "cells_total": len(headers) * (1 + len(expected_rows)), "exact": False}
    expected = [headers] + expected_rows
    # Normalize parsed to expected width; take first matching-width rows
    got = [r for r in parsed if len(r) == len(headers)]
    cells_total = sum(len(r) for r in expected)
    correct = 0
    for er, gr in zip(expected, got):
        for ec, gc in zip(er, gr):
            if ec.strip() == gc.strip():
                correct += 1
    return {
        "markdown_table": True,
        "rows_parsed": len(got),
        "cells_correct": correct,
        "cells_total": cells_total,
        "exact": got == expected,
    }


def main():
    gt = json.load(open(os.path.join(SAMPLES, "ground_truth.json"), encoding="utf-8"))
    paddle = json.load(open(os.path.join(SAMPLES, "paddle_outputs.json"), encoding="utf-8"))

    out = {"model_flash": "deepseek-flash", "prompt_a": PROMPT_A, "prompt_b": PROMPT_B, "pages": {}}

    # Alias check: does deepseek-chat accept image input?
    out["chat_alias_check"] = call("deepseek-chat", os.path.join(SAMPLES, "page1_cn.png"), PROMPT_A)

    for name, meta in gt.items():
        path = os.path.join(SAMPLES, name)
        page = {"type": meta["type"]}
        for tag, prompt in (("A", PROMPT_A), ("B", PROMPT_B)):
            res = call("deepseek-flash", path, prompt)
            if not res.get("ok"):
                page[tag] = res
                continue
            txt = res["text"]
            if meta["type"] == "text":
                acc, plen, glen = char_accuracy(txt, meta["text"])
                page[tag] = {
                    "ok": True, "seconds": res["seconds"], "char_accuracy": acc,
                    "pred_chars": plen, "gt_chars": glen, "usage": res["usage"],
                    "cost": res["cost"], "output": txt[:1500],
                }
            else:
                flat = " ".join(meta["headers"] + [c for row in meta["rows"] for c in row])
                acc, plen, glen = char_accuracy(txt, flat)
                tbl = compare_table(txt, meta["headers"], meta["rows"])
                page[tag] = {
                    "ok": True, "seconds": res["seconds"], "table_token_accuracy": acc,
                    "table": tbl, "usage": res["usage"], "cost": res["cost"],
                    "output": txt[:1500],
                }
        out["pages"][name] = page

    out["paddle_reference"] = {
        k: {kk: v[kk] for kk in v if kk != "output"}
        for k, v in paddle["pages"].items()
    }
    out_path = os.path.join(SAMPLES, "deepseek_outputs.json")
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)

    # Compact console summary (no key)
    print(json.dumps({
        "chat_alias_check": {k: out["chat_alias_check"].get(k) for k in ("ok", "http_status", "error", "seconds", "text") if k in out["chat_alias_check"]},
        "pages": {
            name: {
                tag: {k: v for k, v in page.get(tag, {}).items() if k not in ("output", "usage")}
                for tag in ("A", "B")
            }
            for name, page in out["pages"].items()
        },
        "output_file": out_path,
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()