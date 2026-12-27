package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.example.ragagent.manage.admin.document.entity.KbDocument;

/** 接入旁路：开关关零动作 / 失败保留旧表 / 队列满不 FAILED 文档 / hook 异常不外抛。 */
class TableIngestServiceTest {

    private TableProperties props;
    private TableExtractionService extractionService;
    private TablePersistenceService persistenceService;
    private TableIngestHook hook;
    private JdbcTemplate jdbc;
    private Executor executor;
    private TableIngestService service;
    private KbDocument doc;

    @BeforeEach
    void setUp() {
        props = new TableProperties();
        extractionService = mock(TableExtractionService.class);
        persistenceService = mock(TablePersistenceService.class);
        hook = mock(TableIngestHook.class);
        jdbc = mock(JdbcTemplate.class);
        executor = mock(Executor.class);
        doAnswer(inv -> {
            ((Runnable) inv.getArgument(0)).run();
            return null;
        }).when(executor).execute(any());
        service = new TableIngestService(props, extractionService, persistenceService, hook, jdbc,
                executor);
        doc = new KbDocument();
        doc.setId(9L);
        doc.setKbId(1L);
        doc.setExt("docx");
        doc.setFilename("a.docx");
        doc.setStoredPath("p");
    }

    private void stubExtraction(TableExtractionResult result) {
        when(extractionService.extract(any(), any(), anyString(), anyString(), anyString()))
                .thenReturn(result);
    }

