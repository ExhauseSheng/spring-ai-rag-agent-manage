#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
P1.2-S39/S40 OCR sidecar: PaddleOCR GPU, HTTP /health + /ocr (default :8020).

Run (Paddle GPU venv; cuDNN borrowed from the torch venv):
  %TEMP%\\p1poc-gpu-paddle\\Scripts\\python.exe tools/ocr/serve_ocr.py --port 8020 --device cuda

Protocol:
  GET  /health -> {"status","process_up","device","device_claimed","device_verified",
                   "cuda_available","model_loaded","load_error","cudnn_error","free_mib"}
       - status 只表示可服务：ok=cuda+model_loaded；loading=仍在加载；其余 not_ready；
         process_up 单独表示进程活着（不与可服务语义混用）
       - device = device_verified（兼容旧字段）；加载前恒为 unknown，不因“看得见卡”报 cuda
       - device_verified：主判据 memory_allocated()>0 → cuda；旁证 max_memory_allocated()>0 → cuda；
         兜底本进程极小 GPU 探针（evidence=probe）；全都拿不到 → unknown 并拒绝就绪。
         不看“涨了多少”；free/total 与 nvidia-smi 进程显存只作参考/日志；cpu 仅显式 cpu/无 CUDA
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
- cuDNN/cuBLAS 固定目录默认 `D:\Models\paddle-cuda-libs`（env `OCR_CUDNN_DEFAULT_DIR` 可配）；
  显式 `--cudnn-dir`/`OCR_CUDNN_DIR` 优先。**禁止回落 %TEMP%**（Windows 存储感知会清理）。
- 父进程看门狗：launcher 传 `--parent-pid`（env `OCR_PARENT_PID` 同义）；侧车 1s 探活，
  父死立即 `os._exit(0)`（SIGKILL/服务管理器强杀时不依赖 ShutdownHook）。Windows 用
  `OpenProcess(SYNCHRONIZE)+WaitForSingleObject(h,0)`，无新依赖；拿不到句柄按父已死处理。
  stub 拉起真实解释器时，stub 必须把自己的 PID 传给子进程。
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
_device = "cuda"            # 请求/配置的设备（--device）
_device_claimed = "cuda"    # health 的“声称”字段（向后兼容）
_device_verified = "unknown"  # 只有在拿到 GPU 使用证据后才允许是 cuda
_cudnn_error = None
_gpu_evidence = None
_cudnn_dir = None

# P6：固定 cuDNN 目录（可被 OCR_CUDNN_DEFAULT_DIR 覆盖）。**理由：Windows 存储感知
# 会静默清理 %TEMP%，旧默认 %TEMP%\p1poc-gpu\...\torch\lib 会突然消失；禁止改回临时目录。**
DEFAULT_CUDNN_DIR = os.environ.get("OCR_CUDNN_DEFAULT_DIR", r"D:\Models\paddle-cuda-libs")

# P6：固定目录必须齐全的 10 个 DLL（缺哪个就点名哪个）。
REQUIRED_CUDNN_DLLS = (
    "cublas64_12.dll", "cublasLt64_12.dll", "cudnn64_9.dll",
    "cudnn_adv64_9.dll", "cudnn_cnn64_9.dll",
    "cudnn_engines_precompiled64_9.dll",
    "cudnn_engines_runtime_compiled64_9.dll",
    "cudnn_graph64_9.dll", "cudnn_heuristic64_9.dll", "cudnn_ops64_9.dll",
)

MAX_IMAGE_BYTES = 20 * 1024 * 1024


def _parent_alive(parent_pid):
    """父进程是否存活（无新依赖）。拿不到句柄按“父已死”处理（宁自杀不留孤儿）。"""
    if parent_pid is None or parent_pid <= 0:
        return True
    if os.name == "nt":
        import ctypes
        from ctypes import wintypes
        SYNCHRONIZE = 0x00100000
        WAIT_TIMEOUT = 0x00000102
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        kernel32.OpenProcess.restype = wintypes.HANDLE
        kernel32.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
        kernel32.WaitForSingleObject.restype = wintypes.DWORD
        kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
        kernel32.CloseHandle.restype = wintypes.BOOL
        handle = kernel32.OpenProcess(SYNCHRONIZE, False, wintypes.DWORD(parent_pid))
        if not handle:
            return False
        try:
            # WAIT_TIMEOUT(258) = 仍存活；WAIT_OBJECT_0(0) = 已退出；其它/失败按死处理
            return kernel32.WaitForSingleObject(handle, 0) == WAIT_TIMEOUT
        finally:
            kernel32.CloseHandle(handle)
    try:
        os.kill(parent_pid, 0)
        return True
    except OSError:
        return False


