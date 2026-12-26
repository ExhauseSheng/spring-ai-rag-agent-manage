package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ragagent.manage.admin.document.DocumentMapper;
import com.example.ragagent.manage.admin.document.entity.KbDocument;
import com.example.ragagent.manage.admin.document.parse.ParseTaskService;
import com.example.ragagent.manage.admin.storage.StorageService;

/**
 * A4 单测：{@code markPending*(force) + 删页 + 重派生 done} 必须收在一个事务里，
 * 且 {@code submit} 只能发生在事务返回（已提交）之后。
 *
 * <p>用桩 {@link TransactionTemplate} 断言**顺序**（真实提交语义由
 * {@link OcrEnqueueMidStateVisibleTest} 在真 MySQL 上做正控）。</p>
 */
class OcrEnqueueAtomicityTest {

    private static final long DOC_ID = 55L;
    private static final String ENGINE = OcrEngineVersion.forMode(OcrProperties.Mode.VISION);

    private final List<String> order = new CopyOnWriteArrayList<>();
    private final AtomicBoolean committed = new AtomicBoolean();
    private final TransactionStatus txStatus = mock(TransactionStatus.class);

    private DocumentMapper documentMapper;
    private DocumentOcrPageMapper pageMapper;
    private OcrStateWriter stateWriter;
    private ThreadPoolTaskExecutor executor;
    private TransactionTemplate txTemplate;
    private OcrTaskService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        documentMapper = mock(DocumentMapper.class);
        pageMapper = mock(DocumentOcrPageMapper.class);
        stateWriter = mock(OcrStateWriter.class);
        executor = mock(ThreadPoolTaskExecutor.class);
        txTemplate = mock(TransactionTemplate.class);

        when(txTemplate.execute(any(TransactionCallback.class))).thenAnswer(inv -> {
            TransactionCallback<Object> callback = inv.getArgument(0);
            order.add("tx:begin");
            Object result = callback.doInTransaction(txStatus);
            committed.set(true);
            order.add("tx:committed");
            return result;
        });
        doAnswer(inv -> {
            order.add("submit");
            assertThat(committed).as("submit 必须发生在事务提交之后").isTrue();
            return null;
        }).when(executor).execute(any(Runnable.class));

