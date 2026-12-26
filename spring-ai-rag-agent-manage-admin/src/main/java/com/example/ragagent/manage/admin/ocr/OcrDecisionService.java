package com.example.ragagent.manage.admin.ocr;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.example.ragagent.manage.admin.ocr.OcrPageClassifier.PageQuality;
import com.example.ragagent.manage.admin.ocr.OcrPageClassifier.PageStat;
import com.example.ragagent.manage.admin.ocr.OcrPageClassifier.PageSummary;

/**
 * 判断上传文件是否需要 OCR（S39 §1 / A1 §2）。
 *
 * <p>图片扩展名 → 必 OCR；PDF 逐页抽文本层后交给 {@link OcrPageClassifier} 分类：
 * {@code CLEAR_TEXT} 页直取文字层（不调云 OCR），{@code NO_TEXT}/{@code NOISY_TEXT} 页送 OCR。
 * 缺文本页占比超过 {@code app.ocr.decision.whole-document-ratio}（默认 1.0 = 不升级）才整档 OCR。
 * `force` = 整档 OCR；`off` 由上传层在命中 needOcr 时拒绝（不生成 0 chunk 空文档）。</p>
 *
 * <p>判定策略版本只进日志（{@link #POLICY}），<b>绝不</b>进 {@code ocr_engine} 指纹——
 * 指纹变化会让 {@code enqueue} 清空页缓存、等于全量重跑 OCR。</p>
 */
@Component
public class OcrDecisionService {

    private static final Logger log = LoggerFactory.getLogger(OcrDecisionService.class);

    /** 判定策略版本（只进日志；上传入口与 OCR 任务共用同一个口径）。 */
    public static final String POLICY = "textlayer-first-v2";

    private static final Set<String> IMAGE_EXT =
            Set.of("png", "jpg", "jpeg", "tif", "tiff", "bmp", "webp");

    private final OcrProperties props;

    public OcrDecisionService(OcrProperties props) {
        this.props = props;
    }

    public OcrDecision decide(String ext, byte[] bytes, String mode) {
        String e = ext == null ? "" : ext.toLowerCase();
        boolean force = "force".equalsIgnoreCase(mode);
        if (IMAGE_EXT.contains(e)) {
            return new OcrDecision(true, List.of(1), 1, "image",
                    Map.of(1, PageQuality.NO_TEXT));
        }
        if (!"pdf".equals(e)) {
            return new OcrDecision(false, List.of(), 0, "not-ocr-format", Map.of());
        }
        OcrProperties.Decision cfg = props.getDecision();
        List<PageSummary> summaries;
        try {
            summaries = OcrPageClassifier.extractPdf(bytes, cfg);
        } catch (OcrPageClassifier.BudgetExceededException budget) {
            // 预算护栏：超限不 OCR（也不 400），交既有解析链路；WARN 带实际字符数便于调阈值
            log.warn("event=ocr_decision_budget kind={} chars={} limit={} action=text-layer-parse",
                    budget.kind(), budget.chars(), budget.limit());
            return new OcrDecision(false, List.of(), 0,
                    "pdf-text-budget-exceeded:" + budget.kind() + "=" + budget.chars()
                            + "/" + budget.limit(),
                    Map.of());
        } catch (Exception ex) {
            // 损坏 PDF 交给既有解析链路落 FAILED（不在此处吞成“无需 OCR”，也不送云 OCR 白花钱）
            return new OcrDecision(false, List.of(), 0, "pdf-parse-error:" + ex.getMessage(),
                    Map.of());
        }
        int total = summaries.size();
        Map<Integer, PageStat> stats = OcrPageClassifier.analyze(summaries, cfg);
        Map<Integer, PageQuality> quality = new LinkedHashMap<>();
        List<Integer> needPages = new ArrayList<>();
        for (PageStat stat : stats.values()) {
            quality.put(stat.pageNo(), stat.quality());
            if (stat.quality() != PageQuality.CLEAR_TEXT) {
                needPages.add(stat.pageNo());
            }
        }
        List<Integer> suspiciousShort = OcrPageClassifier.suspiciousShort(stats);
        log.debug("event=ocr_page_class mode={} policy={} {}{}", mode, POLICY,
                quality, suspiciousShort.isEmpty() ? "" : " suspShortPages=" + suspiciousShort);
        if (force) {
            return new OcrDecision(true, allPages(total), total, "force", quality);
        }
        if (needPages.isEmpty()) {
            return new OcrDecision(false, List.of(), total, "text-layer-ok", quality);
        }
        boolean whole = needPages.size() > Math.ceil(total * cfg.getWholeDocumentRatio());
        if (whole) {
            return new OcrDecision(true, allPages(total), total,
                    "scan(" + needPages.size() + "/" + total + ")", quality);
        }
        return new OcrDecision(true, needPages, total, "mixed-scan-pages", quality);
    }

    public static boolean isImage(String ext) {
        return ext != null && IMAGE_EXT.contains(ext.toLowerCase());
    }

    /** 测试/回退用：从字节流判断（避免调用方重复拼 InputStream）。 */
    OcrDecision decideStream(String ext, ByteArrayInputStream bytes, String mode) {
        return decide(ext, bytes.readAllBytes(), mode);
    }

    private static List<Integer> allPages(int total) {
        List<Integer> all = new ArrayList<>(total);
        for (int p = 1; p <= total; p++) {
            all.add(p);
        }
        return all;
    }
}