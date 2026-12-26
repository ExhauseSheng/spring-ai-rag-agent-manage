package com.example.ragagent.manage.admin.ocr;

/**
 * OCR 引擎版本（代码常量，禁止查库/查文件）。
 *
 * <p>S39 幂等键 = {@code doc_id}（同一文档内容不可变）；换引擎/换串时旧文档需要显式 force
 * 重识别（当前代码没有自动版本比对，见 3-C 回执的已知取舍）。常量只描述<b>引擎族</b>，
 * 厂商/模型名是配置项，绝不焊进指纹（否则换模型后常量会再次撒谎）。</p>
 */
public final class OcrEngineVersion {

    /** 当前真实引擎族：OpenAI 兼容视觉大模型 OCR（厂商/模型由 app.ocr.vision.* 配置）。 */
    public static final String CURRENT = "vision-openai-ocr-v1";

    /** fake 产出独立指纹：保证 fake 文本永远不会被当成真实视觉产出复用。 */
    public static final String FAKE = "fake-v1";

    /** 按运行模式取指纹（fake 独立；remote/vision 用真实引擎串；off 不产生 OCR 产出）。 */
    public static String forMode(OcrProperties.Mode mode) {
        return mode == OcrProperties.Mode.FAKE ? FAKE : CURRENT;
    }

    private OcrEngineVersion() {
    }
}