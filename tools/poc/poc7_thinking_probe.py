#!/usr/bin/env python
"""
POC-7 follow-up: DeepSeek vision OCR with thinking disabled (Prompt B, 5 pages).

Run (DEEPSEEK_API_KEY from env; never printed):
  python tools/poc/poc7_thinking_probe.py

Tries request controls in order on page1:
  1) thinking: {"type": "disabled"}
  2) effort: "low"
  3) reasoning_effort: "low"
After the first working control, runs Prompt B on all 5 pages and writes
%TEMP%/p1poc/ocr_samples/deepseek_nothink_outputs.json.
"""
import base64
import json
import os
import time
import urllib.error
import urllib.request

SAMPLES = r"C:\Users\AslanLin\AppData\Local\Temp\p1poc\ocr_samples"
ENDPOINT = "https://api.deepseek.com/chat/completions"
KEY = os.environ.get("DEEPSEEK_API_KEY", "")
if not KEY:
    raise SystemExit("DEEPSEEK_API_KEY not set")
USD_CNY = 7.2
PROMPT_B = ("请提取图片中的全部文字，按原有阅读顺序输出；"
            "如果包含表格，请用 Markdown 表格输出；不要添加任何解释或总结。")


def price(usage):
    pt = usage.get("prompt_tokens", 0) or 0
    ct = usage.get("completion_tokens", 0) or 0
    hit = usage.get("prompt_cache_hit_tokens", 0) or 0
    miss = usage.get("prompt_cache_miss_tokens", max(pt - hit, 0)) or max(pt - hit, 0)
    off = hit / 1e6 * 0.003 + miss / 1e6 * 0.15 + ct / 1e6 * 0.6
    peak = hit / 1e6 * 0.006 + miss / 1e6 * 0.30 + ct / 1e6 * 1.2
    return {
        "prompt_tokens": pt, "completion_tokens": ct, "total_tokens": usage.get("total_tokens"),
        "cache_hit_tokens": hit, "cache_miss_tokens": miss,
        "reasoning_tokens": (usage.get("completion_tokens_details") or {}).get("reasoning_tokens"),
        "cost_offpeak_usd": round(off, 6), "cost_peak_usd": round(peak, 6),
        "cost_offpeak_cny": round(off * USD_CNY, 5), "cost_peak_cny": round(peak * USD_CNY, 5),
    }


def call(extra, img_path):
    b64 = base64.b64encode(open(img_path, "rb").read()).decode()
    body = {
        "model": "deepseek-flash",
        "messages": [{"role": "user", "content": [
            {"type": "image_url", "image_url": {"url": "data:image/png;base64," + b64}},
            {"type": "text", "text": PROMPT_B},
        ]}],
        "temperature": 0,
        "max_tokens": 2048,
        "stream": False,
    }
    body.update(extra)
    req = urllib.request.Request(
        ENDPOINT, data=json.dumps(body).encode(),
        headers={"Authorization": "Bearer " + KEY, "Content-Type": "application/json"},
        method="POST",
    )
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=300) as r:
            data = json.loads(r.read())
        secs = time.perf_counter() - t0
        usage = data.get("usage", {}) or {}
        return {"ok": True, "seconds": round(secs, 2), "usage": usage, "cost": price(usage),
                "text": data.get("choices", [{}])[0].get("message", {}).get("content", "") or ""}
    except urllib.error.HTTPError as e:
        return {"ok": False, "http_status": e.code, "error": e.read(1000).decode("utf-8", "ignore")}
    except Exception as e:
        return {"ok": False, "error": f"{type(e).__name__}: {str(e)[:300]}"}


out = {"controls": {}, "chosen": None, "pages": {}}
img1 = os.path.join(SAMPLES, "page1_cn.png")
for label, extra in (
    ("thinking_disabled", {"thinking": {"type": "disabled"}}),
    ("effort_low", {"effort": "low"}),
    ("reasoning_effort_low", {"reasoning_effort": "low"}),
):
    res = call(extra, img1)
    out["controls"][label] = {k: res.get(k) for k in ("ok", "http_status", "error", "seconds", "usage", "cost")}
    if res.get("ok"):
        out["chosen"] = label
        break

if out["chosen"]:
    extra = {
        "thinking_disabled": {"thinking": {"type": "disabled"}},
        "effort_low": {"effort": "low"},
        "reasoning_effort_low": {"reasoning_effort": "low"},
    }[out["chosen"]]
    for name in ("page1_cn.png", "page2_mixed.png", "page3_table.png", "page4_invoice.png", "page5_dense.png"):
        res = call(extra, os.path.join(SAMPLES, name))
        out["pages"][name] = {k: res.get(k) for k in ("ok", "seconds", "usage", "cost", "text")}
        if out["pages"][name].get("ok"):
            out["pages"][name]["cost"] = res["cost"]

path = os.path.join(SAMPLES, "deepseek_nothink_outputs.json")
with open(path, "w", encoding="utf-8") as f:
    json.dump(out, f, ensure_ascii=False, indent=2)
print(json.dumps({
    "controls": {k: {kk: vv for kk, vv in v.items() if kk not in ("text",)} for k, v in out["controls"].items()},
    "chosen": out["chosen"],
    "pages": {n: {k: v for k, v in p.items() if k != "text"} for n, p in out["pages"].items()},
    "output_file": path,
}, ensure_ascii=False, indent=2))