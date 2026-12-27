package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.storage.StorageService;

/** 提取编排：开关关不读流、格式不支持不读流、异常吞成 FAILED。 */
class TableExtractionServiceTest {

    private TableProperties props;
    private StorageService storageService;
    private TableExtractor extractor;
    private TableExtractionService service;

    @BeforeEach
    void setUp() {
        props = new TableProperties();
        props.setEnabled(true);
        storageService = mock(StorageService.class);
        extractor = mock(TableExtractor.class);
        when(extractor.supports("docx")).thenReturn(true);
        when(extractor.version()).thenReturn("docx-1");
        service = new TableExtractionService(
                new TableExtractorRegistry(List.of(extractor)), storageService, props);
    }

    @Test
    void disabledNeverOpensTheStoredFile() throws Exception {
        props.setEnabled(false);

        TableExtractionResult result = service.extract(1L, 2L, "docx", "a.docx", "p");

        assertThat(result.status()).isEqualTo(TableExtractionResult.Status.NONE);
        verify(storageService, never()).load(any());
    }

    @Test
    void unsupportedFormatDoesNotOpenTheStream() throws Exception {
        TableExtractionResult result = service.extract(1L, 2L, "xls", "a.xls", "p");

        assertThat(result.status()).isEqualTo(TableExtractionResult.Status.UNSUPPORTED);
        verify(storageService, never()).load(any());
    }

    @Test
    void extractorExceptionBecomesFailedWithoutThrowing() throws Exception {
        when(storageService.load("p")).thenReturn(new ByteArrayInputStream(new byte[]{1}));
        when(extractor.extract(any(), any())).thenThrow(new IllegalStateException("boom"));

        TableExtractionResult result = service.extract(1L, 2L, "docx", "a.docx", "p");

        assertThat(result.status()).isEqualTo(TableExtractionResult.Status.FAILED);
        assertThat(result.warnings()).contains("EXTRACT_FAILED");
    }

    @Test
    void happyPathDelegatesToExtractor() throws Exception {
        when(storageService.load("p")).thenReturn(new ByteArrayInputStream(new byte[]{1}));
        TableExtractionResult expected = TableExtractionResult.none("docx-1");
        when(extractor.extract(any(), any())).thenReturn(expected);

        assertThat(service.extract(1L, 2L, "docx", "a.docx", "p")).isSameAs(expected);
        verify(extractor).extract(any(), any());
    }

    @Test
    void timeoutMapsToExtractTimeout() throws Exception {
        props.setExtractTimeoutMs(1);
        when(storageService.load("p")).thenReturn(new ByteArrayInputStream(new byte[]{1}));
        when(extractor.extract(any(), any())).thenAnswer(inv -> {
            Thread.sleep(20);
            throw new IllegalStateException("late failure");
        });

        TableExtractionResult result = service.extract(1L, 2L, "docx", "a.docx", "p");

        assertThat(result.status()).isEqualTo(TableExtractionResult.Status.FAILED);
        assertThat(result.warnings()).contains("EXTRACT_TIMEOUT");
    }

    @Test
    void warnSummaryKeepsStableCodesAndCounts() {
        String summary = TableExtractionService.summarizeWarnings(
                List.of("CELL_NEWLINE", "CELL_NEWLINE", "TABLE_LIMIT"), 500);

        assertThat(summary).isEqualTo("CELL_NEWLINEx2,TABLE_LIMIT");
        assertThat(TableExtractionService.summarizeWarnings(List.of(), 500)).isNull();
    }

    @Test
    void registryPicksSupportingExtractorOnly() throws Exception {
        assertThat(service.supports("docx")).isTrue();
        assertThat(service.supports("md")).isFalse();
        assertThat(service.versionOf("md")).isEmpty();
        verify(extractor, never()).extract(any(), any());
        verify(storageService, never()).load(any());
    }
}