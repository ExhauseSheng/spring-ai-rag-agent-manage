package com.example.ragagent.manage.admin.ocr;

/**
 * OCR 引擎抽象（批 3-A）：内部最小契约，只承诺「页号 + markdown + 耗时」。
 *
 * <p>实现：{@link OcrFakeEngine}（本地调试，零 GPU/零联网/零端口）、
 * {@link OcrRemoteEngine}（企业内网 HTTP OCR）。不做逐字坐标/版面框——RAG 只需要文本，
 * 将来要高亮定位再扩字段。</p>
 */
public interface OcrEngine {

    /** 引擎名：{@code fake} / {@code remote}（日志与启动校验用）。 */
    String name();

    /**
     * 单页同步识别。
     *
     * @throws OcrEngineException 识别失败（网络/非 200/响应不可解析/注入故障），
     *                            调用方按既有页级重试语义处理。
     */
    OcrPageResult recognize(OcrPageRequest request);
}