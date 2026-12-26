package com.example.ragagent.manage.admin.ocr;

/**
 * {@code app.ocr.mode=off} 的占位引擎（批 3-A A3）：保留运维一键关停能力。
 *
 * <p>OCR 关闭时上传入口已按 {@link OcrProperties#isEnabled()} 返回 400，正常不会到达这里；
 * 若被误调用，按<b>不可重试</b>失败，绝不静默产出假数据。</p>
 */
public class OcrDisabledEngine implements OcrEngine {

    @Override
    public String name() {
        return "off";
    }

    @Override
    public OcrPageResult recognize(OcrPageRequest request) {
        throw new OcrEngineException("OCR 已关闭（app.ocr.mode=off）", false);
    }
}