package com.example.ragagent.manage.admin.gpu;

/**
 * GPU 用途（P1.2-S39）：显存口径按用途裁定，不再全局一刀切。
 *
 * <p>{@code model_loaded} 只描述 rerank 侧车；装载后地板（post-load-min-free-vram-mib）
 * 只对已驻留的 RERANK 生效。OCR 每次都要新起进程/申请 3214MiB，永远走装载前语义。</p>
 */
public enum GpuPurpose {
    RERANK,
    OCR
}