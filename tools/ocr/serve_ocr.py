#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
P1.2-S39/S40 OCR sidecar: PaddleOCR GPU, HTTP /health + /ocr (default :8020).

Run (Paddle GPU venv; cuDNN borrowed from the torch venv):
  %TEMP%\\p1poc-gpu-paddle\\Scripts\\python.exe tools/ocr/serve_ocr.py --port 8020 --device cuda

Protocol:
  GET  /health -> {"status","device","cuda_available","model_loaded","free_mib"}
  POST /ocr    {"image_base64": "...", "page_no": 1}
       -> {"text": "...", "markdown": "...", "table": bool, "cost_ms": 123}

设计要点（S39 批次一）：
- HTTP 先起，模型后台加载：/health 在模型未就绪时也能立刻报 device，
  进程管理器可用一次 /health 就把 --device cpu 拦下并 kill（不能让 CPU 初始化拖 30s+）。
- 表格（v1.1）：PaddleOCR 文本框按行聚类重建 GFM 表（page3 合成表 20/20、行序保持）；
  列数不一致/单列/无框时降级为纯文本（table=false）。**v1.1 起支持 2 列表格**
  （项目/金额、参数/值、名称/数量这类），但仍是「宁缺勿错」的保守判据：
  2 列同时要求列边界清晰且跨行稳定、表头不是数据、**右列值型占比 ≥60%（无条件，
  表头词表不参与放行）**，任一不满足即降级为普通文本——两栏目录、带/不带冒号的
  表单页（「姓名：张三」「姓名|张三」）、无表头的 key-value 清单、右列纯文本值的
  两列表（项目|负责人）均判 table=false。这是有意的宁缺勿错取舍。本实现不是 PP-StructureV3，
  引擎版本串仍为 paddle-gpu-3.3.1-tblcluster-v1（本卡纯 Python，不改 Java 侧常量）；
  PP-Structure 仅作为批次二候选，不安装。
