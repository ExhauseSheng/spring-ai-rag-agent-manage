package com.example.ragagent.manage.admin.chunk;

import java.util.List;

import org.springframework.stereotype.Component;

/**
 * 策略二：固定长度（功能设计 4.2）。
 *
 * <p>每 targetLength 字切一刀，相邻段重叠 overlap 字——
 * 步进 = targetLength - overlap，窗口直接携带重叠（验收口径：
 * "每段 ≤ 目标长度，重叠与配置一致"，故不走 emitWithOverlap 的二次回填）。</p>
 */
@Component
public class FixedLengthSplitter extends AbstractSplitStrategy {

    @Override
    public List<SplitChunk> split(ParsedDocument doc, SplitParams params) {
        if (isEmpty(doc)) {
            return List.of();
        }
        String text = doc.getFullText();
        return emitWindows(text, 0, text.length(), params.targetLength(), params.overlap());
    }
}