def start_parent_watchdog(parent_pid):
    """守护线程：每 1s 探一次父进程；父死立即 os._exit(0)，不等待 HTTP/优雅收尾。

    契约：launcher 通过 `--parent-pid` 与 env `OCR_PARENT_PID` 传 JVM PID；
    若侧车是 stub 拉起真实解释器，stub 必须把**自己的 PID** 传给子进程。
    """
    def loop():
        while True:
            if not _parent_alive(parent_pid):
                print(f"[ocr] parent pid={parent_pid} gone; os._exit(0)", flush=True)
                os._exit(0)
            time.sleep(1.0)

    threading.Thread(target=loop, name="ocr-parent-watchdog", daemon=True).start()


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


def nvidia_process_mib(pid):
    """**本进程**在 GPU 上的显存（nvidia-smi compute-apps，MiB）。

    这是“本进程可归因”的信号，不是宿主 free/total；WDDM 下可能查不到 → None
    （None 不等于 CPU，见 _probe_gpu_evidence）。
    """
    try:
        out = subprocess.check_output(
            ["nvidia-smi", "--query-compute-apps=pid,used_gpu_memory",
             "--format=csv,noheader,nounits"],
            text=True, timeout=5,
        )
        for line in out.splitlines():
            parts = [p.strip() for p in line.split(",")]
            if len(parts) >= 2 and parts[0].isdigit() and int(parts[0]) == int(pid):
                return int(parts[1])
    except Exception:
        pass
    return None


def setup_cudnn(torch_lib=None):
    """Paddle 3.3.1 期望 cuDNN 9；本机借用 torch 2.5.1 自带 9.1（同 POC-8 做法）。

    失败必须**大声**：目录不存在 / add_dll_directory 失败 / 任一 DLL 装载失败都
    记录到 `_cudnn_error` 并返回 False，由 load_model 拒绝就绪（health.load_error）。
    """
    global _cudnn_dir, _cudnn_error
    if _device != "cuda":
        return True
    # 优先级：显式参数/--cudnn-dir > OCR_CUDNN_DIR > 固定目录（不再回落 %TEMP%）
    lib = (torch_lib or _cudnn_dir or os.environ.get("OCR_CUDNN_DIR")
           or DEFAULT_CUDNN_DIR)
    _cudnn_dir = lib
    if not os.path.isdir(lib):
        _cudnn_error = "cuDNN 目录不存在：" + str(lib)
        print("[ocr] WARN " + _cudnn_error, flush=True)
        return False
    os.environ["PATH"] = lib + os.pathsep + os.environ.get("PATH", "")
    try:
        os.add_dll_directory(lib)
    except Exception as e:
        _cudnn_error = "add_dll_directory 失败：" + str(e)
        print("[ocr] WARN " + _cudnn_error, flush=True)
    import ctypes
    loaded = []
    required = REQUIRED_CUDNN_DLLS
    # 先查齐全，再装载：缺文件要直接点名（尤其 cublas），不能被更早的 DLL 装载失败掩盖
    for dll in required:
        path = os.path.join(lib, dll)
        if not os.path.exists(path):
            _cudnn_error = "cuDNN DLL 缺失：" + path
            print("[ocr] WARN " + _cudnn_error, flush=True)
            return False
    for dll in required:
        path = os.path.join(lib, dll)
        try:
            ctypes.WinDLL(path)
            loaded.append(dll)
        except Exception as e:
            _cudnn_error = "cuDNN DLL 装载失败：" + path + "（" + str(e) + "）"
            print("[ocr] WARN " + _cudnn_error, flush=True)
            return False
    if not loaded:
        _cudnn_error = "cuDNN 未装载任何 DLL：" + str(lib)
        print("[ocr] WARN " + _cudnn_error, flush=True)
        return False
    return True


def _default_gpu_probe(paddle):
    """兜底探针：在本进程强制 gpu:0 建小张量做一次 matmul，并同步取结果。

    这不是模型自身的分配证据，detail 里会标 `evidence=probe`；只用于回答
    “这个进程现在到底能不能用 GPU 算”，避免 PaddleX static predictor 的分配
    是否进 `memory_allocated()` 成为判死好机器的理由。
    """
    paddle.device.set_device("gpu:0")
    x = paddle.ones([512, 512], dtype="float32")
    y = paddle.matmul(x, x)
    y.numpy()  # 强制执行/同步，缺 cublas 等会在这一行炸


