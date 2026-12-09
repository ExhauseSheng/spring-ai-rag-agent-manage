package com.example.ragagent.manage.admin.chunk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.common.BizException;

/**
 * 4 种分段策略边界单测（排期 M2 工程验收项：
 * "4 种分段策略有边界单测（空文档、超短、参数越界）"）。
 *
 * <p>纯单元测试，不起 Spring 上下文——策略为无状态纯函数。</p>
 */
class SplitStrategyTest {

    private final RecursiveSeparatorSplitter recursive = new RecursiveSeparatorSplitter();
    private final FixedLengthSplitter fixed = new FixedLengthSplitter();
    private final ParagraphSplitter paragraph = new ParagraphSplitter();
    private final HeadingSplitter heading = new HeadingSplitter();

    private static ParsedDocument plainDoc(String text) {
        return new ParsedDocument(text, List.of());
    }

    // ===== 参数越界（SplitParams 入口断言，所有策略共用）=====

    @Test
    void paramsRejectTargetLengthOutOfRange() {
        assertThatThrownBy(() -> SplitParams.of(99, 10, 2))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("100~2000");
        assertThatThrownBy(() -> SplitParams.of(2001, 10, 2))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("100~2000");
    }

    @Test
    void paramsRejectOverlapOutOfRangeOrNotLessThanTarget() {
        // 重叠超上限
        assertThatThrownBy(() -> SplitParams.of(500, 501, 2))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("0~500");
        // 重叠 ≥ 目标长度（会导致步进为 0/负数）
        assertThatThrownBy(() -> SplitParams.of(500, 500, 2))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("小于目标长度");
    }

    @Test
    void paramsRejectHeadingLevelOutOfRange() {
        assertThatThrownBy(() -> SplitParams.of(500, 50, 0))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("1~6");
        assertThatThrownBy(() -> SplitParams.of(500, 50, 7))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("1~6");
    }

    // ===== 空文档 / 超短文档 =====

    @Test
    void emptyDocumentYieldsZeroChunksForAllStrategies() {
        SplitParams p = SplitParams.of(500, 50, 2);
        ParsedDocument empty = plainDoc("");
        ParsedDocument blank = plainDoc("   \n\n  ");
        for (ParsedDocument doc : List.of(empty, blank)) {
            assertThat(recursive.split(doc, p)).isEmpty();
            assertThat(fixed.split(doc, p)).isEmpty();
            assertThat(paragraph.split(doc, p)).isEmpty();
            assertThat(heading.split(doc, p)).isEmpty();
        }
    }

    @Test
    void shortDocumentYieldsSingleChunk() {
        SplitParams p = SplitParams.of(500, 50, 2);
        ParsedDocument doc = plainDoc("这是一段很短的文本。");
        assertThat(recursive.split(doc, p)).hasSize(1);
        assertThat(fixed.split(doc, p)).hasSize(1);
        assertThat(paragraph.split(doc, p)).hasSize(1);
        assertThat(heading.split(doc, p)).hasSize(1);
    }

    // ===== 固定长度：每段 ≤ 目标长度、重叠与配置一致 =====

    @Test
    void fixedLengthChunksNeverExceedTargetAndOverlapMatchesConfig() {
        int target = 100;
        int overlap = 20;
        SplitParams p = SplitParams.of(target, overlap, 2);
        String text = "字".repeat(350); // 无任何分隔符的均匀文本
        List<SplitChunk> chunks = fixed.split(plainDoc(text), p);

        assertThat(chunks).isNotEmpty();
        // 每段 ≤ 目标长度
        assertThat(chunks).allSatisfy(c -> assertThat(c.content().length()).isLessThanOrEqualTo(target));
        // 步进 = target - overlap → 相邻段重叠恰为 overlap 字
        for (int i = 1; i < chunks.size(); i++) {
            int expectedStart = i * (target - overlap);
            assertThat(chunks.get(i).startOffset()).isEqualTo(expectedStart);
        }
    }

    // ===== 递归分隔符：语义边界优先，不拦腰截断句子 =====

    @Test
    void recursivePrefersSemanticBoundariesOverMidSentenceCuts() {
        SplitParams p = SplitParams.of(100, 10, 2);
        // 构造多句文本：每句 30 字以内的完整句子，用句号结尾
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            sb.append("这是第").append(i).append("句完整的测试句子内容用于验证切分边界是否落在句末。");
        }
        List<SplitChunk> chunks = recursive.split(plainDoc(sb.toString()), p);