    private void stubUsableTables(int count) {
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(9L))).thenReturn(count);
    }

    @Test
    void disabledDoesNothingAtAll() {
        props.setEnabled(false);

        service.submit(doc);

        verifyNoInteractions(extractionService, persistenceService, hook, jdbc, executor);
    }

    @Test
    void submitRunsTheTaskOnTheExecutor() {
        props.setEnabled(true);
        stubExtraction(TableExtractionResult.none("docx-1"));

        service.submit(doc);

        verify(executor).execute(any());
        verify(jdbc).update(anyString(), eq("NONE"), isNull(), eq(9L));
    }

    /** 深审 P2-3：队列满只降级为 PARTIAL + TABLE_QUEUE_FULL，不抛、不碰提取。 */
    @Test
    void queueFullDegradesStatusWithoutFailingDocument() {
        props.setEnabled(true);
        doThrow(new RejectedExecutionException("full")).when(executor).execute(any());

        assertThatCode(() -> service.submit(doc)).doesNotThrowAnyException();

        verify(jdbc).update(contains("table_extract_status"), eq("PARTIAL"),
                eq("TABLE_QUEUE_FULL"), eq(9L));
        verifyNoInteractions(extractionService, persistenceService, hook);
    }

    /** 深审 P2-1：无旧表时提取失败才报 FAILED。 */
    @Test
    void failedExtractionWithoutPreviousTablesMarksFailed() {
        props.setEnabled(true);
        stubExtraction(TableExtractionResult.failed("docx-1", "EXTRACT_FAILED"));
        stubUsableTables(0);

        service.afterParseSuccess(doc);

        verify(jdbc).update(contains("table_extract_status"), eq("FAILED"), eq("EXTRACT_FAILED"),
                eq(9L));
        verifyNoInteractions(persistenceService, hook);
    }

    /** 深审 P2-1：有旧表（EXTRACTED/READY）→ 保留旧表、doc 置 PARTIAL + 稳定原因。 */
    @Test
    void failedExtractionWithPreviousTablesKeepsThemUsable() {
        props.setEnabled(true);
        stubExtraction(TableExtractionResult.failed("docx-1", "EXTRACT_FAILED"));
        stubUsableTables(2);

        service.afterParseSuccess(doc);

        verify(jdbc).update(contains("table_extract_status"), eq("PARTIAL"),
                eq("REPARSE_FAILED_KEPT_PREVIOUS"), eq(9L));
    }

    @Test
    void unexpectedErrorMarksFailedWithoutThrowingWhenNoPreviousTables() {
        props.setEnabled(true);
        when(extractionService.extract(any(), any(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("unexpected"));
        stubUsableTables(0);

        assertThatCode(() -> service.afterParseSuccess(doc)).doesNotThrowAnyException();
        verify(jdbc).update(contains("table_extract_status"), eq("FAILED"), eq("EXTRACT_FAILED"),
                eq(9L));
    }

    @Test
    void unexpectedErrorKeepsPreviousTablesWhenProbeSaysSo() {
        props.setEnabled(true);
        when(extractionService.extract(any(), any(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("unexpected"));
        stubUsableTables(1);

        service.afterParseSuccess(doc);

        verify(jdbc).update(contains("table_extract_status"), eq("PARTIAL"), eq("EXTRACT_FAILED"),
                eq(9L));
    }

    @Test
    void unsupportedFormatMarksUnsupportedAndKeepsCountZero() {
        props.setEnabled(true);
        stubExtraction(TableExtractionResult.unsupported(""));

        service.afterParseSuccess(doc);

        verify(jdbc).update(contains("table_extract_status"), eq("UNSUPPORTED"),
                eq("UNSUPPORTED_FORMAT"), eq(9L));
        verifyNoInteractions(persistenceService, hook);
    }

    @Test
    void noneMarksNone() {
        props.setEnabled(true);
        stubExtraction(TableExtractionResult.none("docx-1"));

        service.afterParseSuccess(doc);

        verify(jdbc).update(anyString(), eq("NONE"), isNull(), eq(9L));
        verifyNoInteractions(persistenceService, hook);
    }

    @Test
    void successPersistsThenCallsHookWithIds() {
        props.setEnabled(true);
        TableExtractionResult extraction = new TableExtractionResult(List.of(),
                TableExtractionResult.Status.EXTRACTED, List.of(), 0, 0, "docx-1");
        stubExtraction(extraction);
        when(persistenceService.replace(9L, extraction)).thenReturn(
                new TablePersistenceService.TablePersistResult(List.of(11L, 12L), 2,
                        "EXTRACTED", null));

        service.afterParseSuccess(doc);

        verify(hook).afterTablesPersisted(9L, List.of(11L, 12L));
    }

    @Test
    void emptyPersistResultSkipsHook() {
        props.setEnabled(true);
        TableExtractionResult extraction = new TableExtractionResult(List.of(),
                TableExtractionResult.Status.PARTIAL, List.of(), 0, 0, "docx-1");
        stubExtraction(extraction);
        when(persistenceService.replace(9L, extraction)).thenReturn(
                new TablePersistenceService.TablePersistResult(List.of(), 0, "FAILED", "X"));

        service.afterParseSuccess(doc);

        verify(hook, never()).afterTablesPersisted(any(), any());
    }

    @Test
    void hookFailureIsSwallowed() {
        props.setEnabled(true);
        TableExtractionResult extraction = new TableExtractionResult(List.of(),
                TableExtractionResult.Status.EXTRACTED, List.of(), 0, 0, "docx-1");
        stubExtraction(extraction);
        when(persistenceService.replace(9L, extraction)).thenReturn(
                new TablePersistenceService.TablePersistResult(List.of(1L), 1, "EXTRACTED", null));
        doThrow(new IllegalStateException("hook boom")).when(hook)
                .afterTablesPersisted(any(), any());

        assertThatCode(() -> service.afterParseSuccess(doc)).doesNotThrowAnyException();
    }

    @Test
    void probeFailureIsTreatedAsNoPreviousTables() {
        props.setEnabled(true);
        stubExtraction(TableExtractionResult.failed("docx-1", "EXTRACT_FAILED"));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(9L)))
                .thenThrow(new IllegalStateException("db down"));

        service.afterParseSuccess(doc);

        verify(jdbc).update(contains("table_extract_status"), eq("FAILED"), eq("EXTRACT_FAILED"),
                eq(9L));
    }

    @Test
    void enabledFlagMirrorsConfiguration() {
        props.setEnabled(false);
        assertThat(service.isEnabled()).isFalse();
        props.setEnabled(true);
        assertThat(service.isEnabled()).isTrue();
    }
}