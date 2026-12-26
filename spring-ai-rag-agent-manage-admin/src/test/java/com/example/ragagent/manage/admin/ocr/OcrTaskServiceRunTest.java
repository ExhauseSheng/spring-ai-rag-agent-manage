package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ragagent.manage.admin.chunk.ParsedDocument;
import com.example.ragagent.manage.admin.document.DocumentMapper;
import com.example.ragagent.manage.admin.document.entity.KbDocument;
import com.example.ragagent.manage.admin.document.parse.ParseTaskService;
import com.example.ragagent.manage.admin.ocr.entity.DocumentOcrPage;
import com.example.ragagent.manage.admin.storage.StorageService;

/**
 * 3-B 补测：直接驱动 {@link OcrTaskService#run} 的识别主循环（不涉及已删除的租约/侧车）。
 *
 * <p>补的缺口：删 {@code OcrTaskServiceNoGpuLeaseTest} 时把两条与租约无关的守护带走了 ——
 * ① 主循环（渲染页 → ocrWithRetry → upsert → syncProgress）无任何测试驱动；
 * ② {@code ocrWithRetry} 的「不可重试立即停」分支失去守护。这里只补这两条。</p>
 *
 * <p>A1 §9.4 续补：只渲染/只识别决策页、needOcr=false 回退文字层（不再 FAILED）、
 * 噪声页不得拿文字层当保真标准答案、陈旧页行清理。</p>
 */
class OcrTaskServiceRunTest {

    private static final long DOC_ID = 77L;
    private static final String LONG_TEXT = "这是一段足够长的正文，用于通过保真长度检查。";

    /** 零网络零 GPU 的 stub 引擎；按页注入结果/失败。 */
    private static final class StubEngine implements OcrEngine {
        private final AtomicInteger calls = new AtomicInteger();
        private final java.util.Map<Integer, OcrPageResult> results;
        private final java.util.Map<Integer, RuntimeException> failures;

        private StubEngine(OcrPageResult result, RuntimeException failure) {
            this(result == null ? java.util.Map.of() : java.util.Map.of(result.pageNo(), result),
                    failure == null ? java.util.Map.of() : java.util.Map.of(1, failure));
        }

        private StubEngine(java.util.Map<Integer, OcrPageResult> results,
                           java.util.Map<Integer, RuntimeException> failures) {
            this.results = results;
            this.failures = failures;
        }

        @Override
        public String name() {
            return "stub";
        }

        @Override
        public OcrPageResult recognize(OcrPageRequest request) {
            calls.incrementAndGet();
            RuntimeException failure = failures.get(request.pageNo());
            if (failure != null) {
                throw failure;
            }
            return results.get(request.pageNo());
        }

        int calls() {
            return calls.get();
        }
    }

    private record Fixture(OcrTaskService service, StubEngine engine,
                           DocumentOcrPageMapper pageMapper, OcrStateWriter stateWriter,
                           ParseTaskService parseTaskService, OcrPageRenderer renderer) {
    }

    private static Fixture fixture(StubEngine engine) throws Exception {
        return fixture(engine, List.of(1));
    }

    private static Fixture fixture(StubEngine engine, List<Integer> pages) throws Exception {
        return fixtureWithQuality(engine, "png", new byte[] {1, 2, 3}, pages, Map.of());
    }

    /**
     * @param quality 决策给出的页级质量（A1）：只有 CLEAR_TEXT 页才允许拿文字层做保真对照
     */
    private static Fixture fixtureWithQuality(StubEngine engine, String ext, byte[] docBytes,
                                              List<Integer> pages,
                                              Map<Integer, OcrPageClassifier.PageQuality> quality)
            throws Exception {
        return fixtureWithDecision(engine, ext, docBytes,
                new OcrDecision(true, pages, pages.size(), "scan", quality));
    }

