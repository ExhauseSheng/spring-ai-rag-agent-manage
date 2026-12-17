#!/usr/bin/env python
"""
POC-3 OCR route B: qwen2.5vl:7b via Ollama (zero download, already installed).

Run:
  C:/Users/AslanLin/AppData/Local/Temp/p1poc/venv/Scripts/python.exe tools/poc/poc3_ocr_qwen25vl.py

Reads %TEMP%/p1poc/ocr_samples/page*.png, writes qwen_outputs.json and prints metrics.
"""
import base64
import difflib
import json
import os
import subprocess
import time
import urllib.request

SAMPLES = r"C:\Users\AslanLin\AppData\Local\Temp\p1poc\ocr_samples"
OLLAMA = "http://127.0.0.1:11434/api/generate"
PROMPT = ("请提取图片中的全部文字，按原有阅读顺序输出；"
          "如果包含表格，请用 Markdown 表格输出；不要添加任何解释或总结。")

gt = json.load(open(os.path.join(SAMPLES, "ground_truth.json"), encoding="utf-8"))


def gpu_mem():
    try:
        out = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=memory.total,memory.used,memory.free", "--format=csv,noheader,nounits"],
            text=True,
        ).strip()
        return [int(x) for x in out.split(",")]
    except Exception:
        return None


def norm(s):
    return "".join(ch for ch in s if not ch.isspace())


def char_accuracy(pred, truth):
    a, b = norm(pred), norm(truth)
    sm = difflib.SequenceMatcher(None, a, b)
    return round(sm.ratio(), 4), len(a), len(b)


def call(img_path):
    b64 = base64.b64encode(open(img_path, "rb").read()).decode()
    body = json.dumps({
        "model": "qwen2.5vl:7b",
        "prompt": PROMPT,
        "images": [b64],
        "stream": False,
        "options": {"temperature": 0, "num_predict": 1200},
    }).encode()
    req = urllib.request.Request(OLLAMA, data=body, headers={"Content-Type": "application/json"}, method="POST")
    t0 = time.perf_counter()
    with urllib.request.urlopen(req, timeout=600) as r:
        data = json.loads(r.read())
    return data.get("response", ""), round(time.perf_counter() - t0, 2)


result = {"engine": "qwen2.5vl:7b", "gpu_before": gpu_mem(), "pages": {}}
# Warm up once (model load) on page1; then measure page1 again if needed
try:
    first, t_first = call(os.path.join(SAMPLES, "page1_cn.png"))
    result["warmup_page1_s"] = t_first
    result["warmup_loaded"] = True
except Exception as e:
    result["error"] = f"{type(e).__name__}: {str(e)[:300]}"
    result["warmup_loaded"] = False

for name, meta in gt.items():
    path = os.path.join(SAMPLES, name)
    if not result.get("warmup_loaded"):
        break
    try:
        text, secs = call(path)
    except Exception as e:
        result["pages"][name] = {"error": f"{type(e).__name__}: {str(e)[:300]}"}
        continue
    if meta["type"] == "text":
        acc, plen, glen = char_accuracy(text, meta["text"])
        result["pages"][name] = {"seconds": secs, "char_accuracy": acc, "pred_chars": plen, "gt_chars": glen,
                                 "output": text[:1200]}
    else:
        # table: check headers/rows tokens and markdown pipe presence
        flat = " ".join(meta["headers"] + [c for r in meta["rows"] for c in r])
        acc, plen, glen = char_accuracy(text, flat)
        result["pages"][name] = {"seconds": secs, "table_token_accuracy": acc,
                                 "markdown_table": "|" in text, "output": text[:1200]}

result["gpu_after"] = gpu_mem()
with open(os.path.join(SAMPLES, "qwen_outputs.json"), "w", encoding="utf-8") as f:
    json.dump(result, f, ensure_ascii=False, indent=2)
print(json.dumps(result, ensure_ascii=False, indent=2))