        service = new OcrTaskService(
                documentMapper, pageMapper, mock(StorageService.class), stateWriter,
                mock(OcrDecisionService.class), mock(OcrPageRenderer.class),
                mock(OcrEngine.class), mock(OcrMarkdownMerger.class),
                mock(ParseTaskService.class), new OcrProperties(), executor, txTemplate);
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
        TransactionSynchronizationManager.clear();
    }

    private static KbDocument doc(String status, String ocrStatus, String engine) {
        KbDocument doc = new KbDocument();
        doc.setId(DOC_ID);
        doc.setStatus(status);
        doc.setOcrStatus(ocrStatus);
        doc.setOcrEngine(engine);
        return doc;
    }

    private void stubClearPath(boolean marked, boolean refreshed) {
        when(stateWriter.markPendingForce(DOC_ID, ENGINE)).thenAnswer(inv -> {
            order.add("markPendingForce");
            return marked;
        });
        when(stateWriter.markPending(DOC_ID, ENGINE)).thenAnswer(inv -> {
            order.add("markPending");
            return marked;
        });
        when(pageMapper.deleteByDoc(DOC_ID)).thenAnswer(inv -> {
            order.add("deleteByDoc");
            return 2;
        });
        when(stateWriter.refreshDoneFromPages(DOC_ID)).thenAnswer(inv -> {
            order.add("refreshDoneFromPages");
            return refreshed;
        });
    }

    @SuppressWarnings("unchecked")
    private Map<Long, Boolean> plans() throws Exception {
        Field field = OcrTaskService.class.getDeclaredField("plans");
        field.setAccessible(true);
        return (Map<Long, Boolean>) field.get(service);
    }

    @Test
    void orderIsMarkPendingDeleteRefreshThenSubmitAfterCommit() throws Exception {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc("SUCCESS", "SUCCESS", ENGINE));
        stubClearPath(true, true);

        assertThat(service.enqueue(DOC_ID, true)).isTrue();

        assertThat(order).containsExactly("tx:begin", "markPendingForce", "deleteByDoc",
                "refreshDoneFromPages", "tx:committed", "submit");
        assertThat(plans()).containsEntry(DOC_ID, true);
    }

    @Test
    void guardRejectionDeletesNothingAndSubmitsNothing() throws Exception {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc("PARSING", "RUNNING", ENGINE));
        when(stateWriter.markPendingForce(DOC_ID, ENGINE)).thenAnswer(inv -> {
            order.add("markPendingForce");
            return false;
        });

        assertThat(service.enqueue(DOC_ID, true)).isFalse();

        verify(pageMapper, never()).deleteByDoc(any());
        verify(stateWriter, never()).refreshDoneFromPages(any());
        verify(executor, never()).execute(any(Runnable.class));
        assertThat(order).containsExactly("tx:begin", "markPendingForce", "tx:committed");
        assertThat(plans()).isEmpty();
    }

    @Test
    void engineChangeAlsoClearsPages() throws Exception {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc("PARSING", null, "fake-v1"));
        stubClearPath(true, true);

        assertThat(service.enqueue(DOC_ID, false)).isTrue();

        verify(pageMapper).deleteByDoc(DOC_ID);
        assertThat(order).contains("deleteByDoc", "refreshDoneFromPages", "submit");
    }

    @Test
    void nonFullSuccessSameEngineKeepsPageCache() throws Exception {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc("PARSING", "FAILED", ENGINE));
        when(stateWriter.markPending(DOC_ID, ENGINE)).thenAnswer(inv -> {
            order.add("markPending");
            return true;
        });

        assertThat(service.enqueue(DOC_ID, false)).isTrue();

        verify(pageMapper, never()).deleteByDoc(any());
        verify(stateWriter, never()).refreshDoneFromPages(any());
        assertThat(order).containsExactly("tx:begin", "markPending", "tx:committed", "submit");
    }

    @Test
    void enqueueInsideAnActiveTransactionFailsFast() {
        TransactionSynchronizationManager.setActualTransactionActive(true);

        assertThatThrownBy(() -> service.enqueue(DOC_ID, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("事务内");

        verify(documentMapper, never()).selectById(any());
        verify(executor, never()).execute(any(Runnable.class));
    }

    @Test
    void refreshFailureRollsBackAndPropagatesDistinctException() throws Exception {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc("SUCCESS", "SUCCESS", ENGINE));
        stubClearPath(true, false);

        assertThatThrownBy(() -> service.enqueue(DOC_ID, true))
                .isInstanceOf(OcrTaskService.ProgressRefreshException.class)
                .hasMessageContaining("进度重派生失败");

        verify(txStatus).setRollbackOnly();
        verify(executor, never()).execute(any(Runnable.class));
        assertThat(plans()).isEmpty();
    }

    @Test
    void unexpectedTransactionErrorPropagatesAndLeavesNoPlan() throws Exception {
        // 深审 P2：事务因 DB 故障回滚必须按内部错误抛出，不能 return false（否则 retry 报 409「状态不允许」）
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc("SUCCESS", "SUCCESS", ENGINE));
        when(stateWriter.markPendingForce(DOC_ID, ENGINE)).thenThrow(new IllegalStateException("db down"));

        assertThatThrownBy(() -> service.enqueue(DOC_ID, true))
                .isInstanceOf(OcrTaskService.EnqueueTransactionException.class)
                .hasMessageContaining(String.valueOf(DOC_ID))
                .hasMessageContaining("已回滚")
                .hasRootCauseMessage("db down");

        verify(executor, never()).execute(any(Runnable.class));
        assertThat(plans()).isEmpty();
    }

    @Test
    void submitFailureAlsoClearsPlanAndPropagates() throws Exception {
        // 深审建议 2：提交后唤醒任务时的非 TaskRejected 运行时异常，同样不许留脏计划
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc("SUCCESS", "SUCCESS", ENGINE));
        stubClearPath(true, true);
        doAnswer(inv -> {
            throw new IllegalStateException("executor not initialized");
        }).when(executor).execute(any(Runnable.class));

        assertThatThrownBy(() -> service.enqueue(DOC_ID, true))
                .isInstanceOf(OcrTaskService.EnqueueTransactionException.class)
                .hasMessageContaining("任务提交");

        assertThat(plans()).isEmpty();
    }

    @Test
    void queueRejectionDropsPlannedForceFlag() throws Exception {
        when(documentMapper.selectById(DOC_ID)).thenReturn(doc("SUCCESS", "SUCCESS", ENGINE));
        stubClearPath(true, true);
        doAnswer(inv -> {
            throw new org.springframework.core.task.TaskRejectedException("full");
        }).when(executor).execute(any(Runnable.class));

        assertThatThrownBy(() -> service.enqueue(DOC_ID, true))
                .isInstanceOf(org.springframework.core.task.TaskRejectedException.class);

        assertThat(plans()).isEmpty();
    }

    @Test
    void missingDocumentIsRejectedByGuard() throws Exception {
        when(documentMapper.selectById(DOC_ID)).thenReturn(null);
        when(stateWriter.markPendingForce(eq(DOC_ID), eq(ENGINE))).thenReturn(false);

        assertThat(service.enqueue(DOC_ID, true)).isFalse();
        verify(executor, never()).execute(any(Runnable.class));
    }
}