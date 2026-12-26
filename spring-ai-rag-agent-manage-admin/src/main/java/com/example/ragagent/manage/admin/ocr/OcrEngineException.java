package com.example.ragagent.manage.admin.ocr;

/**
 * OCR 识别失败（网络/非 200/响应不可解析/故障注入）；由调用方按页级重试处理。
 *
 * <p><b>retryable</b>（批 3-A-B1）：网络/超时/5xx/429 可重试；远端 4xx（除 429，如 401/403/400
 * 配置错误）重试没有意义，调用方见 {@code false} 立即停止页级重试。</p>
 */
public class OcrEngineException extends RuntimeException {

    private final boolean retryable;

    public OcrEngineException(String message) {
        this(message, true, null);
    }

    public OcrEngineException(String message, Throwable cause) {
        this(message, true, cause);
    }

    public OcrEngineException(String message, boolean retryable) {
        this(message, retryable, null);
    }

    public OcrEngineException(String message, boolean retryable, Throwable cause) {
        super(message, cause);
        this.retryable = retryable;
    }

    public boolean isRetryable() {
        return retryable;
    }
}