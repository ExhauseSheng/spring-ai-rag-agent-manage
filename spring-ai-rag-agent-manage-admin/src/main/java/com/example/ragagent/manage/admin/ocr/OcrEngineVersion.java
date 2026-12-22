package com.example.ragagent.manage.admin.ocr;

/**
 * OCR 引擎版本（代码常量，禁止查库/查文件）。
 *
 * <p>S39 幂等键 = {@code doc_id}（同一文档内容不可变）；引擎升级后的重识别走显式入口，
 * 用本常量与文档上记录的 {@code ocr_engine} 比较，避免键随环境漂移。</p>
 */
public final class OcrEngineVersion {

    /**
     * 当前引擎实现版本：PaddleOCR GPU + <b>文本框按行聚类重建 GFM 表</b>（非 PP-StructureV3）。
     * 将来换表格实现必须改这个串，否则旧文档不会被重识别。
     */
    public static final String CURRENT = "paddle-gpu-3.3.1-tblcluster-v1";

    private OcrEngineVersion() {
    }
}