- 不提供 CPU 回退：--device cpu 仅用于验收“设备校验必须 kill”的负向路径。
"""
import argparse
import base64
import json
import os
import re
import statistics
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

_lock = threading.Lock()
_model = None
_model_error = None
_loaded = False
_device = "cuda"
_actual_device = "unknown"
_device_checked = False
_cudnn_dir = None

MAX_IMAGE_BYTES = 20 * 1024 * 1024


def nvidia_free_mib():
    try:
        out = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=memory.free", "--format=csv,noheader,nounits"],
            text=True, timeout=5,
        ).strip().splitlines()[0]
        return int(out)
    except Exception:
        return None


def nvidia_available():
    try:
        subprocess.check_output(["nvidia-smi", "-L"], text=True, timeout=5)
        return True
    except Exception:
        return False


def setup_cudnn():
    """Paddle 3.3.1 期望 cuDNN 9；本机借用 torch 2.5.1 自带 9.1（同 POC-8 做法）。"""
    global _cudnn_dir
    if _device != "cuda":
        return
    torch_lib = _cudnn_dir or os.environ.get(
        "OCR_CUDNN_DIR",
        os.path.join(os.environ.get("TEMP", ""), "p1poc-gpu", "Lib", "site-packages", "torch", "lib"),
    )
    if not os.path.isdir(torch_lib):
        return
    os.environ["PATH"] = torch_lib + os.pathsep + os.environ.get("PATH", "")
    try:
        os.add_dll_directory(torch_lib)
    except Exception:
        pass
    import ctypes
    for dll in ("cudnn_graph64_9.dll", "cudnn64_9.dll"):
        path = os.path.join(torch_lib, dll)
        if os.path.exists(path):
            try:
                ctypes.WinDLL(path)
            except Exception:
                pass


def load_model():
    global _model, _loaded, _model_error, _actual_device, _device_checked
    try:
        import paddle
        if _device == "cuda":
            # 绝不允许 Paddle 静默回退 CPU：CUDA 不可用就直接标记失败，设备校验据此 kill。
            usable = paddle.device.is_compiled_with_cuda() and paddle.device.cuda.device_count() > 0
            _actual_device = "cuda" if usable else "cpu"
        else:
            _actual_device = "cpu"
        _device_checked = True
        if _device == "cuda" and _actual_device != "cuda":
            _model_error = "CUDA 不可用（未回退 CPU）"
            print("[ocr] CUDA unavailable; CPU fallback refused", flush=True)
            return
        setup_cudnn()
        from paddleocr import PaddleOCR
        kwargs = dict(
            use_doc_orientation_classify=False,
            use_doc_unwarping=False,
            use_textline_orientation=False,
            lang="ch",
            device="gpu:0" if _device == "cuda" else "cpu",
        )
        _model = PaddleOCR(**kwargs)
        # Paddle 可能把 gpu:0 静默切到 CPU；以实际 device 为准，校验不过由进程管理器 kill。
        try:
            _actual_device = "cuda" if "gpu" in str(paddle.get_device()) else "cpu"
        except Exception:
            pass
        if _device == "cuda" and _actual_device != "cuda":
            _model = None
            _model_error = "Paddle 静默切换到 CPU（未回退 CPU）"
            print("[ocr] Paddle fell back to CPU; refused", flush=True)
            return
        _loaded = True
        print(f"[ocr] model loaded device={_actual_device}", flush=True)
    except Exception as e:  # sidecar must answer, never crash the health endpoint
        _model_error = f"{type(e).__name__}: {str(e)[:300]}"
        print(f"[ocr] model load failed: {_model_error}", flush=True)


def _row_cluster(boxes, texts, img_w, img_h):
    """把 PaddleOCR 的框按 y 聚成行、行内按 x 排序；返回 (title, rows)。"""
    items = []
    for text, box in zip(texts, boxes):
        x1, y1, x2, y2 = [float(v) for v in box[:4]]
        items.append({
            "text": text,
            "x": (x1 + x2) / 2.0,
            "y": (y1 + y2) / 2.0,
            "w": max(1.0, x2 - x1),
            "h": max(1.0, y2 - y1),
        })
    if not items:
        return None, []
    heights = [it["h"] for it in items]
    tol = max(10.0, statistics.median(heights) * 0.6)
    items.sort(key=lambda it: it["y"])
    rows = []
    for it in items:
        if rows and abs(it["y"] - rows[-1]["y"]) <= tol:
            rows[-1]["items"].append(it)
            rows[-1]["y"] = (rows[-1]["y"] * (len(rows[-1]["items"]) - 1) + it["y"]) / len(rows[-1]["items"])
        else:
            rows.append({"y": it["y"], "items": [it]})
    title = None
    table_rows = []
    for row in rows:
        cells = sorted(row["items"], key=lambda c: c["x"])
        if len(cells) == 1 and cells[0]["w"] >= img_w * 0.4:
            title = cells[0]["text"]
        else:
            table_rows.append(cells)
    # 合成表格/扫描件的标题常是普通字号（宽度 < 40% 页宽）：首行单格、其余行等列宽 ≥2 时
    # 也按标题处理，否则 cols=1 会把整张表判成非表格。
    if title is None and len(table_rows) >= 3 and len(table_rows[0]) == 1 \
            and all(len(r) >= 2 for r in table_rows[1:]):
        title = table_rows[0][0]["text"]
        table_rows = table_rows[1:]
    return title, table_rows


# --- 2 列表格判据（v1.1）-----------------------------------------------------
# 值型单元格：纯数字 / 带货币 / 带单位 / 日期。「宁缺勿错」的关键——两栏目录、
# 表单、无表头的 key-value 清单右列是文本，不会命中。
_NUM = r"[+-]?(?:\d{1,3}(?:[,，]\d{3})+|\d+)(?:\.\d+)?"
_VALUE_UNIT = (
    r"(?:%|‰|[¥￥$]|元|万元|亿元|万|亿|块|美元|人民币|RMB|CNY|USD|"
    r"[A-Za-z]{1,6}|[°℃]|个|件|台|套|人|岁|层|页|行|列|分|秒|时|天|周|月|年|"
    r"米|厘米|毫米|千米|公里|克|千克|公斤|斤|吨|升|毫升|度|瓦|千瓦|毫安|伏|"
    r"张|只|枚|颗|包|箱|瓶|片|条|项|次|位|名)"
)
_VALUE_RE = re.compile(r"^[¥￥$]?\s*" + _NUM + r"\s*" + _VALUE_UNIT + r"?$")
_DATE_RE = re.compile(
    r"^(?:\d{4}[-/.年]\d{1,2}(?:[-/.月]\d{1,2}日?)?|\d{1,2}[-/月]\d{1,2}日?)$"
)
# 常见表头词：保留用于表头归一与后续调参，**当前不参与判定**。
# 组长裁定：不得把“首行命中表头词”当作跳过“右列值比例”的通行证——它无法区分
# 真表头与表单第一行字段名（姓名/部门/电话/地址 同为字段标签）。
_HEADER_WORDS = frozenset({
    "项目", "名称", "参数", "序号", "编号", "编码", "类型", "类别", "分类", "状态",
    "金额", "数量", "单价", "总价", "价格", "费用", "成本", "税率", "折扣",
    "日期", "时间", "负责人", "部门", "备注", "说明", "描述", "单位", "规格", "型号",
    "属性", "指标", "数值", "值", "比例", "占比", "得分", "排名", "姓名", "工号",
    "电话", "地址", "科目", "成绩", "库存", "条款", "版本", "阶段", "任务", "结果",
    "结论", "产品", "商品", "客户", "供应商", "页数", "页码", "章节", "标题", "内容",
    "上限", "下限", "最小值", "最大值", "平均", "合计", "总计", "面积", "长度",
    "宽度", "高度", "重量", "温度", "电压", "电流", "功率", "频率", "容量", "速度",
    "耗时", "次数", "人数", "件数", "个数", "参数名", "参数值", "默认值", "当前值",
})
_HEADER_NOISE = re.compile(r"[（(].*?[)）]|[：:\s]")
_SENTENCE_PUNCT = re.compile(r"[。；！？]")


def _looks_like_value(text):
    s = (text or "").strip()
    if not s:
        return False
    return bool(_VALUE_RE.match(s) or _DATE_RE.match(s))


def _header_key(text):
    """表头归一：去掉括号补注、冒号/空白，斜杠后只取前半（金额/元 → 金额）。

    当前判定不使用（组长裁定表头词表不得放行 2 列表格），保留给后续调参/表头展示。
    """
    s = _HEADER_NOISE.sub("", (text or "").strip())
    s = re.split(r"[/／]", s)[0].strip()
    return s


def _two_column_table_ok(rows, img_w):
    """2 列表格保守判据：几何清晰 + 表头不是数据 + 右列像值。

    任一条件不满足返回 False（宁可按普通文本切分，也不误判）。
    """
    tolerance = max(12.0, img_w * 0.12)
    min_gap = max(6.0, img_w * 0.01)

    # 1) 列边界清晰：每行两格之间都有稳定空隙（无框时以文本框间距代替）
    for row in rows:
        left, right = row[0], row[1]
        gap = (right["x"] - right["w"] / 2.0) - (left["x"] + left["w"] / 2.0)
        if gap < min_gap:
            return False
    # 2) 列中心跨行稳定：抖动明显即降级（两栏排版不等于表格）
    for c in range(2):
        centers = [row[c]["x"] for row in rows]
        if max(centers) - min(centers) > tolerance:
            return False
    # 3) 表单式左标签（姓名：/部门:）一律不是表格；右格含句末标点说明是句子不是值
    for row in rows:
        label = (row[0]["text"] or "").strip()
        if not label or label.endswith(("：", ":")):
            return False
        if len(label) > 30 or _SENTENCE_PUNCT.search(label):
            return False
        if _SENTENCE_PUNCT.search((row[1]["text"] or "").strip()):
            return False
    # 4) 表头不能是数据行：右列出现数值/日期说明首行更像目录页码或数据
    header = rows[0]
    if any(_looks_like_value(cell["text"]) for cell in header):
        return False
    if any((cell["text"] or "").strip().endswith(("：", ":")) for cell in header):
        return False
    # 5) 右列必须无条件以值为主（>=60%）。表头词表不参与放行：
    #    「姓名|张三」这类无冒号表单页首行同样命中表头词，靠词表无法与真表头区分。
    #    代价：项目|负责人 这类右列纯文本的两列表格会降级——宁缺勿错优先。
    values = [row[1] for row in rows[1:]]
    if not values:
        return False
    ratio = sum(1 for cell in values if _looks_like_value(cell["text"])) / len(values)
    if ratio < 0.6:
        return False
    return True


def build_output_detailed(texts, boxes, img_w, img_h):
    """返回 (text, markdown, is_table, table_cols, table_row_count)。

    `table_row_count` = Markdown 表总行数（**含表头行**；非表格为 0），
    B3 落库对账时不要把它误解成“数据行数”。

    3 列及以上沿用 v1 判据：>=2 行、列数一致、列 x 中心跨行稳定（<=页宽 12%）。
    2 列走 `_two_column_table_ok` 的保守判据；1 列/列数不一致一律降级纯文本。
    """
    text = "\n".join(texts)
    title, rows = _row_cluster(boxes, texts, img_w, img_h)
    if len(rows) < 2:
        return text, text, False, 0, 0
    cols = len(rows[0])
    if any(len(r) != cols for r in rows) or cols < 2:
        return text, text, False, 0, 0
    if cols == 2:
        if not _two_column_table_ok(rows, img_w):
            return text, text, False, 0, 0
    else:
        # 列 x 中心稳定性：同一列跨行的中心波动不能太大（仅比列数会大面积误判）
        tolerance = max(12.0, img_w * 0.12)
        for c in range(cols):
            centers = [row[c]["x"] for row in rows]
            if max(centers) - min(centers) > tolerance:
                return text, text, False, 0, 0

    def esc(s):
        return (s or "").replace("|", "\\|").replace("\n", " ").strip()

    header = [esc(c["text"]) for c in rows[0]]
    lines = []
    if title:
        lines.extend(["### " + esc(title), ""])
    lines.append("| " + " | ".join(header) + " |")
    lines.append("|" + "|".join(["---"] * cols) + "|")
    for row in rows[1:]:
        lines.append("| " + " | ".join(esc(c["text"]) for c in row) + " |")
    return text, "\n".join(lines), True, cols, len(rows)


def build_output(texts, boxes, img_w, img_h):
    """向后兼容包装：返回 (text, markdown, is_table)。"""
    text, markdown, is_table, _, _ = build_output_detailed(texts, boxes, img_w, img_h)
    return text, markdown, is_table


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def _json(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path == "/health":
            cuda = (_actual_device == "cuda") if _device_checked else (_device == "cuda" and nvidia_available())
            self._json(200, {
                "status": "ok",
                "device": _actual_device,
                "cuda_available": cuda,
                "model_loaded": _loaded,
                # 模型加载失败的原文必须暴露给进程管理器，否则日志只剩“启动失败”，
                # 分不清缺依赖 / CUDA OOM / cuDNN 版本不对（S41 同类坑）。
                "load_error": _model_error,
                "free_mib": nvidia_free_mib() if _device == "cuda" else None,
            })
            return
        self._json(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/ocr":
            self._json(404, {"error": "not found"})
            return
        try:
            n = int(self.headers.get("Content-Length", "0"))
            if n <= 0 or n > MAX_IMAGE_BYTES * 2:
                self._json(400, {"error": "invalid body size"})
                return
            payload = json.loads(self.rfile.read(n) or b"{}")
            raw = base64.b64decode(payload.get("image_base64") or "", validate=True)
            if not raw or len(raw) > MAX_IMAGE_BYTES:
                self._json(400, {"error": "image_base64 missing/too large"})
                return
            if not _loaded:
                self._json(503, {"error": _model_error or "model not loaded"})
                return
            from PIL import Image
            import io as _io
            import numpy as _np
            img = Image.open(_io.BytesIO(raw)).convert("RGB")
            img_w, img_h = img.size
            array = _np.array(img)
            t0 = time.perf_counter()
            with _lock:
                res = _model.predict(array)
            cost_ms = round((time.perf_counter() - t0) * 1000)
            r = res[0] if res else {}
            texts = list(r.get("rec_texts") or [])
            boxes = r.get("rec_boxes")
            boxes = boxes.tolist() if hasattr(boxes, "tolist") else (boxes or [])
            text, markdown, is_table, table_cols, table_row_count = build_output_detailed(
                texts, boxes, img_w, img_h)
            # table_cols/table_row_count 为 v1.1 追加字段（非表格时为 0）；
            # table_row_count **含表头行**。既有字段一个不动，Java 侧只按需读
            # text/markdown/table，忽略追加字段。
            self._json(200, {"text": text, "markdown": markdown, "table": is_table,
                             "table_cols": table_cols,
                             "table_row_count": table_row_count,
                             "cost_ms": cost_ms})
        except Exception as e:
            self._json(500, {"error": f"{type(e).__name__}: {str(e)[:300]}"})

    def log_message(self, fmt, *args):
        # 保留访问日志但降噪；需要时用 OCR_DEBUG=1
        if os.environ.get("OCR_DEBUG") == "1":
            sys.stderr.write("%s - %s\n" % (self.address_string(), fmt % args))


def main():
    global _device, _cudnn_dir
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=int(os.environ.get("OCR_PORT", "8020")))
    ap.add_argument("--device", choices=["cuda", "cpu"], default=os.environ.get("OCR_DEVICE", "cuda"))
    ap.add_argument("--cudnn-dir", default=os.environ.get("OCR_CUDNN_DIR"))
    args = ap.parse_args()
    _device = args.device
    _cudnn_dir = args.cudnn_dir
    if _device == "cpu":
        # CPU 是负向路径：第一个 /health 就报 cpu，进程管理器立即 kill
        _actual_device = "cpu"
        _device_checked = True
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    print(f"[ocr] listening on :{args.port} device={_device} (model loading in background)", flush=True)
    load_model()
    while True:
        time.sleep(3600)


if __name__ == "__main__":
    main()