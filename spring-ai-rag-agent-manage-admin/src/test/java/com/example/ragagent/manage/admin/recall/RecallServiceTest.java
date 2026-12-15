package com.example.ragagent.manage.admin.recall;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.knowledge.KnowledgeBaseMapper;
import com.example.ragagent.manage.admin.knowledge.QaConfigService;
import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;
import com.example.ragagent.manage.admin.recall.dto.RecallResult;

/**
 * 召回排序 / 阈值边界单测（排期 M3 工程验收项：
 * "召回排序/阈值边界有单测"）。
 *
 * <p>纯 Mockito 单测，不起 Spring 上下文——检索/联查/权限均为外协，
 * 按契约打桩即可覆盖排名重排、阈值双防线与参数越界。</p>
 */
class RecallServiceTest {

    private static final Long KB_ID = 1L;

    private VectorStore vectorStore;
    private JdbcTemplate jdbc;
    private KnowledgeBaseMapper kbMapper;
    private QaConfigService qaConfigService;
    private RecallService service;

    @BeforeEach
    void setUp() {
        vectorStore = mock(VectorStore.class);
        jdbc = mock(JdbcTemplate.class);
        kbMapper = mock(KnowledgeBaseMapper.class);
        qaConfigService = mock(QaConfigService.class);

        // 管理员上下文（requireVisible 短路路径）
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                1L, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        when(kbMapper.selectById(KB_ID)).thenReturn(new KnowledgeBase());
        // 库配置默认（参数缺省时的回落源）
        when(qaConfigService.effective(KB_ID)).thenReturn(new QaConfigService.Effective(5, 0.50));

        service = new RecallService(vectorStore, jdbc, kbMapper, qaConfigService);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ===== 检索桩 =====

    private void stubSearch(List<Document> docs) {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(docs);
    }

    /** DB 联查桩：existsIds 中的分段返回权威行（filename/seq/content），其余查不到（已删）。 */
    private void stubDbRows(Long... existsIds) {
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (Long id : existsIds) {
            rows.add(Map.of(
                    "id", id,
                    "doc_id", 100L,
                    "seq", 3,
                    "content", "库内权威内容" + id,
                    "filename", "doc.pdf"));
        }
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(rows);
    }

    private static Document hit(String id, double score) {
        return Document.builder().id(id).text("向量侧文本").score(score).build();
    }

    // ===== 排序与过滤 =====

    @Test
    void rankRenumberedContinuouslyAfterDroppingDeletedChunk() {
        // 3 条命中分数降序 0.9/0.8/0.7；中间一条分段已从库中删除（向量残留兜底场景）
        stubSearch(List.of(hit("11", 0.9), hit("22", 0.8), hit("33", 0.7)));
        stubDbRows(11L, 33L); // 22 查不到

        RecallResult result = service.recall(KB_ID, "问题", null, null);

        assertThat(result.hits()).hasSize(2);
        // 排名连续无空洞（1、2），分数保持降序
        assertThat(result.hits().get(0).rank()).isEqualTo(1);
        assertThat(result.hits().get(0).chunkId()).isEqualTo(11L);
        assertThat(result.hits().get(1).rank()).isEqualTo(2);
        assertThat(result.hits().get(1).chunkId()).isEqualTo(33L);
        // 展示内容取库内权威值（非向量侧文本）
        assertThat(result.hits().get(0).content()).isEqualTo("库内权威内容11");
        assertThat(result.hits().get(0).filename()).isEqualTo("doc.pdf");
    }

    @Test
    void thresholdFiltersHitsBelowValue() {
        // 阈值 0.5：0.9 保留、0.35 被滤（即便存储层未过滤，客户端双防线也拦）
        stubSearch(List.of(hit("11", 0.9), hit("22", 0.35)));
        stubDbRows(11L, 22L);

        RecallResult result = service.recall(KB_ID, "问题", null, 0.5);

        assertThat(result.hits()).hasSize(1);
        assertThat(result.hits().get(0).score()).isGreaterThanOrEqualTo(0.5);
        assertThat(result.threshold()).isEqualTo(0.5);
    }

    @Test
    void emptySearchYieldsEmptyHitsNotError() {
        stubSearch(List.of());

        RecallResult result = service.recall(KB_ID, "无关问题", null, null);

        assertThat(result.hits()).isEmpty();
        assertThat(result.topN()).isEqualTo(5); // 库配置回落
    }

    // ===== 临时参数 =====

    @Test
    void absentParamsFallBackToQaConfigAndArePassedToSearch() {
        stubSearch(List.of());
        when(qaConfigService.effective(KB_ID)).thenReturn(new QaConfigService.Effective(7, 0.60));

        service.recall(KB_ID, "问题", null, null);

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(captor.capture());
        assertThat(captor.getValue().getTopK()).isEqualTo(7);
        assertThat(captor.getValue().getSimilarityThreshold()).isEqualTo(0.60);
    }

    @Test
    void tempParamsOverrideConfigForThisCallOnly() {
        stubSearch(List.of());

        RecallResult result = service.recall(KB_ID, "问题", 3, 0.9);

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(captor.capture());
        assertThat(captor.getValue().getTopK()).isEqualTo(3);
        assertThat(captor.getValue().getSimilarityThreshold()).isEqualTo(0.9);
        assertThat(result.topN()).isEqualTo(3);
        // 配置服务仅被读取、绝不写入（仅当次生效语义）
        verify(qaConfigService).effective(KB_ID);
    }

    // ===== 越界与必填 =====

    @Test
    void invalidParamsRejectedWith400() {
        // TopN 越界
        assertThatThrownBy(() -> service.recall(KB_ID, "问题", 0, null))
                .isInstanceOf(BizException.class).hasMessageContaining("1~20");
        assertThatThrownBy(() -> service.recall(KB_ID, "问题", 21, null))
                .isInstanceOf(BizException.class).hasMessageContaining("1~20");
        // 阈值越界
        assertThatThrownBy(() -> service.recall(KB_ID, "问题", null, -0.1))
                .isInstanceOf(BizException.class).hasMessageContaining("0~1");
        assertThatThrownBy(() -> service.recall(KB_ID, "问题", null, 1.1))
                .isInstanceOf(BizException.class).hasMessageContaining("0~1");
        // 问题必填
        assertThatThrownBy(() -> service.recall(KB_ID, "  ", null, null))
                .isInstanceOf(BizException.class).hasMessageContaining("请输入问题");
        assertThatThrownBy(() -> service.recall(KB_ID, null, null, null))
                .isInstanceOf(BizException.class).hasMessageContaining("请输入问题");

        verifyNoInteractions(vectorStore);
    }
}
