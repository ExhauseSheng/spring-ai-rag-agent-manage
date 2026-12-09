package com.example.ragagent.manage.admin.chunk;

import java.util.List;

/**
 * 解析管线的结构化输出（技术报告 §3.4 步骤②→③ 的中间产物）。
 *
 * <p>fullText 是全文纯文本（供 RECURSIVE/FIXED/PARAGRAPH 三种策略整体切分）；
 * sections 是带来源信息的结构化分节（供 HEADING 策略按标题切分，
 * 也用于给任意策略产出的分段回填 sourceRef——页码/章节）。</p>
 *
 * <p>每个 section 携带其在 fullText 中的 [startOffset, endOffset)，
 * 分段切完后按起始偏移二分定位来源，避免重复扫描。</p>
 */
public class ParsedDocument {

    /** 标题链节点（解析器维护的活动标题栈元素）。 */
    public record Heading(int level, String title) {
    }

    /**
     * 结构化分节：一段连续正文 + 其归属的标题链 + 可选页码。
     *
     * @param headingChain 从根到叶的活动标题（无标题则为空列表）
     * @param page         页码（pdf 逐页提取时设置，其它格式为 null）
     * @param text         本节正文（不含标题行本身，标题在 chain 中）
     */
    public record Section(List<Heading> headingChain, Integer page, String text,
                          int startOffset, int endOffset) {

        /**
         * 来源位置展示值（功能设计 4.3"来源位置"列）：
         * 章节标题链优先，其次页码，都没有则 null（前端显示 "-"）。
         */
        public String sourceRef() {
            if (headingChain != null && !headingChain.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (Heading h : headingChain) {
                    if (sb.length() > 0) {
                        sb.append(" > ");
                    }
                    sb.append(h.title());
                }
                return sb.toString();
            }
            if (page != null) {
                return "第" + page + "页";
            }
            return null;
        }
    }

    private final String fullText;
    private final List<Section> sections;

    public ParsedDocument(String fullText, List<Section> sections) {
        this.fullText = fullText == null ? "" : fullText;
        this.sections = sections == null ? List.of() : List.copyOf(sections);
    }

    public String getFullText() {
        return fullText;
    }

    public List<Section> getSections() {
        return sections;
    }

    /**
     * 按分段起始偏移定位所属 section（二分；落在 section 间隙（分隔空行）
     * 时归属前一节）。找不到返回 null（sourceRef 置 null）。
     */
    public Section locate(int offset) {
        int lo = 0;
        int hi = sections.size() - 1;
        Section best = null;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            Section s = sections.get(mid);
            if (s.startOffset() <= offset) {
                best = s;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return best;
    }
}
