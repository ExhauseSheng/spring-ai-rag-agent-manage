package com.example.ragagent.manage.admin.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.RecordComponent;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.eval.dto.EvalDatasetImportRequest;
import com.example.ragagent.manage.admin.eval.dto.EvalRunPage;
import com.example.ragagent.manage.admin.eval.dto.EvalRunRequest;
import com.example.ragagent.manage.admin.eval.entity.EvalCase;
import com.example.ragagent.manage.admin.eval.entity.EvalDataset;
import com.example.ragagent.manage.admin.eval.entity.EvalRun;
import com.example.ragagent.manage.admin.eval.entity.EvalRunCase;
import com.example.ragagent.manage.admin.recall.RecallService;
import com.example.ragagent.manage.admin.retrieval.RetrievalProperties;

import tools.jackson.databind.ObjectMapper;

/** G4 单测：导入幂等 409、runner 单实例互斥 409、分页 int 字段。 */
class EvalServiceTest {

    private EvalDatasetMapper datasetMapper;
    private EvalCaseMapper caseMapper;
    private EvalRunMapper runMapper;
    private EvalRunCaseMapper runCaseMapper;
    private EvalService service;

    @BeforeEach
    void setUp() {
        datasetMapper = mock(EvalDatasetMapper.class);
        caseMapper = mock(EvalCaseMapper.class);
        runMapper = mock(EvalRunMapper.class);
        runCaseMapper = mock(EvalRunCaseMapper.class);
        service = new EvalService(datasetMapper, caseMapper, runMapper,
                runCaseMapper, mock(RecallService.class),
                new RetrievalProperties(), new ObjectMapper());
    }

    private static EvalDatasetImportRequest request() {
        return new EvalDatasetImportRequest("golden-set-v1", "v1", "test",
                List.of(Map.of("id", "D01", "difficulty", "direct", "kb_id", "1",
                        "question", "q", "answer_span", "span")));
    }

