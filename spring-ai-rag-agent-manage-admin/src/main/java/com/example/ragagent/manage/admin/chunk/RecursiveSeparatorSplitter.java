package com.example.ragagent.manage.admin.chunk;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

/**
 * 策略一：递归分隔符（默认，功能设计 4.2）。
 *
 * <p>实现要点（技术报告 §3.5）：分隔符优先级链 \n\n → \n → 。！？ → 空格，
 * 尽量在语义边界切断，不在句子中间切。带重叠。</p>
 *
 * <p>算法：区间按当前级分隔符切成原子块 → 贪心合并原子块至 ≤ budget
 * → 单个原子块自身超长则对其降级到下一级分隔符递归 → 四级都切不动的
 * （无任何分隔符的超长串）按固定窗口兜底，保证产出恒 ≤ targetLength。</p>
 */
@Component
public class RecursiveSeparatorSplitter extends AbstractSplitStrategy {

    @Override
    public List<SplitChunk> split(ParsedDocument doc, SplitParams params) {
        if (isEmpty(doc)) {
            return List.of();
        }
        String text = doc.getFullText();
        int cap = params.targetLength();
        // 合并预算 = cap - overlap：给重叠回填预留空间，硬顶后最终段长恰好 ≤ cap
        int mergeBudget = Math.max(1, cap - params.overlap());
        List<int[]> spans = splitBySeparators(text, 0, text.length(), mergeBudget, 0);
        return emitWithOverlap(text, spans, params.overlap(), cap);
    }

    /**
     * 递归切分为连续 span（无缝覆盖 [from,to)，每个 span ≤ budget 或为待降级的超长原子块）。
     *
     * @param sepIdx 当前分隔符层级（0=\n\n，逐级降到 3=空格，≥4 兜底硬切）
     */
    private List<int[]> splitBySeparators(String text, int from, int to, int budget, int sepIdx) {
        if (to - from <= budget) {
            List<int[]> one = new ArrayList<>(1);
            one.add(new int[] {from, to});
            return one;
        }
        if (sepIdx >= SEPARATORS.length) {
            return fixedWindows(from, to, budget);
        }
        String sep = SEPARATORS[sepIdx];
        // 切原子块：分隔符保留在前一块尾部，拼回原文无损
        List<int[]> atoms = new ArrayList<>();
        int cursor = from;
        int idx;
        while ((idx = text.indexOf(sep, cursor)) >= 0 && idx < to) {
            int end = idx + sep.length();
            if (end > to) {
                break; // 分隔符跨越递归边界，剩余交由兜底处理
            }
            atoms.add(new int[] {cursor, end});
            cursor = end;
        }
        if (cursor < to) {
            atoms.add(new int[] {cursor, to});
        }
        if (atoms.size() <= 1) {
            // 本级分隔符在区间内不存在 → 降级下一级
            return splitBySeparators(text, from, to, budget, sepIdx + 1);
        }

        List<int[]> spans = new ArrayList<>();
        int start = atoms.get(0)[0];
        int end = atoms.get(0)[1];
        for (int i = 1; i < atoms.size(); i++) {
            int[] atom = atoms.get(i);
            if (atom[1] - start <= budget) {
                end = atom[1]; // 放得下 → 并入当前 span
            } else {
                // 收口当前 span（可能只是首个超长原子块 → 递归降级细分）
                emitOrRecurse(text, spans, start, end, budget, sepIdx);
                start = atom[0];
                end = atom[1];
            }
        }
        if (end > start) {
            emitOrRecurse(text, spans, start, end, budget, sepIdx);
        }
        return spans;
    }

    /** span ≤ budget 直接收编；超长（单个原子块）降级到下一级分隔符递归细分。 */
    private void emitOrRecurse(String text, List<int[]> spans, int start, int end, int budget, int sepIdx) {
        if (end <= start) {
            return;
        }
        if (end - start <= budget) {
            spans.add(new int[] {start, end});
        } else {
            spans.addAll(splitBySeparators(text, start, end, budget, sepIdx + 1));
        }
    }

    /** 四级分隔符都切不动时的固定窗口兜底（非重叠，重叠由 emitWithOverlap 统一回填）。 */
    private List<int[]> fixedWindows(int from, int to, int budget) {
        List<int[]> out = new ArrayList<>();
        for (int s = from; s < to; s += budget) {
            out.add(new int[] {s, Math.min(s + budget, to)});
        }
        return out;
    }
}
