package com.example.ragagent.manage.admin.chunk;

import java.util.List;

/**
 * 分段策略统一接口（技术报告 §3.5：4 个自研类均继承 Spring AI TextSplitter）。
 *
 * <p>实现类同时继承 {@code org.springframework.ai.transformer.splitter.TextSplitter}
 * 以复用官方抽象（splitText 契约），本接口补充结构化输入能力：
 * 普通策略读 fullText，HEADING 策略读 sections。</p>
 *
 * <p>输出 {@link SplitChunk} 携带分段在全文中的起始偏移，
 * 由工厂统一回填 sourceRef（章节/页码），策略本身不关心来源展示。</p>
 */
public interface SplitStrategy {

    /**
     * 切分结构化文档。
     *
     * @param doc    解析产物（fullText + sections）
     * @param params 已通过 {@link SplitParams#of} 断言的合法参数
     * @return 分段列表；空文档返回空列表（解析成功但 0 分段，属预期，无 OCR 限制）
     */
    List<SplitChunk> split(ParsedDocument doc, SplitParams params);
}
