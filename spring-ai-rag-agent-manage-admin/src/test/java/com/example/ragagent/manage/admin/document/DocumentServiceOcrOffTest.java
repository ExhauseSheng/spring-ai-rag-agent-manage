package com.example.ragagent.manage.admin.document;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import com.example.ragagent.manage.admin.chunk.VectorSyncService;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.document.parse.ParseTaskService;
import com.example.ragagent.manage.admin.knowledge.KnowledgeBaseMapper;
import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;
import com.example.ragagent.manage.admin.ocr.OcrDecision;
import com.example.ragagent.manage.admin.ocr.OcrDecisionService;
import com.example.ragagent.manage.admin.ocr.OcrPageClassifier;
import com.example.ragagent.manage.admin.ocr.OcrProperties;
import com.example.ragagent.manage.admin.ocr.OcrTaskService;
import com.example.ragagent.manage.admin.storage.StorageService;
import com.example.ragagent.manage.admin.user.UserMapper;

/**
 * 批 3-A A3：{@code mode=off} 必须保住运维「一键关掉 OCR」能力——
 * 扫描件上传按既有文案 400 拒绝，而不是逐个文档失败。
 *
 * <p>A1 §9.5 / §13 第 4 条：噪声页（NOISY_TEXT）也会被 off 拒绝，但文案必须区分出来，
 * 否则用户不知道该改识别模式。</p>
 */
class DocumentServiceOcrOffTest {

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private record Harness(DocumentService service, OcrDecisionService decisionService) {
    }

    @SuppressWarnings("unchecked")
    private static Harness harness(OcrProperties.Mode engineMode) {
        DocumentMapper documentMapper = mock(DocumentMapper.class);
        DocumentChunkMapper chunkMapper = mock(DocumentChunkMapper.class);
        KnowledgeBaseMapper kbMapper = mock(KnowledgeBaseMapper.class);
        UserMapper userMapper = mock(UserMapper.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        StorageService storageService = mock(StorageService.class);
        ParseTaskService parseTaskService = mock(ParseTaskService.class);
        VectorSyncService vectorSyncService = mock(VectorSyncService.class);
        OcrDecisionService decisionService = mock(OcrDecisionService.class);
        OcrTaskService ocrTaskService = mock(OcrTaskService.class);

        OcrProperties props = new OcrProperties();
        props.setMode(engineMode);

        DocumentService service = new DocumentService(
                documentMapper, chunkMapper, kbMapper, userMapper, jdbc, storageService,
                parseTaskService, vectorSyncService, decisionService, ocrTaskService, props,
                new com.example.ragagent.manage.admin.table.NoopTableIngestHook());

        when(kbMapper.selectById(1L)).thenReturn(new KnowledgeBase());
        // 同库去重查询：无重复
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());
        return new Harness(service, decisionService);
    }

    @Test
    void offModeRejectsScannedUploadWithExistingMessage() {
        SecurityContextHolder.getContext().setAuthentication(
                new TestingAuthenticationToken(1L, null));
        Harness h = harness(OcrProperties.Mode.OFF);

        byte[] bytes = "fake-image".getBytes(StandardCharsets.UTF_8);
        when(h.decisionService().decide(eq("png"), any(byte[].class), eq("auto")))
                .thenReturn(new OcrDecision(true, List.of(1), 1, "no text layer"));
        MockMultipartFile file = new MockMultipartFile(
                "files", "scan.png", "image/png", bytes);

        assertThatThrownBy(() -> h.service().upload(
                1L, List.of(file), "RECURSIVE_SEPARATOR", 500, 50, 2, "auto"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("OCR 未启用，暂不支持扫描件/图片上传：scan.png");
    }

    @Test
    void offModeRejectsNoisyTextPageWithDistinguishingMessage() {
        SecurityContextHolder.getContext().setAuthentication(
                new TestingAuthenticationToken(1L, null));
        Harness h = harness(OcrProperties.Mode.OFF);

        byte[] bytes = "fake-pdf".getBytes(StandardCharsets.UTF_8);
        when(h.decisionService().decide(eq("pdf"), any(byte[].class), eq("off")))
                .thenReturn(new OcrDecision(true, List.of(2), 3, "mixed-scan-pages",
                        Map.of(1, OcrPageClassifier.PageQuality.CLEAR_TEXT,
                                2, OcrPageClassifier.PageQuality.NOISY_TEXT,
                                3, OcrPageClassifier.PageQuality.NO_TEXT)));
        MockMultipartFile file = new MockMultipartFile(
                "files", "scan.pdf", "application/pdf", bytes);

        assertThatThrownBy(() -> h.service().upload(
                1L, List.of(file), "RECURSIVE_SEPARATOR", 500, 50, 2, "off"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("第 2 页文本层不可信")
                .hasMessageContaining("自动/强制识别")
                .hasMessageContaining("scan.pdf");
    }
}