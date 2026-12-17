#!/usr/bin/env python
"""
POC-4 streaming probe: local qwen3:8b first-token latency / token interval via Ollama.

Run:
  python tools/poc/poc4_stream_probe.py

Measures both think=false (user-visible answer tokens) and think=true (reasoning model)
because qwen3:8b emits `thinking` before `response`.
"""
import json
import statistics
import time
import urllib.request

URL = "http://127.0.0.1:11434/api/generate"
PROMPT = "用三句话说明软件安装步骤。"


def run(think, num_predict=300):
    body = json.dumps({
        "model": "qwen3:8b", "prompt": PROMPT, "stream": True,
        "think": think, "options": {"temperature": 0, "num_predict": num_predict},
    }).encode()
    req = urllib.request.Request(URL, data=body, headers={"Content-Type": "application/json"}, method="POST")
    t0 = time.perf_counter()
    first_any = first_txt = None
    times = []
    chars = 0
    with urllib.request.urlopen(req, timeout=300) as r:
        for line in r:
            if not line.strip():
                continue
            d = json.loads(line)
            now = time.perf_counter()
            txt = d.get("response", "") or ""
            th = d.get("thinking", "") or ""
            if (txt or th) and first_any is None:
                first_any = now - t0
            if txt:
                if first_txt is None:
                    first_txt = now - t0
                times.append(now)
                chars += len(txt)
            if d.get("done"):
                break
    total = time.perf_counter() - t0
    iv = [times[i] - times[i - 1] for i in range(1, len(times))]
    return {
        "think": think,
        "first_thinking_or_text_s": round(first_any, 3) if first_any is not None else None,
        "first_response_s": round(first_txt, 3) if first_txt is not None else None,
        "total_s": round(total, 2),
        "response_chars": chars,
        "interval_p50_ms": round(statistics.median(iv) * 1000, 1) if iv else None,
        "interval_p95_ms": round(sorted(iv)[int(0.95 * (len(iv) - 1))] * 1000, 1) if iv else None,
    }


out = {"warmup": run(False, 80)}
out["think_false"] = [run(False) for _ in range(2)]
out["think_true"] = [run(True) for _ in range(1)]
print(json.dumps(out, ensure_ascii=False, indent=2))