    @Test
    void importIsIdempotentBy409() {
        when(datasetMapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> service.importDataset(request()))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(409));
        verify(datasetMapper, never()).insert(any(EvalDataset.class));
    }

    @Test
    void importRejectsEmptyQuestions() {
        assertThatThrownBy(() -> service.importDataset(
                new EvalDatasetImportRequest("n", "v", null, List.of())))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(400));
    }

    @Test
    void importNormalizesDictShapedExpectedSpansAndScoresConsistently() {
        // P1-A：v1.1 schema 的 expected_spans=[{chunk_id, span}] 必须归一成真实 span 文本，
        // 不能落成 "{chunk_id=…, span=…}"（语料 0 命中）；空白 span 丢弃、字符串两端 trim。
        when(datasetMapper.selectCount(any())).thenReturn(0L);
        EvalDatasetImportRequest request = new EvalDatasetImportRequest("v11", "1", null,
                List.of(
                        Map.of("id", "M01", "difficulty", "multi_doc", "kb_id", "1", "question", "q1",
                                "match_mode", "all",
                                "expected_spans", List.of(
                                        Map.of("chunk_id", "c1", "span", "S1"),
                                        Map.of("chunk_id", "c2", "span", "S2"))),
                        Map.of("id", "M02", "difficulty", "direct", "kb_id", "1", "question", "q2",
                                "match_mode", "any",
                                "expected_spans", List.of(" S3 ", Map.of("span", "  "), "S4"))));

        service.importDataset(request);

        ArgumentCaptor<EvalCase> captor = ArgumentCaptor.forClass(EvalCase.class);
        verify(caseMapper, org.mockito.Mockito.times(2)).insert(captor.capture());
        Map<String, Object> m01 = readExpected(captor.getAllValues().get(0));
        Map<String, Object> m02 = readExpected(captor.getAllValues().get(1));
        assertThat(m01.get("expected_spans")).isEqualTo(List.of("S1", "S2"));
        assertThat(m02.get("expected_spans")).isEqualTo(List.of("S3", "S4"));
        assertThat(captor.getAllValues().get(0).getExpectedJson()).doesNotContain("{chunk_id=");

        // 用同一份落库 span + top5 命中（S1 rank1、S2 rank2，mode=all）打分 → passed/rank 正确
        @SuppressWarnings("unchecked")
        List<String> spans = (List<String>) m01.get("expected_spans");
        EvalMetrics.CaseScore score = EvalMetrics.scoreCase(spans,
                String.valueOf(m01.get("match_mode")),
                List.of(new EvalMetrics.ScoredHit("S1 text"), new EvalMetrics.ScoredHit("S2 text"),
                        new EvalMetrics.ScoredHit("x"), new EvalMetrics.ScoredHit("y"),
                        new EvalMetrics.ScoredHit("z")));
        assertThat(score.passed()).isTrue();
        assertThat(score.firstHitRank()).isEqualTo(1);
        assertThat(score.ndcg5()).isBetween(0.0, 1.0);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readExpected(EvalCase row) {
        try {
            return (Map<String, Object>) new ObjectMapper()
                    .readValue(row.getExpectedJson(), Map.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void recomputeRunMetricsRebuildsNdcgFromPersistedHits() {
        // P1-B：用落盘 hits+expected 重算；旧口径 2.948 → 新口径 rank2 命中 = 1/log2(3)
        EvalRun run = new EvalRun();
        run.setId(9L);
        run.setStatus("DONE");
        run.setMetricsJson("{\"ndcg_at_5\":2.948459}");
        EvalRunCase rc = new EvalRunCase();
        rc.setRunId(9L);
        rc.setCaseId(77L);
        rc.setHitsJson("[{\"content\":\"x\"},{\"content\":\"S1 text\"}]");
        rc.setLatencyMs(5);
        EvalCase evalCase = new EvalCase();
        evalCase.setId(77L);
        evalCase.setDifficulty("direct");
        evalCase.setExpectedJson("{\"expected_spans\":[\"S1\"],\"match_mode\":\"any\"}");

        when(runMapper.selectById(9L)).thenReturn(run);
        when(runCaseMapper.selectList(any())).thenReturn(List.of(rc));
        when(caseMapper.selectBatchIds(any())).thenReturn(List.of(evalCase));

        Map<String, Object> result = service.recomputeRunMetrics(9L);

        assertThat((Double) result.get("oldNdcg")).isCloseTo(2.948459,
                org.assertj.core.data.Offset.offset(1e-6));
        double expected = 1.0 / (Math.log(3) / Math.log(2));
        assertThat((Double) result.get("newNdcg")).isCloseTo(expected,
                org.assertj.core.data.Offset.offset(1e-9));
        assertThat((Double) result.get("newNdcg")).isBetween(0.0, 1.0);
        verify(runMapper).updateById(run);
        assertThat(run.getMetricsJson()).contains("\"ndcg_at_5\"");

        // RUNNING 不允许重算 → 409
        run.setStatus("RUNNING");
        assertThatThrownBy(() -> service.recomputeRunMetrics(9L))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(409));
    }

    @Test
    void listDatasetsReturnsCaseCountAsInt() {
        // P1.1-S17 D：数据集列表 id/name/version/caseCount/createdAt；caseCount 必须 int
        EvalDataset first = new EvalDataset();
        first.setId(11L);
        first.setName("golden-set-v1");
        first.setVersion("1");
        when(datasetMapper.selectList(any())).thenReturn(List.of(first));
        when(caseMapper.selectCount(any())).thenReturn(30L);

        List<com.example.ragagent.manage.admin.eval.dto.EvalDatasetView> datasets = service.listDatasets();

        assertThat(datasets).hasSize(1);
        com.example.ragagent.manage.admin.eval.dto.EvalDatasetView view = datasets.get(0);
        assertThat(view.id()).isEqualTo(11L);
        assertThat(view.name()).isEqualTo("golden-set-v1");
        assertThat(view.version()).isEqualTo("1");
        assertThat(view.caseCount()).isEqualTo(30);
    }

    @Test
    void startRunRejectsWhenAlreadyRunning() {
        when(datasetMapper.selectById(7L)).thenReturn(new EvalDataset());
        when(runMapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> service.startRun(new EvalRunRequest(7L, "x", null)))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(409));
        verify(runMapper, never()).insert(any(com.example.ragagent.manage.admin.eval.entity.EvalRun.class));
    }

    @Test
    void startRunRejectsUnknownDataset() {
        when(datasetMapper.selectById(9L)).thenReturn(null);

        assertThatThrownBy(() -> service.startRun(new EvalRunRequest(9L, "x", null)))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(404));
    }

    @Test
    void runPageCountersAreIntPrimitives() {
        RecordComponent[] components = EvalRunPage.class.getRecordComponents();
        assertThat(components[0].getType()).isEqualTo(int.class);
        assertThat(components[1].getType()).isEqualTo(int.class);
        assertThat(components[2].getType()).isEqualTo(int.class);
    }

    /**
     * S8V-002 回归：非法 config 必须**在同步段** 400，不能放进后台线程。
     * 若漏到 eval-runner 线程抛未捕获异常，finally 不执行 → run 永久 RUNNING + 互斥标志卡死 →
     * 之后所有 /runs 恒 409（只能重启），且 mode 覆盖不会还原（真实问答链路被污染）。
     */
    @Test
    void startRunRejectsIllegalModeBeforeStartingWorker() {
        when(datasetMapper.selectById(7L)).thenReturn(new EvalDataset());

        assertThatThrownBy(() -> service.startRun(new EvalRunRequest(7L, "x", Map.of("mode", "hybird"))))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(400));
        verify(runMapper, never()).insert(any(com.example.ragagent.manage.admin.eval.entity.EvalRun.class));
    }

    @Test
    void startRunRejectsNonNumericWeightBeforeStartingWorker() {
        when(datasetMapper.selectById(7L)).thenReturn(new EvalDataset());

        assertThatThrownBy(() -> service.startRun(new EvalRunRequest(7L, "x",
                Map.of("mode", "hybrid", "dense_weight", "abc"))))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(400));
        verify(runMapper, never()).insert(any(com.example.ragagent.manage.admin.eval.entity.EvalRun.class));
    }

    /**
     * 僵死复位：DB 里 RUNNING 且 started_at 超时的 run 必须先被置 FAILED，
     * 否则该 dataset 之后所有 startRun 都会因为"已有评测正在运行"永久 409。
     */
    @Test
    void startRunResetsStaleRunningRowToFailed() {
        EvalRun stale = new EvalRun();
        stale.setId(555L);
        stale.setStatus("RUNNING");
        stale.setStartedAt(java.time.LocalDateTime.now().minusHours(3));

        when(datasetMapper.selectById(7L)).thenReturn(new EvalDataset());
        when(runMapper.selectList(any())).thenReturn(List.of(stale));
        when(runMapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> service.startRun(new EvalRunRequest(7L, "x", null)))
                .isInstanceOf(BizException.class)
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(409));

        verify(runMapper).updateById(org.mockito.ArgumentMatchers.<EvalRun>argThat(
                row -> "FAILED".equals(row.getStatus()) && row.getFinishedAt() != null
                        && Long.valueOf(555L).equals(row.getId())));
    }
}