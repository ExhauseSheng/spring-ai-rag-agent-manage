package com.example.ragagent.manage.admin.ocr;

import java.util.List;
import java.util.Map;

import com.example.ragagent.manage.admin.ocr.OcrPageClassifier.PageQuality;

/**
 * OCR 触发决策（S39 / A1）。
 *
 * @param needOcr   是否需要 OCR
 * @param pages     需要 OCR 的页码（1 起）；整档 OCR 时为 1..totalPages
 * @param totalPages 文档总页数（图片=1）
 * @param reason    决策原因（日志/诊断）
 * @param pageQuality 页级判定（A1）：文字页直取、噪声页送 OCR，并决定文字层能否当
 *                    保真复核的标准答案。旧 4 参构造保留 → 空 Map（无页级信息）。
 */
public record OcrDecision(boolean needOcr, List<Integer> pages, int totalPages, String reason,
                          Map<Integer, PageQuality> pageQuality) {

    public OcrDecision {
        pages = pages == null ? List.of() : List.copyOf(pages);
        pageQuality = pageQuality == null ? Map.of() : Map.copyOf(pageQuality);
    }

    public OcrDecision(boolean needOcr, List<Integer> pages, int totalPages, String reason) {
        this(needOcr, pages, totalPages, reason, Map.of());
    }

    /** 某质量档的页数。 */
    public int count(PageQuality quality) {
        int n = 0;
        for (PageQuality q : pageQuality.values()) {
            if (q == quality) {
                n++;
            }
        }
        return n;
    }

    /**
     * 结构化日志字段（§8 固定字段名，接 Prometheus 时直接映射）：
     * {@code totalPages= clearTextPages= noisyPages= scanPages= ocrPages= skippedPages=}。
     */
    public String logFields() {
        int skipped = Math.max(0, totalPages - pages.size());
        return "totalPages=" + totalPages
                + " clearTextPages=" + count(PageQuality.CLEAR_TEXT)
                + " noisyPages=" + count(PageQuality.NOISY_TEXT)
                + " scanPages=" + count(PageQuality.NO_TEXT)
                + " ocrPages=" + pages.size()
                + " skippedPages=" + skipped;
    }
}