def _probe_gpu_evidence(warmup=None, paddle_module=None, gpu_probe=None):
    """只认“本进程在 GPU 上有显存 / 能用 GPU 算”；返回
    (verified, detail, mem_alloc, max_alloc)。

    最终口径（P2 组长定死）：
      1) 主判据：`paddle.device.cuda.memory_allocated() > 0` → `cuda`。
         有显存 = 这个进程确实在 GPU 上分配过，**这就是结论本身**。
      2) 旁证（仅当主判据为 0/异常）：`reset_max_memory_allocated()` → 极小 warmup
         → `max_memory_allocated()`，**只要 > 0 就够**（无 200MiB 门槛；实测正常 GPU
         计算 local_alloc 只有 3–4MiB，阈值会把好机器判死）。
      3) 兜底：前两条都为 0/异常时，允许本进程跑一次极小 GPU 探针（`evidence=probe`）：
         强制 gpu:0 建 512×512 张量做一次 matmul，不抛异常且随后 `memory_allocated()>0`
         → `cuda`；detail 必须写明 `evidence=probe`（不是模型自身分配的证据）。
      4) 三条全部拿不到 → `unknown`（拒绝就绪，原因写进 model_error）。
         **绝不把“拿不到证据”折成 `cpu`**；`cpu` 只来自显式 `--device cpu` 或
         paddle 未编译 CUDA / `device_count()==0`。

    `nvidia-smi --query-compute-apps` 的本进程显存**不作证据**，只在加载完成时打日志，
    供测试与 `device_verified` 交叉印证。free/total 显存同样只作参考。

    另：`paddle.get_device()` 也不是判据。官方 docstring（paddle/device/__init__.py
    L644-663）原文：'get the current global device ... if the global device is not set,
    it will return ... "gpu:x" when cuda is available' —— CUDA 版只要看得到卡就默认
    gpu:x，与“这一页到底在哪算”无关。
    """
    mem_alloc = None
    max_alloc = None
    details = []
    try:
        paddle = paddle_module if paddle_module is not None else __import__("paddle")
        cuda = paddle.device.cuda
    except Exception as e:
        return ("unknown", "paddle/cuda 不可用：" + type(e).__name__ + ":" + str(e)[:120],
                None, None)

    try:
        mem_alloc = int(cuda.memory_allocated())
        if mem_alloc > 0:
            return "cuda", f"memory_allocated={mem_alloc}", mem_alloc, None
        details.append(f"memory_allocated={mem_alloc}")
    except Exception as e:
        details.append("memory_allocated 读取失败：" + type(e).__name__
                       + ":" + str(e)[:120])

    try:
        cuda.reset_max_memory_allocated()
        if warmup is not None:
            try:
                warmup()
            except Exception as e:
                details.append("warmup 失败：" + type(e).__name__ + ":" + str(e)[:120])
        max_alloc = int(cuda.max_memory_allocated())
        details.append(f"max_memory_allocated={max_alloc}")
        if max_alloc > 0:
            return "cuda", "; ".join(details), mem_alloc, max_alloc
    except Exception as e:
        details.append("max_memory_allocated 不可用：" + type(e).__name__
                       + ":" + str(e)[:120])

    # 兜底探针：只回答“这个进程现在能不能用 GPU 算”，不冒充模型分配证据
    try:
        probe = gpu_probe if gpu_probe is not None else _default_gpu_probe
        probe(paddle)
        after = int(cuda.memory_allocated())
        details.append(f"probe memory_allocated={after}")
        if after > 0:
            return "cuda", "evidence=probe; " + "; ".join(details), after, max_alloc
    except Exception as e:
        details.append("probe 失败：" + type(e).__name__ + ":" + str(e)[:200])

    return ("unknown", "; ".join(details) if details else "无可用显存证据",
            mem_alloc, max_alloc)


