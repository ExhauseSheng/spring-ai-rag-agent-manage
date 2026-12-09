package com.example.ragagent.manage.admin.chunk;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

/**
 * 策略四：按标题层级（功能设计 4.2）。
 *
 * <p>消费解析器产出的标题树（sections 的 headingChain）：
 * 按"切分到几级标题"（headingLevel）把连续分节聚合为组——
 * 阈值内的标题开启新组，更深标题与正文归入当前组。
 * 每组产出一个分段，标题链写入段首作为上下文
 * （功能设计 4.2"标题作为该段上下文"），sourceRef 由偏移定位回填为标题链
 * （验收口径："分段能对应章节，来源位置显示正确"）。</p>
 *
 * <p>无标题结构的文档（纯 txt 无 # 行 / pdf 未提取到标题）→
 * 整篇作为一个组，超长时回落固定长度二次切分，保证不丢内容且 ≤ 上限。</p>
 */
@Component
public class HeadingSplitter extends AbstractSplitStrategy {

    @Override
    public List<SplitChunk> split(ParsedDocument doc, SplitParams params) {
        if (isEmpty(doc)) {
            return List.of();
        }
        List<ParsedDocument.Section> sections = doc.getSections();
        if (sections.isEmpty()) {
            // 无结构信息：整篇兜底（二次切分保证 ≤ 上限）
            String text = doc.getFullText();
            return emitWindows(text, 0, text.length(), params.targetLength(), 0);
        }

        int level = params.headingLevel();

        // 按层级阈值聚合分节为组：组边界 = 阈值内标题变化处
        record Group(List<ParsedDocument.Section> sections, List<ParsedDocument.Heading> chain) {
        }
        List<Group> groups = new ArrayList<>();
        List<ParsedDocument.Section> current = new ArrayList<>();
        List<ParsedDocument.Heading> currentChain = List.of();
        for (ParsedDocument.Section s : sections) {
            List<ParsedDocument.Heading> chain = s.headingChain();
            boolean newGroup = !current.isEmpty()
                    && !chain.isEmpty()
                    && chain.size() <= level
                    && !sameHead(chain, currentChain, level);
            if (newGroup) {
                groups.add(new Group(List.copyOf(current), currentChain));
                current = new ArrayList<>();
            }
            current.add(s);
            if (chain.size() <= level) {
                currentChain = chain;
            }
        }
        if (!current.isEmpty()) {
            groups.add(new Group(List.copyOf(current), currentChain));
        }

        List<SplitChunk> out = new ArrayList<>();
        for (Group g : groups) {
            int start = g.sections().get(0).startOffset();
            // 组正文 = 各节正文拼接（更深层级标题的正文也归入本组）
            StringBuilder body = new StringBuilder();
            for (ParsedDocument.Section s : g.sections()) {
                if (body.length() > 0) {
                    body.append("\n\n");
                }
                body.append(s.text());
            }
            // 标题链显式写入段首作为上下文（标题文本本身不在 section.text 中）
            String content = withHeadingContext(g.chain(), body.toString());
            if (content.length() <= params.targetLength()) {
                if (!content.isBlank()) {
                    out.add(new SplitChunk(content, start));
                }
            } else {
                // 超长组：对组内容二次切分，每片统一记组起点（同组来源一致）
                out.addAll(splitOversizedGroup(start, content, params.targetLength()));
            }
        }
        return out;
    }

    /** 组标题链写入段首（有链才加；正文与链之间空行分隔）。 */
    private String withHeadingContext(List<ParsedDocument.Heading> chain, String body) {
        if (chain.isEmpty()) {
            return body;
        }
        StringBuilder sb = new StringBuilder();
        for (ParsedDocument.Heading h : chain) {
            if (sb.length() > 0) {
                sb.append(" > ");
            }
            sb.append(h.title());
        }
        return sb + "\n\n" + body;
    }

    /** 超长组二次切分：在组内容上开固定窗口（不带重叠，保证每片 ≤ cap 且含标题上下文）。 */
    private List<SplitChunk> splitOversizedGroup(int groupStart, String groupContent, int cap) {
        List<SplitChunk> out = new ArrayList<>();
        for (SplitChunk w : emitWindows(groupContent, 0, groupContent.length(), cap, 0)) {
            out.add(new SplitChunk(w.content(), groupStart));
        }
        return out;
    }

    /** 两组链在 level 阈值内是否同头（决定是否属于同一章节组）。 */
    private boolean sameHead(List<ParsedDocument.Heading> a, List<ParsedDocument.Heading> b, int level) {
        return key(a, level).equals(key(b, level));
    }

    /** 链在阈值内的标题序列化 key（只取 level 以内的层级）。 */
    private String key(List<ParsedDocument.Heading> chain, int level) {
        StringBuilder sb = new StringBuilder();
        for (ParsedDocument.Heading h : chain) {
            if (h.level() > level) {
                break;
            }
            if (sb.length() > 0) {
                sb.append('|');
            }
            sb.append(h.title());
        }
        return sb.toString();
    }
}
