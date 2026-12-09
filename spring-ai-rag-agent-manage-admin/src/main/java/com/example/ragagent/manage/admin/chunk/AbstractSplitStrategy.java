package com.example.ragagent.manage.admin.chunk;

import java.util.ArrayList;
import java.util.List;

import org.springframework.ai.transformer.splitter.TextSplitter;

/**
 * 4 个分段策略的公共骨架（技术报告 §3.5：均继承 Spring AI TextSplitter）。
 *
 * <p>职责划分：本类只管"span 产出 + 重叠回填 + 长度硬顶"三件通用事，
 * 各策略只实现自己的切分规则（分隔符链/固定步进/空行/标题分组）。</p>
 *
 * <p>三条全局不变量（验收口径的代码化）：
 * <ul>
 *   <li>任何分段长度 ≤ targetLength（保住功能设计 4.3"编辑 ≤2000 字"永远可编辑）</li>
 *   <li>重叠按参数生效且不因长度硬顶而产生重复死循环（start 单调递增保护）</li>
 *   <li>纯空白分段丢弃——空文档/超短文档产出 0 或 1 段，属预期</li>
 * </ul></p>
 */
public abstract class AbstractSplitStrategy extends TextSplitter implements SplitStrategy {

    /** 分隔符优先级链（技术报告 §3.5 RECURSIVE 行）：空行 → 换行 → 句末标点 → 空格 */
    protected static final String[] SEPARATORS = {"\n\n", "\n", "。！？", " "};

    /**
     * Spring AI TextSplitter 契约入口（官方 splitText 抽象方法）。
     * 无结构信息场景（纯字符串）走默认参数；业务主路径是 {@link #split(ParsedDocument, SplitParams)}。
     */
    @Override
    protected List<String> splitText(String text) {
        return split(new ParsedDocument(text, List.of()), SplitParams.defaults())
                .stream()
                .map(SplitChunk::content)
                .toList();
    }

    /**
     * 语义 span 批量产出：对连续 span 统一加重叠 + 长度硬顶。
     *
     * @param text    全文（取 substring）
     * @param spans   连续/近连续的 [start,end) 列表（产出方保证每个 span ≤ cap）
     * @param overlap 重叠字数
     * @param cap     分段长度硬顶（= targetLength）
     */
    protected List<SplitChunk> emitWithOverlap(String text, List<int[]> spans, int overlap, int cap) {
        List<SplitChunk> out = new ArrayList<>(spans.size());
        int prevStart = -1;
        for (int i = 0; i < spans.size(); i++) {
            int s = spans.get(i)[0];
            int e = spans.get(i)[1];
            if (i > 0 && overlap > 0) {
                // 向前吃 overlap 字与上一段重叠；+1 保证 start 严格递增（防 overlap ≥ 段长时死循环/倒退）
                s = Math.max(s - overlap, prevStart + 1);
            }
            // 长度硬顶：任何情况下分段 ≤ cap
            s = Math.max(s, e - cap);
            s = Math.max(s, 0);
            if (e <= s) {
                continue;
            }
            String content = text.substring(s, e);
            if (content.isBlank()) {
                continue; // 纯空白段丢弃（空文档 → 0 段）
            }
            out.add(new SplitChunk(content, s));
            prevStart = s;
        }
        return out;
    }

    /**
     * 固定长度窗口（FIXED 策略主路径 / 超长段落与超长标题组的二次切分回落）。
     * 窗口自身已按 step=target-overlap 错位，即直接携带重叠，不再过 emitWithOverlap。
     */
    protected List<SplitChunk> emitWindows(String text, int from, int to, int target, int overlap) {
        List<SplitChunk> out = new ArrayList<>();
        int step = Math.max(1, target - overlap); // overlap < target 已由 SplitParams 断言，步进 ≥1
        int s = from;
        while (s < to) {
            int e = Math.min(s + target, to);
            String content = text.substring(s, e);
            if (!content.isBlank()) {
                out.add(new SplitChunk(content, s));
            }
            if (e >= to) {
                break;
            }
            s += step;
        }
        return out;
    }

    /** 空/纯空白文档快速短路：0 分段（解析成功但无内容，前端展示空态文案）。 */
    protected boolean isEmpty(ParsedDocument doc) {
        return doc.getFullText() == null || doc.getFullText().isBlank();
    }
}
