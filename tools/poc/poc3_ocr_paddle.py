#!/usr/bin/env python
"""
POC-3 OCR route A: PaddleOCR 3.8.0 (CPU, PP-OCRv6_medium) with mkldnn disabled.

Run:
  PADDLE_PDX_MODEL_SOURCE=modelscope PADDLE_PDX_DISABLE_MODEL_SOURCE_CHECK=True \
  C:/Users/AslanLin/AppData/Local/Temp/p1poc/paddle-venv/Scripts/python.exe tools/poc/poc3_ocr_paddle.py

Why enable_mkldnn=False: Paddle 3.3.1 + oneDNN hit
`ConvertPirAttribute2RuntimeAttribute not support [pir::ArrayAttribute<pir::DoubleAttribute>]`
on CPU; disabling mkldnn is the working path (measured).
"""
import difflib
import json
import os
import time

os.environ.setdefault("PADDLE_PDX_MODEL_SOURCE", "modelscope")
os.environ.setdefault("PADDLE_PDX_DISABLE_MODEL_SOURCE_CHECK", "True")

import psutil
from paddleocr import PaddleOCR

SAMPLES = r"C:\Users\AslanLin\AppData\Local\Temp\p1poc\ocr_samples"
gt = json.load(open(os.path.join(SAMPLES, "ground_truth.json"), encoding="utf-8"))
proc = psutil.Process()


def norm(s):
    return "".join(ch for ch in s if not ch.isspace())


def char_accuracy(pred, truth):
    a, b = norm(pred), norm(truth)
    return round(difflib.SequenceMatcher(None, a, b).ratio(), 4), len(a), len(b)


t0 = time.perf_counter()
ocr = PaddleOCR(
    use_doc_orientation_classify=False,
    use_doc_unwarping=False,
    use_textline_orientation=False,
    lang="ch",
    enable_mkldnn=False,
)
init_s = round(time.perf_counter() - t0, 2)
rss_after_init = round(proc.memory_info().rss / 1e6, 1)

result = {"engine": "PaddleOCR 3.8.0 PP-OCRv6_medium CPU (mkldnn=False)",
          "init_s": init_s, "rss_after_init_mb": rss_after_init, "pages": {}}

for name, meta in gt.items():
    path = os.path.join(SAMPLES, name)
    t0 = time.perf_counter()
    res = ocr.predict(path)
    secs = round(time.perf_counter() - t0, 2)
    r = res[0]
    texts = list(r["rec_texts"]) if "rec_texts" in r else []
    text = "\n".join(texts)
    rss = round(proc.memory_info().rss / 1e6, 1)
    if meta["type"] == "text":
        acc, plen, glen = char_accuracy(text, meta["text"])
        result["pages"][name] = {"seconds": secs, "char_accuracy": acc,
                                 "pred_chars": plen, "gt_chars": glen, "rss_mb": rss,
                                 "output": text[:1200]}
    else:
        flat = " ".join(meta["headers"] + [c for r in meta["rows"] for c in r])
        acc, plen, glen = char_accuracy(text, flat)
        result["pages"][name] = {"seconds": secs, "table_token_accuracy": acc,
                                 "markdown_table": False, "rss_mb": rss,
                                 "output": text[:1200]}

# Warm second run on page1 to separate cold/warm
t0 = time.perf_counter()
res = ocr.predict(os.path.join(SAMPLES, "page1_cn.png"))
result["page1_warm_seconds"] = round(time.perf_counter() - t0, 2)
result["rss_end_mb"] = round(proc.memory_info().rss / 1e6, 1)

with open(os.path.join(SAMPLES, "paddle_outputs.json"), "w", encoding="utf-8") as f:
    json.dump(result, f, ensure_ascii=False, indent=2)
print(json.dumps(result, ensure_ascii=False, indent=2))