package com.example.ragagent.manage.admin.ocr;

import java.net.URI;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * P1.2-S39/S40 OCR 配置（{@code app.ocr.*}）。
 *
 * <p><b>默认关闭</b>：开启前必须先准备 OCR 侧车（`tools/ocr/serve_ocr.py`，默认 8020）与
 * Paddle GPU venv；否则每个扫描件都会 PENDING→5min→FAILED，用户第一印象是“上传坏了”。
 * 开启时同时要求 {@code app.ocr.evict-embedding=true}（否则启动直接失败，见 OcrStartupValidator）。</p>
 */
@ConfigurationProperties(prefix = "app.ocr")
public class OcrProperties {

    /** 总开关；默认 false（灰度，显式开启）。 */
    private boolean enabled = false;

    /** OCR 侧车地址（按租约起停的子进程，端口固定）。 */
    private String endpoint = "http://127.0.0.1:8020";

    /**
     * 侧车端口兜底值：<b>仅在 {@link #endpoint} 未带端口时生效</b>。
     * 正常以 endpoint 为唯一来源（启动参数、健康 URL、孤儿探测三处都从 {@link #getPort()} 取）。
     */
    private int port = 8020;

    /** 单次 OCR 的显存需要（MiB）：used 侧取大值 3214（POC-8 2685 / S36 3214 / rerank+OCR 2936）。 */
    private int requiredMib = 3214;

    /** 经验余量（MiB）：WDDM/CUDA context/桌面波动，非实测。 */
    private int marginMib = 300;

    /**
     * OCR 驱逐 embedding 开关（默认 true）。
     * OCR 就是“离线批处理窗口”，与 rerank 的 {@code app.gpu.evict-embedding-on-pressure}
     * 语义不同，不复用；为 false 且 enabled=true 时启动失败。
     */
    private boolean evictEmbedding = true;

    /** Python 解释器（Paddle GPU venv）；P2 起必须是绝对路径且启动前校验存在。 */
    private String pythonPath = "";

    /**
     * cuDNN DLL 目录（torch/lib 等）；P2 起由 launcher 显式传给子进程（OCR_CUDNN_DIR + --cudnn-dir），
     * 启动前校验目录存在。为空时回落 {@code %TEMP%/p1poc-gpu/Lib/site-packages/torch/lib}。
     */
    private String cudnnDir = "";

    /**
     * 固定 cuDNN 目录（默认 {@code D:/Models/paddle-cuda-libs}）。
     *
     * <p><b>存在的理由</b>：Windows 存储感知会静默清理 {@code %TEMP%}，旧的
     * {@code %TEMP%\p1poc-gpu\...\torch\lib} 会突然消失；固定目录与 rerank 模型同盘。
     * 这是可配置属性（env {@code OCR_CUDNN_DEFAULT_DIR}），<b>禁止把默认值改回临时目录</b>。</p>
     */
    private String cudnnDefaultDir = "D:/Models/paddle-cuda-libs";

    /** OCR 侧车脚本路径（相对项目根）。 */
    private String scriptPath = "tools/ocr/serve_ocr.py";

    /** 空闲优先：最后一条问答之后至少空闲该时长才取租约。 */
    private long idleMs = 15_000L;

    /** 连续让路超过该时长 → 强制取一次租约（仍要求无在飞问答）。 */
    private long starvationMs = 600_000L;

    /** 单次租约最长占用（毫秒）。 */
    private long leaseMaxMs = 10_000L;

    /** 单次租约最多处理页数（≤12 页：12×0.3s+init1.5s≈5.1s）。 */
    private int leaseMaxPages = 12;

    /** 排队/等显卡超过该时长 → FAILED「显存资源超时（5 分钟）」。 */
    private long pendingTimeoutMs = 300_000L;

    /** 页级尝试次数（含首次）。 */
    private int pageRetries = 3;

    /** 单页 OCR 请求超时。 */
    private int pageTimeoutMs = 30_000;

    /** 侧车 /health 超时。 */
    private int healthTimeoutMs = 2_000;

    /** 侧车启动 + 模型就绪等待上限（CUDA 分支）。 */
    private int startupTimeoutMs = 30_000;

