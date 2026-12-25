# -*- coding: utf-8 -*-
"""P2 健康契约单测（不加载 Paddle / 不碰 GPU）。

Run: python tools/ocr/test_health_contract.py
"""
import os
import shutil
import sys
import tempfile
import types
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import serve_ocr as s


class _FakeCuda:
    """伪造 CUDA 显存 API：只用于单测判据，不加载 Paddle。"""

    def __init__(self, alloc=0, peak=0, raise_alloc=False,
                 raise_reset=False, raise_max=False, alloc_sequence=None):
        self.alloc = alloc
        self.peak = peak
        self.raise_alloc = raise_alloc
        self.raise_reset = raise_reset
        self.raise_max = raise_max
        self.alloc_sequence = list(alloc_sequence or [])

    def memory_allocated(self):
        if self.raise_alloc:
            raise RuntimeError("memory_allocated unavailable")
        if self.alloc_sequence:
            return self.alloc_sequence.pop(0)
        return self.alloc

    def reset_max_memory_allocated(self):
        if self.raise_reset:
            raise RuntimeError("reset unavailable")

    def max_memory_allocated(self):
        if self.raise_max:
            raise RuntimeError("max unavailable")
        return self.peak


def _fake_paddle(cuda):
    return types.SimpleNamespace(device=types.SimpleNamespace(cuda=cuda))