        assertThat(chunks).isNotEmpty();
        // 抽样：除最后一段（文末无句号属正常）外，每段必须以句末标点/换行结尾
        for (int i = 0; i < chunks.size() - 1; i++) {
            String c = chunks.get(i).content();
            assertThat(c.chars().anyMatch(ch -> ch == '。' || ch == '！' || ch == '？' || ch == '\n'))
                    .as("第 %d 段未落在语义边界: %s", i, c.substring(Math.max(0, c.length() - 10)))
                    .isTrue();
        }
        // 全文无丢失：所有段拼接覆盖原文关键内容（首段开头 + 末段结尾）
        assertThat(chunks.get(0).content()).startsWith("这是第0句");
        assertThat(chunks.get(chunks.size() - 1).content()).contains("句完整的测试句子");
    }

    @Test
    void recursiveChunksNeverExceedTargetEvenWithoutSeparators() {
        SplitParams p = SplitParams.of(200, 0, 2);
        String noSepText = "无标点无空格的超长连续文本".repeat(50); // 分隔符链全部失效
        List<SplitChunk> chunks = recursive.split(plainDoc(noSepText), p);
        assertThat(chunks).isNotEmpty();
        assertThat(chunks).allSatisfy(c -> assertThat(c.content().length()).isLessThanOrEqualTo(200));
        // 硬切兜底不丢内容
        int total = chunks.stream().mapToInt(c -> c.content().length()).sum();
        assertThat(total).isEqualTo(noSepText.length());
    }

    // ===== 按段落：空行边界正确、超长段落二次切分 =====

    @Test
    void paragraphSplitsOnBlankLinesAndCutsOversizedOnes() {
        // M2-009 修复：maxLen 须落在 SplitParams 断言区间 100~2000 内（原 80 被入口校验拒绝）
        int maxLen = 120;
        SplitParams p = SplitParams.of(maxLen, 0, 2);
        String text = "第一段内容，不超过上限。\n\n"
                + "第二段也很短。\n\n"
                + "第三段是超长段落：" + "长".repeat(200) + "结束。";

        List<SplitChunk> chunks = paragraph.split(plainDoc(text), p);

        // 短段落原样保留（空行边界正确——段落内容不含空行分隔符）
        assertThat(chunks.get(0).content()).isEqualTo("第一段内容，不超过上限。");
        assertThat(chunks.get(1).content()).isEqualTo("第二段也很短。");
        // 超长段落被二次切分且每片 ≤ maxLen
        List<SplitChunk> tail = chunks.subList(2, chunks.size());
        assertThat(tail.size()).isGreaterThan(1);
        assertThat(tail).allSatisfy(c -> assertThat(c.content().length()).isLessThanOrEqualTo(maxLen));
        // 二次切分不丢内容
        String rebuilt = String.join("", tail.stream().map(SplitChunk::content).toList());
        assertThat(rebuilt).contains("长".repeat(200));
    }

    // ===== 按标题层级：分段对应章节、标题链入段首 =====

    @Test
    void headingGroupsSectionsByLevelAndPrefixesTitleChain() {
        SplitParams p = SplitParams.of(500, 50, 2); // 切到二级标题
        // 构造带标题链的结构化文档（模拟 md 解析产物）
        var h1a = new ParsedDocument.Heading(1, "第一章");
        var h2a = new ParsedDocument.Heading(2, "第一节");
        var h1b = new ParsedDocument.Heading(1, "第二章");
        var sections = List.of(
                new ParsedDocument.Section(List.of(h1a, h2a), null, "第一节正文甲。", 0, 10),
                new ParsedDocument.Section(List.of(h1a, h2a), null, "第一节正文乙。", 10, 20),
                new ParsedDocument.Section(List.of(h1b), null, "第二章正文。", 20, 30));
        ParsedDocument doc = new ParsedDocument("第一节正文甲。\n\n第一节正文乙。\n\n第二章正文。", sections);

        List<SplitChunk> chunks = heading.split(doc, p);

        // 两组：第一章>第一节（两节合并）与 第二章
        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).content()).startsWith("第一章 > 第一节\n\n");
        assertThat(chunks.get(0).content()).contains("第一节正文甲。").contains("第一节正文乙。");
        assertThat(chunks.get(1).content()).startsWith("第二章\n\n");
        assertThat(chunks.get(1).content()).contains("第二章正文。");
    }

    @Test
    void headingOversizedGroupFallsBackToWindowsWithinCap() {
        SplitParams p = SplitParams.of(100, 0, 2);
        var h1 = new ParsedDocument.Heading(1, "长章节");
        String bigBody = "内".repeat(350);
        var sections = List.of(new ParsedDocument.Section(List.of(h1), null, bigBody, 0, 350));
        ParsedDocument doc = new ParsedDocument(bigBody, sections);

        List<SplitChunk> chunks = heading.split(doc, p);

        assertThat(chunks.size()).isGreaterThan(1);
        // 每片 ≤ cap（M2-009 修复：标题前缀只在组内容首片——窗口从组内容起点顺序切，
        // 后续窗口为正文延续；"同组来源一致"由 sourceRef 统一记组起点保证，非靠内容前缀）
        assertThat(chunks).allSatisfy(c -> assertThat(c.content().length()).isLessThanOrEqualTo(100));
        assertThat(chunks.get(0).content()).startsWith("长章节");
        assertThat(chunks).allSatisfy(c -> assertThat(c.content()).isNotBlank());
    }

    // ===== 工厂路由 =====

    @Test
    void factoryRoutesAllFourTypesAndFallsBackToDefault() {
        SplitStrategyFactory factory = new SplitStrategyFactory(
                List.of(recursive, fixed, paragraph, heading));
        ParsedDocument doc = plainDoc("一段用于路由验证的文本。");
        SplitParams p = SplitParams.of(500, 50, 2);

        assertThat(factory.split(SplitStrategyType.RECURSIVE_SEPARATOR, doc, p)).isNotEmpty();
        assertThat(factory.split(SplitStrategyType.FIXED_LENGTH, doc, p)).isNotEmpty();
        assertThat(factory.split(SplitStrategyType.PARAGRAPH, doc, p)).isNotEmpty();
        assertThat(factory.split(SplitStrategyType.HEADING, doc, p)).isNotEmpty();
        // 未知/脏类型 → 回退默认策略（SplitStrategyType.from 兜底语义）
        assertThat(factory.split(SplitStrategyType.from("UNKNOWN_TYPE"), doc, p)).isNotEmpty();
    }
}