    /**
     * 租约结束释放进程后，等待 hostFree 恢复到该值（经验值 3400，偏保守）。
     * 口径说明：整卡 used 下 embedding 常驻约 3108；**增量**实测 ~1278（Ollama size_vram≈1164），
     * 见 docs/s41-baseline.md 与 S39 三采样（2188→3466→2188 used）。
     */
    private int embeddingFloorMib = 3400;

    /** 归还轮询上限（毫秒）。 */
    private long freeRestoreTimeoutMs = 5_000L;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getEndpoint() { return endpoint; }
    public void setEndpoint(String endpoint) { this.endpoint = endpoint; }
    /** 端口唯一来源：优先从 endpoint 解析；endpoint 无端口时才回落 {@link #port}。 */
    public int getPort() {
        try {
            int parsed = URI.create(endpoint).getPort();
            return parsed > 0 ? parsed : port;
        } catch (Exception e) {
            return port;
        }
    }

    public void setPort(int port) { this.port = port; }
    public int getRequiredMib() { return requiredMib; }
    public void setRequiredMib(int requiredMib) { this.requiredMib = requiredMib; }
    public int getMarginMib() { return marginMib; }
    public void setMarginMib(int marginMib) { this.marginMib = marginMib; }
    public boolean isEvictEmbedding() { return evictEmbedding; }
    public void setEvictEmbedding(boolean evictEmbedding) { this.evictEmbedding = evictEmbedding; }
    public String getPythonPath() { return pythonPath; }
    public void setPythonPath(String pythonPath) { this.pythonPath = pythonPath; }
    public String getCudnnDir() { return cudnnDir; }
    public void setCudnnDir(String cudnnDir) { this.cudnnDir = cudnnDir; }
    public String getCudnnDefaultDir() { return cudnnDefaultDir; }
    public void setCudnnDefaultDir(String cudnnDefaultDir) { this.cudnnDefaultDir = cudnnDefaultDir; }
    public String getScriptPath() { return scriptPath; }
    public void setScriptPath(String scriptPath) { this.scriptPath = scriptPath; }
    public long getIdleMs() { return idleMs; }
    public void setIdleMs(long idleMs) { this.idleMs = idleMs; }
    public long getStarvationMs() { return starvationMs; }
    public void setStarvationMs(long starvationMs) { this.starvationMs = starvationMs; }
    public long getLeaseMaxMs() { return leaseMaxMs; }
    public void setLeaseMaxMs(long leaseMaxMs) { this.leaseMaxMs = leaseMaxMs; }
    public int getLeaseMaxPages() { return leaseMaxPages; }
    public void setLeaseMaxPages(int leaseMaxPages) { this.leaseMaxPages = leaseMaxPages; }
    public long getPendingTimeoutMs() { return pendingTimeoutMs; }
    public void setPendingTimeoutMs(long pendingTimeoutMs) { this.pendingTimeoutMs = pendingTimeoutMs; }
    public int getPageRetries() { return pageRetries; }
    public void setPageRetries(int pageRetries) { this.pageRetries = pageRetries; }
    public int getPageTimeoutMs() { return pageTimeoutMs; }
    public void setPageTimeoutMs(int pageTimeoutMs) { this.pageTimeoutMs = pageTimeoutMs; }
    public int getHealthTimeoutMs() { return healthTimeoutMs; }
    public void setHealthTimeoutMs(int healthTimeoutMs) { this.healthTimeoutMs = healthTimeoutMs; }
    public int getStartupTimeoutMs() { return startupTimeoutMs; }
    public void setStartupTimeoutMs(int startupTimeoutMs) { this.startupTimeoutMs = startupTimeoutMs; }
    public int getEmbeddingFloorMib() { return embeddingFloorMib; }
    public void setEmbeddingFloorMib(int embeddingFloorMib) { this.embeddingFloorMib = embeddingFloorMib; }
    public long getFreeRestoreTimeoutMs() { return freeRestoreTimeoutMs; }
    public void setFreeRestoreTimeoutMs(long freeRestoreTimeoutMs) { this.freeRestoreTimeoutMs = freeRestoreTimeoutMs; }
}