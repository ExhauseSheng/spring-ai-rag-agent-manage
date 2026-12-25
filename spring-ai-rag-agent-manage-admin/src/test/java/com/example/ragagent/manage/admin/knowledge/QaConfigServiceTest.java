package com.example.ragagent.manage.admin.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.mockito.ArgumentCaptor;

import com.example.ragagent.manage.admin.audit.AuditLogService;
import com.example.ragagent.manage.admin.audit.entity.AuditLog;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.gpu.EmbeddingEvictor;
import com.example.ragagent.manage.admin.gpu.GpuBudgetGuard;
import com.example.ragagent.manage.admin.gpu.GpuProbeSource;
import com.example.ragagent.manage.admin.gpu.GpuProperties;
import com.example.ragagent.manage.admin.gpu.GpuSnapshot;
import com.example.ragagent.manage.admin.knowledge.dto.QaConfigUpdateRequest;
import com.example.ragagent.manage.admin.knowledge.dto.QaConfigView;
import com.example.ragagent.manage.admin.knowledge.entity.KbQaConfig;
import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;
import com.example.ragagent.manage.admin.user.UserMapper;

/**
 * 问答配置边界单测（M3 工程验收配套：拒答强制开、TopN/阈值越界被拒）。
 * 纯 Mockito，不起 Spring 上下文。
 */
class QaConfigServiceTest {

    private static final Long KB_ID = 1L;

    private KbQaConfigMapper configMapper;
    private KnowledgeBaseMapper kbMapper;
    private UserMapper userMapper;
    private JdbcTemplate jdbc;
    private AuditLogService auditLogService;
    private QaConfigService service;

    @BeforeEach
    void setUp() {
        configMapper = mock(KbQaConfigMapper.class);
        kbMapper = mock(KnowledgeBaseMapper.class);
        userMapper = mock(UserMapper.class);
        jdbc = mock(JdbcTemplate.class);
        auditLogService = mock(AuditLogService.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any())).thenReturn(120);

        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                1L, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        when(kbMapper.selectById(KB_ID)).thenReturn(new KnowledgeBase());
        when(configMapper.selectById(KB_ID)).thenReturn(null); // 无配置行（懒创建）

