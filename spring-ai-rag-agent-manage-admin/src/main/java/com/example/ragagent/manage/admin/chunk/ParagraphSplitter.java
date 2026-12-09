package com.example.ragagent.manage.admin.chunk;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

/**
 * 策略三：按段落（功能设计 4.2）。
 *
 * <p>以空行为界分段（验收口径："空行边界正确"）；
 * 超过 targetLength（最大段长）的段落回落固定长度二次切分
 * （技术报告 §3.5 PARAGRAPH 行："空行边界，超长回落固定长度"）。</p>
 *
 * <p>本策略不使用 overlap 参数（设计上仅暴露"最大段长"一个参数），
 * 二次切分窗口不叠加重叠，保持段落切分的确定性。</p>
 */
@Component
public class ParagraphSplitter extends AbstractSplitStrategy {

    @Override
    public List<SplitChunk> split(ParsedDocument doc, SplitParams params) {
        if (isEmpty(doc)) {
            return List.of();
        }
        String text = doc.getFullText();
        int maxLen = params.targetLength();

        List<int[]> paragraphs = splitByBlankLines(text);
        List<SplitChunk> out = new ArrayList<>();
        for (int[] p : paragraphs) {
            int start = p[0];
            int end = p[1];
            if (end - start <= maxLen) {
                String content = text.substring(start, end);
                if (!content.isBlank()) {
                    out.add(new SplitChunk(content, start));
                }
            } else {
                // 超长段落：回落固定长度二次切分（不带重叠，见类注释）
                out.addAll(emitWindows(text, start, end, maxLen, 0));
            }
        }
        return out;
    }

    /** 按空行（含 \r\n\n、连续空行）切分，分隔空行不计入任何段落内容。 */
    private List<int[]> splitByBlankLines(String text) {
        List<int[]> out = new ArrayList<>();
        int len = text.length();
        int paraStart = 0;
        int i = 0;
        while (i < len) {
            if (text.charAt(i) == '\n') {
                // 探测空行：本行为换行且下一行也是换行（兼容 \r）
                int j = i;
                int nlCount = 0;
                while (j < len && (text.charAt(j) == '\r' || text.charAt(j) == '\n')) {
                    if (text.charAt(j) == '\n') {
                        nlCount++;
                    }
                    j++;
                }
                if (nlCount >= 2) {
                    // [paraStart, i) 为一个段落（不含空行分隔符）
                    if (i > paraStart) {
                        out.add(new int[] {paraStart, i});
                    }
                    paraStart = j; // 跳过整段空行
                    i = j;
                    continue;
                }
            }
            i++;
        }
        if (len > paraStart) {
            out.add(new int[] {paraStart, len});
        }
        return out;
    }
}
