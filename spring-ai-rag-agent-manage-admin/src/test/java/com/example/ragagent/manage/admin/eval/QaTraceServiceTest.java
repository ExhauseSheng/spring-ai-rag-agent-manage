package com.example.ragagent.manage.admin.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.annotation.Async;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.example.ragagent.manage.admin.eval.dto.QaTracePage;
import com.example.ragagent.manage.admin.eval.entity.QaTrace;

import tools.jackson.databind.ObjectMapper;

/** G11a 单测：trace 写失败不影响主流程、分页字段是 int。 */
class QaTraceServiceTest {

    private static QaTraceService.TraceEntry entry() {
        return new QaTraceService.TraceEntry(1L, 2L, null, "问题", "问题", "VECTOR", false,
                List.of(Map.of("rank", 1, "score", 0.9, "content", "x")), 10, 0);
    }

    @Test
    void mapperFailureDoesNotPropagate() {
        QaTraceMapper mapper = mock(QaTraceMapper.class);
        QaTraceWriter writer = mock(QaTraceWriter.class);
        doThrow(new RuntimeException("db down")).when(writer).insert(any(QaTrace.class));
        QaTraceService service = new QaTraceService(mapper, writer, new ObjectMapper());

        // 异步落库抛异常（db down）也不能穿透到调用方
        assertThat(service.record(entry())).isNotNull();
        service.attachUsage(1L, 2L);
        // 关键：走跨 bean 的 writer（= 真 @Async 边界），而不是类内 this 调用
        verify(writer, org.mockito.Mockito.times(1)).insert(any(QaTrace.class));
        verify(mapper, never()).insert(any(QaTrace.class));
    }

    @Test
    void recordDelegatesToWriterNotSelfInvocation() {
        // 回归守卫：@Async 对同类 this 调用无效，异步边界必须是独立 bean（QaTraceWriter）
        QaTraceMapper mapper = mock(QaTraceMapper.class);
        QaTraceWriter writer = mock(QaTraceWriter.class);
        QaTraceService service = new QaTraceService(mapper, writer, new ObjectMapper());

        Long id = service.record(entry());

        assertThat(id).isNotNull();
        verify(writer).insert(org.mockito.ArgumentMatchers.argThat(
                row -> id.equals(row.getId()) && row.getHitCount() == 1 && "VECTOR".equals(row.getRetrievalMode())));
        verifyNoInteractions(mapper);
    }

    @Test
    void attachUsageWithNullIdsIsNoop() {
        QaTraceMapper mapper = mock(QaTraceMapper.class);
        QaTraceWriter writer = mock(QaTraceWriter.class);
        QaTraceService service = new QaTraceService(mapper, writer, new ObjectMapper());

        service.attachUsage(null, 2L);
        service.attachUsage(1L, null);
        verify(writer, never()).attachUsage(any(), any());
        verifyNoInteractions(mapper);
    }

    @Test
    void attachUsageDelegatesToWriterAndNeverUpdatesMapperDirectly() {
        // F1：update 必须跨 bean 走 writer（traceExecutor FIFO 排在 insert 之后）；
        // 直接 mapper.updateById 既可能抢在 insert 前（0 行），又会整行覆盖并发列。
        QaTraceMapper mapper = mock(QaTraceMapper.class);
        QaTraceWriter writer = mock(QaTraceWriter.class);
        QaTraceService service = new QaTraceService(mapper, writer, new ObjectMapper());

        service.attachUsage(11L, 22L);

        verify(writer).attachUsage(11L, 22L);
        verify(mapper, never()).updateById(any(QaTrace.class));
        verifyNoInteractions(mapper);
    }

    @Test
    void writerAsyncBoundariesBothUseTraceExecutor() throws Exception {
        // F1：insert 与 attachUsage 必须共用一个单线程 executor（同队列 FIFO）
        Method insert = QaTraceWriter.class.getMethod("insert", QaTrace.class);
        Method attach = QaTraceWriter.class.getMethod("attachUsage", Long.class, Long.class);

        assertThat(insert.getAnnotation(Async.class).value()).isEqualTo("traceExecutor");
        assertThat(attach.getAnnotation(Async.class).value()).isEqualTo("traceExecutor");
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void writerAttachUsageOnlySetsUsageIdColumn() {
        // F1：禁止整行 update——wrapper 只允许 set usage_id，WHERE id = traceId
        QaTraceMapper mapper = mock(QaTraceMapper.class);
        when(mapper.update(isNull(), any())).thenReturn(1);
        QaTraceWriter writer = new QaTraceWriter(mapper);

        writer.attachUsage(11L, 22L);

        ArgumentCaptor<Wrapper<QaTrace>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).update(isNull(), captor.capture());
        LambdaUpdateWrapper<QaTrace> uw = (LambdaUpdateWrapper<QaTrace>) captor.getValue();
        assertThat(uw.getSqlSet())
                .as("只 set usage_id 一列，不能整行覆盖")
                .contains("usage_id")
                .doesNotContain("question", "hits_json", "retrieval_mode", "session_id");
        assertThat(uw.getParamNameValuePairs().values())
                .as("SET 参数是 usageId")
                .contains(22L);
    }

    @Test
    void pageCountersAreIntPrimitives() {
        // 全局 Jackson 把 Long 序列化为字符串：分页字段必须是 int 原始类型
        RecordComponent[] components = QaTracePage.class.getRecordComponents();
        assertThat(components[0].getType()).isEqualTo(int.class);
        assertThat(components[1].getType()).isEqualTo(int.class);
        assertThat(components[2].getType()).isEqualTo(int.class);
    }
}