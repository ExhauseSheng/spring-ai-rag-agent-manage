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

import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.eval.dto.EvalDatasetImportRequest;
import com.example.ragagent.manage.admin.eval.dto.EvalRunPage;
import com.example.ragagent.manage.admin.eval.dto.EvalRunRequest;
import com.example.ragagent.manage.admin.eval.entity.EvalDataset;
import com.example.ragagent.manage.admin.eval.entity.EvalRun;
import com.example.ragagent.manage.admin.recall.RecallService;
import com.example.ragagent.manage.admin.retrieval.RetrievalProperties;

import tools.jackson.databind.ObjectMapper;

/** G4 单测：导入幂等 409、runner 单实例互斥 409、分页 int 字段。 */
class EvalServiceTest {

    private EvalDatasetMapper datasetMapper;
    private EvalCaseMapper caseMapper;
    private EvalRunMapper runMapper;
    private EvalService service;

    @BeforeEach
    void setUp() {
        datasetMapper = mock(EvalDatasetMapper.class);
        caseMapper = mock(EvalCaseMapper.class);
        runMapper = mock(EvalRunMapper.class);
        service = new EvalService(datasetMapper, caseMapper, runMapper,
                mock(EvalRunCaseMapper.class), mock(RecallService.class),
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