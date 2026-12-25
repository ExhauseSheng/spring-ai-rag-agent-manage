package com.example.ragagent.manage.admin.ocr;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.example.ragagent.manage.admin.ocr.entity.DocumentOcrPage;

/**
 * 断点续跑的纯决策逻辑（不碰 DB/网络，便于单测）：
 * <ul>
 *   <li><b>复用</b>：已落库且 content_hash 与本次页图相同 → 直接复用，不调侧车；</li>
 *   <li><b>起点</b>：第一个“没有可复用结果”的页（缺口优先）。无缺口时等价于
 *       卡里的 max(page_no)+1；缺口优先是为了避免“第 8 页失败、9–12 已成功”时
 *       从 13 开始而永久跳过失败页。</li>
 *   <li><b>缺失</b>：最终没有结果的页 = PARTIAL 的失败页清单。</li>
 * </ul>
 */
public final class OcrResumePlanner {

    private OcrResumePlanner() {
    }

    public static Map<Integer, DocumentOcrPage> byPage(List<DocumentOcrPage> rows) {
        Map<Integer, DocumentOcrPage> map = new LinkedHashMap<>();
        if (rows != null) {
            for (DocumentOcrPage row : rows) {
                if (row != null && row.getPageNo() != null) {
                    map.put(row.getPageNo(), row);
                }
            }
        }
        return map;
    }

    /** 同一页重跑判等：行存在且 hash 完全相同才复用。 */
    public static boolean isReusable(DocumentOcrPage row, String hash) {
        return row != null && hash != null
                && hash.equals(row.getContentHash())
                && row.getText() != null;
    }

    /**
     * 第一个需要调侧车的页在 {@code pageNos} 中的下标；全部可复用返回 {@code pageNos.size()}。
     */
    public static int firstPendingIndex(List<Integer> pageNos, Set<Integer> reusablePages) {
        for (int i = 0; i < pageNos.size(); i++) {
            if (!reusablePages.contains(pageNos.get(i))) {
                return i;
            }
        }
        return pageNos.size();
    }

    /** 按页序返回缺失页（期望页 - 已有结果页）。 */
    public static List<Integer> missingPages(List<Integer> expectedPages, Set<Integer> presentPages) {
        List<Integer> missing = new ArrayList<>();
        for (Integer pageNo : expectedPages) {
            if (!presentPages.contains(pageNo)) {
                missing.add(pageNo);
            }
        }
        return missing;
    }
}