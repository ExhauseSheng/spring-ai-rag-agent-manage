package com.example.ragagent.manage.admin.ocr;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Java 内置 fake OCR（批 3-A）：零 GPU / 零联网 / 零端口 / 零文件 IO。
 *
 * <p><b>确定性</b>：同一输入永远同一输出；内容只随 {@code pageNo} 变化，不用随机数/时间戳。
 * 供本地调试与断网单测使用。<b>默认 mode=vision（本批适配器未接入 ⇒ 启动失败）</b>；
 * 生产用 remote（必须配 endpoint，缺失即失败），不存在"悄悄用 fake 出假数据"的路径。</p>
 */
public class OcrFakeEngine implements OcrEngine {

    /** 仅测试用故障注入：这些页号抛异常（验证页级重试/断点续跑）。 */
    private final Set<Integer> failPages;

    public OcrFakeEngine() {
        this(Set.of());
    }

    public OcrFakeEngine(Set<Integer> failPages) {
        this.failPages = failPages == null ? Set.of() : Set.copyOf(new LinkedHashSet<>(failPages));
    }

    @Override
    public String name() {
        return "fake";
    }

    @Override
    public OcrPageResult recognize(OcrPageRequest request) {
        int pageNo = request.pageNo();
        if (failPages.contains(pageNo)) {
            throw new OcrEngineException("fake OCR 注入失败：page=" + pageNo);
        }
        // B2：第 1 页带两行小表格，其余页纯段落——让 GFM is_table 的真/假两条路径都被覆盖
        //（原实现每页都有表格，会把"非表格"路径全掩盖）。输出仍只随 pageNo 变化。
        String markdown = "## 第 " + pageNo + " 页\n"
                + "\n"
                + "（fake OCR）识别样本文本 page-" + pageNo + "。\n";
        if (pageNo == 1) {
            markdown += "\n"
                    + "| 列A | 列B |\n"
                    + "| --- | --- |\n"
                    + "| A-1 | B-1 |\n";
        }
        return new OcrPageResult(pageNo, markdown, 0L);
    }
}