        com.example.ragagent.manage.admin.retrieval.RetrievalProperties policyProps =
                new com.example.ragagent.manage.admin.retrieval.RetrievalProperties();
        com.example.ragagent.manage.admin.retrieval.RetrievalPolicyResolver resolver =
                new com.example.ragagent.manage.admin.retrieval.RetrievalPolicyResolver(configMapper, policyProps);
        // 本类既有用例不关心显卡：默认 gpu.enabled=false（回滚语义，不产生新 warning）
        GpuProperties gpuProps = new GpuProperties();
        gpuProps.setEnabled(false);
        service = new QaConfigService(configMapper, kbMapper, userMapper, jdbc, resolver,
                guard(gpuProps, GpuSnapshot.unknown()), auditLogService);
    }

    private static GpuBudgetGuard guard(GpuProperties gpuProps, GpuSnapshot snapshot) {
        GpuProbeSource probe = new GpuProbeSource() {
            @Override
            public GpuSnapshot snapshot() {
                return snapshot;
            }

            @Override
            public void refreshAsync() {
            }
        };
        return new GpuBudgetGuard(gpuProps, probe, mock(EmbeddingEvictor.class));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private static QaConfigUpdateRequest req(String prompt, Integer topN, Double threshold,
                                             Boolean citation, Boolean refusal) {
        return new QaConfigUpdateRequest(prompt, topN, threshold, citation, refusal);
    }

    @Test
    void refusalSwitchCannotBeTurnedOff() {
        // 已拍板决策 2：拒答强制开——curl/前端传 false 一律 400
        assertThatThrownBy(() -> service.update(KB_ID, req("提示词", 5, 0.5, true, false)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("拒答开关强制开启");
    }

    @Test
    void topNAndThresholdBoundsRejected() {
        assertThatThrownBy(() -> service.update(KB_ID, req("p", 0, 0.5, true, null)))
                .isInstanceOf(BizException.class).hasMessageContaining("1~20");
        assertThatThrownBy(() -> service.update(KB_ID, req("p", 21, 0.5, true, null)))
                .isInstanceOf(BizException.class).hasMessageContaining("1~20");
        assertThatThrownBy(() -> service.update(KB_ID, req("p", 5, -0.01, true, null)))
                .isInstanceOf(BizException.class).hasMessageContaining("0~1");
        assertThatThrownBy(() -> service.update(KB_ID, req("p", 5, 1.5, true, null)))
                .isInstanceOf(BizException.class).hasMessageContaining("0~1");
        // 两位小数约定（功能设计 4.5）
        assertThatThrownBy(() -> service.update(KB_ID, req("p", 5, 0.555, true, null)))
                .isInstanceOf(BizException.class).hasMessageContaining("两位小数");
        // 空提示词
        assertThatThrownBy(() -> service.update(KB_ID, req("   ", 5, 0.5, true, null)))
                .isInstanceOf(BizException.class).hasMessageContaining("系统提示词");
    }

    @Test
    void defaultsReturnedWhenNoConfigRow() {
        QaConfigView view = service.get(KB_ID); // 无行 → 内置默认
        assertThat(view.topN()).isEqualTo(5);
        assertThat(view.threshold()).isEqualTo(0.50);
        assertThat(view.citationEnabled()).isTrue();
        assertThat(view.refusalEnabled()).isTrue(); // 强制开
        assertThat(view.defaultSystemPrompt()).isNotBlank();
        assertThat(view.systemPrompt()).isEqualTo(view.defaultSystemPrompt());
    }

    private static QaConfigUpdateRequest policyReq(String mode, Boolean rerank, String preset) {
        return new QaConfigUpdateRequest("提示词", 5, 0.5, true, null, mode, rerank, preset);
    }

    private KbQaConfig captureInserted() {
        org.mockito.ArgumentCaptor<KbQaConfig> captor =
                org.mockito.ArgumentCaptor.forClass(KbQaConfig.class);
        verify(configMapper).insert(captor.capture());
        return captor.getValue();
    }

    @Test
    void presetDocExpandsToVectorPlusRerank() {
        service.update(KB_ID, policyReq(null, null, "doc"));
        KbQaConfig saved = captureInserted();
        assertThat(saved.getRetrievalMode()).isEqualTo("vector");
        assertThat(saved.getRerankEnabled()).isEqualTo(1);
    }

    @Test
    void presetTableExpandsToHybridWithoutRerankWhenEnoughChunks() {
        service.update(KB_ID, policyReq(null, null, "table"));
        KbQaConfig saved = captureInserted();
        assertThat(saved.getRetrievalMode()).isEqualTo("hybrid");
        assertThat(saved.getRerankEnabled()).isEqualTo(0);
    }

    @Test
    void presetTableRejectedWhenChunksBelowMinimum() {
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any())).thenReturn(10);

        assertThatThrownBy(() -> service.update(KB_ID, policyReq(null, null, "table")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("仅 10 个片段")
                .hasMessageContaining("至少 50");
        verify(configMapper, never()).insert(any(KbQaConfig.class));
    }

    @Test
    void changingOnlyOtherFieldsDoesNotRunChunkGate() {
        KbQaConfig existing = new KbQaConfig();
        existing.setKbId(KB_ID);
        existing.setSystemPrompt("旧提示词");
        existing.setTopN(5);
        existing.setSimilarityThreshold(new BigDecimal("0.50"));
        existing.setCitationEnabled(1);
        existing.setRefusalEnabled(1);
        existing.setRetrievalMode("hybrid"); // 老 hybrid 小库
        existing.setRerankEnabled(0);
        when(configMapper.selectById(KB_ID)).thenReturn(existing);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any())).thenReturn(10);

        // 只改提示词/阈值（retrievalMode 未传）→ 不触发体检拦截（片段仅 10 也不报错），
        // 老 hybrid 小库仍可正常保存；mode 保持 hybrid 不被清空。
        service.update(KB_ID, new QaConfigUpdateRequest("新提示词", 5, 0.6, true, null));
        assertThat(existing.getRetrievalMode()).isEqualTo("hybrid");
        assertThat(existing.getRerankEnabled()).isEqualTo(0);
    }

    @Test
    void invalidModeRejectedWith400() {
        assertThatThrownBy(() -> service.update(KB_ID, policyReq("bm25", null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("vector / hybrid");
    }

    @Test
    void customCombinationStoredAsExplicitValues() {
        service.update(KB_ID, policyReq("hybrid", true, "custom"));
        KbQaConfig saved = captureInserted();
        assertThat(saved.getRetrievalMode()).isEqualTo("hybrid");
        assertThat(saved.getRerankEnabled()).isEqualTo(1);
    }

    @Test
    void inheritPresetClearsBothColumns() {
        KbQaConfig existing = new KbQaConfig();
        existing.setKbId(KB_ID);
        existing.setSystemPrompt("旧");
        existing.setTopN(5);
        existing.setSimilarityThreshold(new BigDecimal("0.50"));
        existing.setCitationEnabled(1);
        existing.setRefusalEnabled(1);
        existing.setRetrievalMode("hybrid");
        existing.setRerankEnabled(0);
        when(configMapper.selectById(KB_ID)).thenReturn(existing);

        service.update(KB_ID, policyReq(null, null, "inherit"));

        org.mockito.ArgumentCaptor<KbQaConfig> captor =
                org.mockito.ArgumentCaptor.forClass(KbQaConfig.class);
        verify(configMapper).updateById(captor.capture());
        assertThat(captor.getValue().getRetrievalMode()).isNull();
        assertThat(captor.getValue().getRerankEnabled()).isNull();
    }

    /** 构造一行完整配置（便于校验 preset 推导）。 */
    private KbQaConfig fullRow(String mode, Integer rerank) {
        KbQaConfig row = new KbQaConfig();
        row.setKbId(KB_ID);
        row.setSystemPrompt("提示词");
        row.setTopN(5);
        row.setSimilarityThreshold(new BigDecimal("0.50"));
        row.setCitationEnabled(1);
        row.setRefusalEnabled(1);
        row.setRetrievalMode(mode);
        row.setRerankEnabled(rerank);
        return row;
    }

    @Test
    void presetInheritWhenBothExplicitColumnsNull() {
        when(configMapper.selectById(KB_ID)).thenReturn(fullRow(null, null));
        assertThat(service.get(KB_ID).preset()).isEqualTo("inherit");
    }

    @Test
    void presetDocOnlyFromExplicitVectorPlusRerank() {
        when(configMapper.selectById(KB_ID)).thenReturn(fullRow("vector", 1));
        assertThat(service.get(KB_ID).preset()).isEqualTo("doc");
    }

    @Test
    void presetTableOnlyFromExplicitHybridWithoutRerank() {
        when(configMapper.selectById(KB_ID)).thenReturn(fullRow("hybrid", 0));
        assertThat(service.get(KB_ID).preset()).isEqualTo("table");
    }

    @Test
    void presetCustomWhenOnlyOneColumnExplicit() {
        // 只显式 rerank、mode 仍 NULL：不能按生效值反推成 table（否则保存会固化 mode）
        when(configMapper.selectById(KB_ID)).thenReturn(fullRow(null, 0));
        QaConfigView view = service.get(KB_ID);
        assertThat(view.preset()).isEqualTo("custom");
        assertThat(view.retrievalMode()).isNull();
    }

    @Test
    void rerankEnabledButNoGpuShowsWarningAndEffectiveFalse() {
        // 用户/库配了 rerank=true，但 sidecar 实际跑在 CPU 上 → 拒绝生效，配置视图必须明说
        com.example.ragagent.manage.admin.retrieval.RetrievalProperties policyProps =
                new com.example.ragagent.manage.admin.retrieval.RetrievalProperties();
        policyProps.getRerank().setEnabled(true);
        com.example.ragagent.manage.admin.retrieval.RetrievalPolicyResolver resolver =
                new com.example.ragagent.manage.admin.retrieval.RetrievalPolicyResolver(configMapper, policyProps);
        GpuProperties gpuProps = new GpuProperties();
        QaConfigService svc = new QaConfigService(configMapper, kbMapper, userMapper, jdbc, resolver,
                guard(gpuProps, new GpuSnapshot(true, 1L, true, "cpu", "fp32", true, 4858, null, false, "ok")),
                auditLogService);

        QaConfigView view = svc.get(KB_ID);

        assertThat(view.effectiveRerankEnabled()).isFalse();
        assertThat(view.retrievalWarning()).contains("当前无可用显卡，精排不生效");
    }

    @Test
    void effectiveCarriesRawRowForPolicyResolution() {
        KbQaConfig row = new KbQaConfig();
        row.setKbId(KB_ID);
        row.setTopN(7);
        row.setSimilarityThreshold(new BigDecimal("0.60"));
        row.setRetrievalMode("hybrid");
        row.setRerankEnabled(1);
        when(configMapper.selectById(KB_ID)).thenReturn(row);

        QaConfigService.Effective e = service.effective(KB_ID);

        assertThat(e.topN()).isEqualTo(7);
        assertThat(e.row()).isNotNull();
        assertThat(e.row().getRetrievalMode()).isEqualTo("hybrid");
        assertThat(e.row().getRerankEnabled()).isEqualTo(1);
    }

    @Test
    void effectiveWithNullKbIdIsNullSafe() {
        QaConfigService.Effective e = service.effective((Long) null);

        assertThat(e.topN()).isEqualTo(5);
        assertThat(e.threshold()).isEqualTo(0.50);
        assertThat(e.row()).isNull();
    }

    @Test
    void effectiveFallsBackToDefaultsWithoutRow() {
        QaConfigService.Effective e = service.effective(KB_ID);
        assertThat(e.topN()).isEqualTo(5);
        assertThat(e.threshold()).isEqualTo(0.50);

        KbQaConfig row = new KbQaConfig();
        row.setKbId(KB_ID);
        row.setTopN(12);
        row.setSimilarityThreshold(new BigDecimal("0.75"));
        when(configMapper.selectById(KB_ID)).thenReturn(row);

        QaConfigService.Effective e2 = service.effective(KB_ID);
        assertThat(e2.topN()).isEqualTo(12);
        assertThat(e2.threshold()).isEqualTo(0.75);
    }

    @Test
    void viewExposesQueryRewriteRawAndEffective() {
        KbQaConfig row = fullRow(null, null);
        when(configMapper.selectById(KB_ID)).thenReturn(row);

        QaConfigView inherit = service.get(KB_ID);
        assertThat(inherit.queryRewriteEnabled()).isNull();
        assertThat(inherit.effectiveQueryRewriteEnabled()).isFalse(); // 全局默认关

        row.setQueryRewriteEnabled(1);
        QaConfigView on = service.get(KB_ID);
        assertThat(on.queryRewriteEnabled()).isTrue();
        assertThat(on.effectiveQueryRewriteEnabled()).isTrue();

        row.setQueryRewriteEnabled(0);
        QaConfigView off = service.get(KB_ID);
        assertThat(off.queryRewriteEnabled()).isFalse();
        assertThat(off.effectiveQueryRewriteEnabled()).isFalse();
    }

    @Test
    void updateQueryRewriteOnWritesAuditOldToNew() {
        service.update(KB_ID, new QaConfigUpdateRequest("提示词", 5, 0.5, true, null,
                null, null, "custom", "on"));
        KbQaConfig saved = captureInserted();
        assertThat(saved.getQueryRewriteEnabled()).isEqualTo(1);

        ArgumentCaptor<AuditLog> captor = ArgumentCaptor.forClass(AuditLog.class);
        verify(auditLogService).write(captor.capture());
        AuditLog audit = captor.getValue();
        assertThat(audit.getEventType()).isEqualTo("KB_QA_CONFIG_QUERY_REWRITE_UPDATE");
        assertThat(audit.getTargetType()).isEqualTo("KB_QA_CONFIG");
        assertThat(audit.getTargetIds()).isEqualTo("[" + KB_ID + "]");
        assertThat(audit.getFailDetail()).contains("\"old\":null").contains("\"new\":1");
    }

    @Test
    void presetInheritClearsQueryRewriteAndAudits() {
        KbQaConfig existing = fullRow(null, null);
        existing.setQueryRewriteEnabled(1);
        when(configMapper.selectById(KB_ID)).thenReturn(existing);

        service.update(KB_ID, policyReq(null, null, "inherit"));

        ArgumentCaptor<KbQaConfig> saved = ArgumentCaptor.forClass(KbQaConfig.class);
        verify(configMapper).updateById(saved.capture());
        assertThat(saved.getValue().getQueryRewriteEnabled()).isNull();
        ArgumentCaptor<AuditLog> audit = ArgumentCaptor.forClass(AuditLog.class);
        verify(auditLogService).write(audit.capture());
        assertThat(audit.getValue().getFailDetail()).contains("\"old\":1").contains("\"new\":null");
    }

    @Test
    void unchangedQueryRewriteDoesNotWriteAudit() {
        KbQaConfig existing = fullRow(null, null);
        when(configMapper.selectById(KB_ID)).thenReturn(existing);

        service.update(KB_ID, policyReq(null, null, null));

        verify(auditLogService, never()).write(any(AuditLog.class));
    }
}