    private static Fixture fixtureWithDecision(StubEngine engine, String ext, byte[] docBytes,
                                               OcrDecision decision) throws Exception {
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        DocumentOcrPageMapper pageMapper = mock(DocumentOcrPageMapper.class);
        StorageService storageService = mock(StorageService.class);
        OcrStateWriter stateWriter = mock(OcrStateWriter.class);
        OcrDecisionService decisionService = mock(OcrDecisionService.class);
        OcrPageRenderer renderer = mock(OcrPageRenderer.class);
        OcrMarkdownMerger merger = mock(OcrMarkdownMerger.class);
        ParseTaskService parseTaskService = mock(ParseTaskService.class);

        OcrTaskService service = new OcrTaskService(
                documentMapper, pageMapper, storageService, stateWriter, decisionService,
                renderer, engine, merger, parseTaskService, new OcrProperties(),
                mock(ThreadPoolTaskExecutor.class), passthroughTxTemplate());

        KbDocument doc = new KbDocument();
        doc.setId(DOC_ID);
        doc.setExt(ext);
        doc.setStoredPath("/scan.png");
        doc.setStatus("PARSING");
        doc.setOcrStatus("PENDING");
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc);
        when(storageService.load("/scan.png")).thenReturn(new ByteArrayInputStream(docBytes));
        when(decisionService.decide(eq(ext), any(byte[].class), eq("auto"))).thenReturn(decision);
        List<Integer> pages = decision.pages();
        List<OcrPageRenderer.PageImage> images = pages.stream()
                .map(page -> new OcrPageRenderer.PageImage(page, new byte[] {9}))
                .toList();
        when(renderer.render(eq(ext), any(byte[].class), eq(pages), anyDouble()))
                .thenReturn(images);
        when(pageMapper.selectByDoc(DOC_ID)).thenReturn(List.of());
        when(stateWriter.markRunning(eq(DOC_ID), anyInt())).thenReturn(true);
        when(stateWriter.syncProgress(DOC_ID)).thenReturn(true);
        when(stateWriter.markNoOcrNeeded(DOC_ID)).thenReturn(true);
        when(stateWriter.refreshDoneFromPages(DOC_ID)).thenReturn(true);
        when(pageMapper.upsert(any())).thenReturn(1);
        when(merger.assemble(eq(ext), any(byte[].class), eq(pages.size()), eq(pages), any()))
                .thenReturn(new ParsedDocument("ocr text", List.of()));
        return new Fixture(service, engine, pageMapper, stateWriter, parseTaskService, renderer);
    }

    /** A4：本类只驱动 run()，事务边界用「立即执行回调」的直通模板，不涉及真实提交。 */
    @SuppressWarnings("unchecked")
    private static TransactionTemplate passthroughTxTemplate() {
        TransactionTemplate txTemplate = mock(TransactionTemplate.class);
        TransactionStatus status = mock(TransactionStatus.class);
        when(txTemplate.execute(any(TransactionCallback.class))).thenAnswer(inv -> {
            TransactionCallback<Object> callback = inv.getArgument(0);
            return callback.doInTransaction(status);
        });
        return txTemplate;
    }

    private static void invokeRun(OcrTaskService service) throws Exception {
        Method run = OcrTaskService.class.getDeclaredMethod("run", Long.class);
        run.setAccessible(true);
        run.invoke(service, DOC_ID);
    }

    private static byte[] pdfWithText(String line) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 700);
                cs.showText(line);
                cs.endText();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    private static DocumentOcrPage row(int pageNo, String hash) {
        DocumentOcrPage row = new DocumentOcrPage();
        row.setDocId(DOC_ID);
        row.setPageNo(pageNo);
        row.setText("cached");
        row.setMarkdown("cached");
        row.setContentHash(hash);
        return row;
    }

    @Test
    void runDrivesSinglePageThroughRecognizeUpsertAndProgress() throws Exception {
        StubEngine engine = new StubEngine(
                new OcrPageResult(1, "## 第 1 页\n\n这是一段足够长的正文，用于通过保真长度检查。", 1L), null);
        Fixture f = fixture(engine);

        invokeRun(f.service());

        assertThat(engine.calls()).as("1 页 → recognize 恰好 1 次").isEqualTo(1);
        verify(f.pageMapper(), times(1)).upsert(any());
        verify(f.stateWriter(), atLeastOnce()).syncProgress(DOC_ID);
        verify(f.stateWriter()).markRunning(DOC_ID, 1);
        // 全 OK：成功分支仍传 null（保持“成功=无话可说”）
        verify(f.parseTaskService()).indexParsed(eq(DOC_ID), any(), eq("SUCCESS"), isNull());
    }

    @Test
    void onlyDecidedPagesAreRenderedAndRecognized() throws Exception {
        // §9.4：决策 pages=[2] 时第 1 页既不许渲染也不许识别（防“看起来跳过、其实全跑”）
        StubEngine engine = new StubEngine(new OcrPageResult(2, LONG_TEXT, 1L), null);
        Fixture f = fixture(engine, List.of(2));

        invokeRun(f.service());

        verify(f.renderer()).render(eq("png"), any(byte[].class), eq(List.of(2)), anyDouble());
        assertThat(engine.calls()).as("只有第 2 页被识别").isEqualTo(1);
        verify(f.pageMapper(), times(1)).upsert(argThat(row -> row.getPageNo() == 2));
    }

    @Test
    void noOcrDecisionFallsBackToTextLayerParseInsteadOfFailing() throws Exception {
        // A1-c：force 上传后进程重启 → 计划丢失 → auto 判定无需 OCR。今天直接 FAILED，
        // 现在必须回退文字层解析（不渲染、不调引擎、不 markFailed）。
        StubEngine engine = new StubEngine(java.util.Map.of(), java.util.Map.of());
        Fixture f = fixtureWithDecision(engine, "png", new byte[] {1, 2, 3},
                new OcrDecision(false, List.of(), 3, "text-layer-ok"));

        invokeRun(f.service());

        verify(f.stateWriter()).markNoOcrNeeded(DOC_ID);
        verify(f.parseTaskService()).submit(DOC_ID);
        verify(f.renderer(), never()).render(any(), any(), any(), anyDouble());
        verify(f.stateWriter(), never()).markFailed(any(), any());
        verify(f.pageMapper(), never()).upsert(any());
        verify(f.parseTaskService(), never()).indexParsed(any(), any(), any(), any());
        assertThat(engine.calls()).isZero();
    }

    @Test
    void noisyPageNeverUsesItsTextLayerAsFidelityGroundTruth() throws Exception {
        // §5：NOISY_TEXT 页的文字层不是标准答案，放宽 → 不许产出 NUMBER_MISSING
        byte[] pdf = pdfWithText("Amount 12345 Date 2026-12-26 Invoice 98765");
        StubEngine engine = new StubEngine(new OcrPageResult(
                1, "Amount 100 Date 2026-12-27 Invoice 98766", 1L), null);
        Fixture f = fixtureWithQuality(engine, "pdf", pdf, List.of(1),
                Map.of(1, OcrPageClassifier.PageQuality.NOISY_TEXT));

        invokeRun(f.service());

        verify(f.parseTaskService()).indexParsed(eq(DOC_ID), any(), eq("SUCCESS"), isNull());
    }

    @Test
    void clearTextPageStillUsesItsTextLayerAsFidelityGroundTruth() throws Exception {
        // force/文字页场景保留最大价值：CLEAR_TEXT 页继续与文字层对照
        byte[] pdf = pdfWithText("Amount 12345 Date 2026-12-26 Invoice 98765");
        StubEngine engine = new StubEngine(new OcrPageResult(
                1, "Amount 100 Date 2026-12-27 Invoice 98766", 1L), null);
        Fixture f = fixtureWithQuality(engine, "pdf", pdf, List.of(1),
                Map.of(1, OcrPageClassifier.PageQuality.CLEAR_TEXT));

        invokeRun(f.service());

        verify(f.parseTaskService()).indexParsed(eq(DOC_ID), any(), eq("SUCCESS"),
                eq("fidelity-review: p1:NUMBER_MISSING"));
    }

    @Test
    void stalePageRowsOutsideDecisionAreDeletedBeforeResume() throws Exception {
        // A1-a 之后 force→auto 会让 done>total（行数派生），必须先删不在本次 pages 内的旧行
        StubEngine engine = new StubEngine(new OcrPageResult(2, LONG_TEXT, 1L), null);
        Fixture f = fixtureWithQuality(engine, "png", new byte[] {1, 2, 3}, List.of(2),
                Map.of(2, OcrPageClassifier.PageQuality.NO_TEXT));
        when(f.pageMapper().selectByDoc(DOC_ID)).thenReturn(List.of(row(1, "old"), row(2, "old")));

        invokeRun(f.service());

        verify(f.pageMapper()).deleteByDocNotInPages(DOC_ID, List.of(2));
        verify(f.stateWriter()).refreshDoneFromPages(DOC_ID);
        assertThat(engine.calls()).isEqualTo(1);
    }

    @Test
    void visionNeedsReviewCarriesPrefixInSameUpdateAndOcrStatusStaysSuccess() throws Exception {
        // 输出 < 20 字 → EMPTY → needs-review；默认 block=false → ocr_status 仍 SUCCESS
        StubEngine engine = new StubEngine(new OcrPageResult(1, "短", 1L), null);
        Fixture f = fixture(engine);

        invokeRun(f.service());

        verify(f.parseTaskService()).indexParsed(
                eq(DOC_ID), any(), eq("SUCCESS"), eq("fidelity-review: p1:EMPTY"));
    }

    @Test
    void partialPageFailureAndNeedsReviewBothTravelInSameUpdate() throws Exception {
        // 第 1 页 EMPTY(needs-review)，第 2 页不可重试失败 → PARTIAL + 两条信息一起带下去
        StubEngine engine = new StubEngine(
                java.util.Map.of(1, new OcrPageResult(1, "短", 1L)),
                java.util.Map.of(2, new OcrEngineException("bad auth", false)));
        Fixture f = fixture(engine, List.of(1, 2));

        invokeRun(f.service());

        verify(f.parseTaskService()).indexParsed(eq(DOC_ID), any(), eq("PARTIAL"),
                eq("部分页识别失败：第 [2] 页；fidelity-review: p1:EMPTY"));
    }

    @Test
    void nonRetryableFailureStopsPageRetryAfterOneCall() throws Exception {
        StubEngine engine = new StubEngine(null, new OcrEngineException("bad auth", false));
        Fixture f = fixture(engine);

        invokeRun(f.service());

        // 默认 pageRetries=3；不可重试必须立即停 → 恰好 1 次，而不是 3 次
        assertThat(engine.calls()).isEqualTo(1);
        verify(f.pageMapper(), times(0)).upsert(any());
    }

    @Test
    void cachedPageStillGoesThroughFidelityReviewOnResume() throws Exception {
        // P2-a：第 2 页命中缓存也必须复核；否则上次的 LOW_QUALITY 会在本次 SUCCESS+null 中消失
        StubEngine engine = new StubEngine(
                new OcrPageResult(1, "第一页正文足够长，用于通过保真长度检查。", 1L), null);
        Fixture f = fixture(engine, List.of(1, 2));
        String placeholderText = "⌷⌷⌷⌷⌷⌷⌷⌷⌷⌷缓存页正文包含大量占位符";
        DocumentOcrPage cached = new DocumentOcrPage();
        cached.setDocId(DOC_ID);
        cached.setPageNo(2);
        cached.setText(placeholderText);
        cached.setMarkdown(placeholderText);
        cached.setContentHash(OcrPageHash.sha256Hex(new byte[] {9}));
        when(f.pageMapper().selectByDoc(DOC_ID)).thenReturn(List.of(cached));

        invokeRun(f.service());

        assertThat(engine.calls()).as("第 2 页命中缓存 → 不再调引擎").isEqualTo(1);
        verify(f.parseTaskService()).indexParsed(eq(DOC_ID), any(), eq("SUCCESS"),
                eq("fidelity-review: p2:LOW_QUALITY"));
    }
}