def load_model():
    global _model, _loaded, _model_error, _device_verified, _device_claimed
    global _cudnn_error, _gpu_evidence
    _device_claimed = _device
    _device_verified = "unknown"
    _cudnn_error = None
    try:
        import paddle
        if _device == "cuda":
            # 预检只决定“是否有卡可试”，不产生 device=verified 的结论。
            usable = paddle.device.is_compiled_with_cuda() and paddle.device.cuda.device_count() > 0
            if not usable:
                _device_verified = "cpu"
                _model_error = "CUDA 不可用（未回退 CPU）"
                print("[ocr] CUDA unavailable; CPU fallback refused", flush=True)
                return
        else:
            _device_verified = "cpu"
        if _device == "cuda" and not setup_cudnn():
            _model_error = "cuDNN 初始化失败（拒绝就绪）：" + (_cudnn_error or "unknown")
            print("[ocr] " + _model_error, flush=True)
            return
        from paddleocr import PaddleOCR
        kwargs = dict(
            use_doc_orientation_classify=False,
            use_doc_unwarping=False,
            use_textline_orientation=False,
            lang="ch",
            device="gpu:0" if _device == "cuda" else "cpu",
        )
        _model = PaddleOCR(**kwargs)
        if _device == "cuda":
            def warmup():
                import numpy as np
                img = np.full((160, 160, 3), 255, dtype=np.uint8)
                img[40:120, 30:130, :] = 0  # 画一块黑，保证 det/rec 真跑
                _model.predict(img)

            verified, detail, mem_alloc, max_alloc = _probe_gpu_evidence(warmup)
            _device_verified = verified
            _gpu_evidence = detail
            process_mib = nvidia_process_mib(os.getpid())
            # 本进程 nvidia-smi 显存只作交叉印证，不参与 device_verified 判定
            print(f"[ocr] evidence: process_vram_mib={process_mib} "
                  f"memory_allocated={mem_alloc} max_memory_allocated={max_alloc} "
                  f"device_verified={verified} detail={detail[:300]}", flush=True)
            if verified != "cuda":
                _model = None
                _loaded = False
                _model_error = ("GPU 使用证据不足：device_verified=unknown（"
                                + detail[:300] + "）；拒绝就绪")
                print("[ocr] " + _model_error, flush=True)
                return
        _loaded = True
        print(f"[ocr] model loaded device_verified={_device_verified} evidence={_gpu_evidence}",
              flush=True)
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


def health_payload():
    """健康契约（P2）：`device` 只报**已验证**的设备；无证据一律 unknown。

    字段向后兼容：保留 `device`（语义=verified），新增 `device_claimed`/`device_verified`。
    加载前不得报 cuda（旧实现“看得见卡就算 cuda”已删除）。
    `status` 只表示**可服务**：`ok` = device_verified=cuda 且 model_loaded=true；
    `loading` = 仍在加载；其余 `not_ready`。进程存活另用 `process_up`，两种语义不混用。
    `free_mib` / `gpu_free_mib` **仅供参考，不作 device_verified 的证据**。
    """
    verified = _device_verified if _device_verified in ("cuda", "cpu", "unknown") else "unknown"
    if verified == "cuda" and _loaded:
        status = "ok"
    elif (not _loaded) and _model_error is None and verified == "unknown":
        status = "loading"
    else:
        status = "not_ready"
    free_mib = nvidia_free_mib() if _device_claimed == "cuda" else None
    return {
        "status": status,
        "process_up": True,
        "device": verified,
        "device_claimed": _device_claimed,
        "device_verified": verified,
        "cuda_available": verified == "cuda",
        "model_loaded": _loaded,
        "load_error": _model_error,
        "cudnn_error": _cudnn_error,
        "device_evidence": _gpu_evidence,
        # 仅参考：free 变化可能来自其它进程，不能证明本进程在用 GPU
        "free_mib": free_mib,
        "gpu_free_mib": free_mib,
    }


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
            self._json(200, health_payload())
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
    global _device, _device_claimed, _device_verified, _cudnn_dir
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=int(os.environ.get("OCR_PORT", "8020")))
    ap.add_argument("--device", choices=["cuda", "cpu"], default=os.environ.get("OCR_DEVICE", "cuda"))
    ap.add_argument("--cudnn-dir", default=os.environ.get("OCR_CUDNN_DIR"))
    ap.add_argument("--parent-pid", type=int,
                    default=int(os.environ.get("OCR_PARENT_PID", "0") or "0"))
    args = ap.parse_args()
    _device = args.device
    _device_claimed = args.device
    _cudnn_dir = args.cudnn_dir
    if _device == "cpu":
        # CPU 是负向路径：第一个 /health 就报 device_verified=cpu，进程管理器立即 kill
        _device_verified = "cpu"
    if args.parent_pid and args.parent_pid > 0:
        # JVM/stub 被强杀后侧车必须自杀，不能留 4.5GiB 显存的孤儿继续提供 OCR
        start_parent_watchdog(args.parent_pid)
        print(f"[ocr] parent watchdog on pid={args.parent_pid} (interval 1s)", flush=True)
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    print(f"[ocr] listening on :{args.port} device={_device} (model loading in background)", flush=True)
    load_model()
    while True:
        time.sleep(3600)


if __name__ == "__main__":
    main()