class HealthContractTest(unittest.TestCase):

    def setUp(self):
        s._device = "cuda"
        s._device_claimed = "cuda"
        s._device_verified = "unknown"
        s._loaded = False
        s._model_error = None
        s._cudnn_error = None

    def test_payload_keeps_device_and_adds_verified_claimed(self):
        payload = s.health_payload()
        for key in ("device", "device_claimed", "device_verified",
                    "cuda_available", "model_loaded", "load_error"):
            self.assertIn(key, payload)
        self.assertEqual(payload["device"], payload["device_verified"])
        self.assertIn(payload["device"], ("cuda", "cpu", "unknown"))
        self.assertIn(payload["device_claimed"], ("cuda", "cpu"))

    def test_preload_never_claims_cuda(self):
        # 旧实现会因“看得见卡”报 cuda；新契约加载前一律 unknown
        s._device_verified = "unknown"
        s._loaded = False
        payload = s.health_payload()
        self.assertEqual(payload["device_verified"], "unknown")
        self.assertEqual(payload["device"], "unknown")
        self.assertFalse(payload["cuda_available"])

    # --- status 语义：只表示可服务；进程存活单独 process_up -----------------
    def test_status_ok_only_when_cuda_and_loaded(self):
        s._device_verified = "cuda"
        s._loaded = True
        payload = s.health_payload()
        self.assertEqual(payload["status"], "ok")
        self.assertTrue(payload["process_up"])

    def test_status_loading_while_model_loading(self):
        s._device_verified = "unknown"
        s._loaded = False
        s._model_error = None
        payload = s.health_payload()
        self.assertEqual(payload["status"], "loading")
        self.assertTrue(payload["process_up"])

    def test_status_not_ready_on_error_or_cpu(self):
        s._device_verified = "cpu"
        s._loaded = False
        self.assertEqual(s.health_payload()["status"], "not_ready")

        s._device_verified = "unknown"
        s._loaded = False
        s._model_error = "cuDNN 初始化失败"
        self.assertEqual(s.health_payload()["status"], "not_ready")

        s._device_verified = "unknown"
        s._loaded = True
        s._model_error = None
        self.assertEqual(s.health_payload()["status"], "not_ready")

    def test_unknown_is_normalized_and_never_cuda(self):
        s._device_verified = "gpu:0"  # 历史/脏值，不能透传
        payload = s.health_payload()
        self.assertEqual(payload["device_verified"], "unknown")
        self.assertEqual(payload["device"], "unknown")

    def test_cudnn_missing_dir_sets_error_and_refuses(self):
        missing = os.path.join(tempfile.gettempdir(), "definitely-missing-cudnn-b3")
        self.assertFalse(s.setup_cudnn(torch_lib=missing))
        self.assertIn("不存在", s._cudnn_error)

    def _make_dlls(self, d, missing=()):
        for name in s.REQUIRED_CUDNN_DLLS:
            if name in missing:
                continue
            with open(os.path.join(d, name), "wb") as f:
                f.write(b"not a real dll")

    def test_cudnn_dll_load_failure_is_loud(self):
        d = tempfile.mkdtemp(prefix="b3-cudnn-")
        try:
            self._make_dlls(d)
            self.assertFalse(s.setup_cudnn(torch_lib=d))
            self.assertIn("装载失败", s._cudnn_error)
        finally:
            shutil.rmtree(d, ignore_errors=True)

    def test_cudnn_missing_cublas_sets_error(self):
        d = tempfile.mkdtemp(prefix="b3-nocublas-")
        try:
            self._make_dlls(d, missing=("cublas64_12.dll",))
            self.assertFalse(s.setup_cudnn(torch_lib=d))
            self.assertIn("cublas64_12.dll", s._cudnn_error)
        finally:
            shutil.rmtree(d, ignore_errors=True)

    def test_cudnn_missing_heuristic_dll_is_named(self):
        d = tempfile.mkdtemp(prefix="b3-noheur-")
        try:
            self._make_dlls(d, missing=("cudnn_heuristic64_9.dll",))
            self.assertFalse(s.setup_cudnn(torch_lib=d))
            self.assertIn("cudnn_heuristic64_9.dll", s._cudnn_error)
        finally:
            shutil.rmtree(d, ignore_errors=True)

    def test_default_cudnn_dir_is_fixed_not_temp(self):
        self.assertEqual(s.DEFAULT_CUDNN_DIR, r"D:\Models\paddle-cuda-libs")
        self.assertNotIn("TEMP", s.DEFAULT_CUDNN_DIR.upper())

    # --- device_verified 判据：有 GPU 显存=结论，涨多少不算 -------------------
    def test_evidence_cuda_from_memory_allocated_positive(self):
        cuda = _FakeCuda(alloc=1)
        verified, detail, mem_alloc, _ = s._probe_gpu_evidence(
            warmup=lambda: None, paddle_module=_fake_paddle(cuda))
        self.assertEqual(verified, "cuda")
        self.assertEqual(mem_alloc, 1)
        self.assertIn("memory_allocated", detail)

    def test_evidence_cuda_from_max_alloc_positive_without_threshold(self):
        # 旁证只要 >0 就够：1 字节也判 cuda，不再有 200MiB 门槛
        cuda = _FakeCuda(alloc=0, peak=1)
        verified, detail, _, max_alloc = s._probe_gpu_evidence(
            warmup=lambda: None, paddle_module=_fake_paddle(cuda))
        self.assertEqual(verified, "cuda")
        self.assertEqual(max_alloc, 1)
        self.assertIn("max_memory_allocated=1", detail)

    def test_evidence_cuda_from_process_probe(self):
        # 主判据/旁证都为 0，但本进程探针能算且随后 memory_allocated>0 → cuda（标明 evidence=probe）
        cuda = _FakeCuda(alloc_sequence=[0, 1], peak=0)
        verified, detail, mem_alloc, _ = s._probe_gpu_evidence(
            warmup=lambda: None, paddle_module=_fake_paddle(cuda),
            gpu_probe=lambda paddle: None)
        self.assertEqual(verified, "cuda")
        self.assertEqual(mem_alloc, 1)
        self.assertIn("evidence=probe", detail)

    def test_evidence_unknown_when_both_zero_even_if_warmup_ok(self):
        cuda = _FakeCuda(alloc=0, peak=0)
        verified, detail, mem_alloc, _ = s._probe_gpu_evidence(
            warmup=lambda: None, paddle_module=_fake_paddle(cuda),
            gpu_probe=lambda paddle: None)
        self.assertEqual(verified, "unknown")
        self.assertEqual(mem_alloc, 0)
        self.assertIn("memory_allocated=0", detail)

    def test_evidence_unknown_when_api_raises(self):
        def boom(paddle):
            raise RuntimeError("probe boom")

        cuda = _FakeCuda(raise_alloc=True, raise_reset=True, raise_max=True)
        verified, detail, _, _ = s._probe_gpu_evidence(
            warmup=lambda: None, paddle_module=_fake_paddle(cuda), gpu_probe=boom)
        self.assertEqual(verified, "unknown")
        self.assertIn("memory_allocated", detail)

    def test_evidence_unknown_when_warmup_fails_and_no_growth(self):
        def boom():
            raise RuntimeError("warmup boom")

        cuda = _FakeCuda(alloc=0, peak=0)
        verified, detail, _, _ = s._probe_gpu_evidence(
            warmup=boom, paddle_module=_fake_paddle(cuda),
            gpu_probe=lambda paddle: None)
        self.assertEqual(verified, "unknown")
        self.assertIn("warmup", detail)


if __name__ == "__main__":
    unittest.main(verbosity=2)