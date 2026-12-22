package com.example.ragagent.manage.admin.ocr;

import java.util.List;

/**
 * OCR 触发决策（S39）。
 *
 * @param needOcr   是否需要 OCR
 * @param pages     需要 OCR 的页码（1 起）；整档 OCR 时为 1..totalPages
 * @param totalPages 文档总页数（图片=1）
 * @param reason    决策原因（日志/诊断）
 */
public record OcrDecision(boolean needOcr, List<Integer> pages, int totalPages, String reason) {

    public OcrDecision {
        pages = pages == null ? List.of() : List.copyOf(pages);
    }
}