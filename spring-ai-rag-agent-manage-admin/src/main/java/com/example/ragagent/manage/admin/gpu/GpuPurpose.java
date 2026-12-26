package com.example.ragagent.manage.admin.gpu;

/**
 * GPU 用途（P1.2-S41）。
 *
 * <p>只保留已驻留的 {@link #RERANK}（两段式 3400/800 口径）。OCR 已改为进程内 fake /
 * 企业端点 remote，不再占本地显存（3-B 删除了 OCR 档位）。</p>
 */
public enum GpuPurpose {
    RERANK
}