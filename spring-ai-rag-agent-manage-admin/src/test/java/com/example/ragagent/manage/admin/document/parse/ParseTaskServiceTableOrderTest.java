package com.example.ragagent.manage.admin.document.parse;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.transaction.support.TransactionTemplate;

import com.example.ragagent.manage.admin.chunk.ParsedDocument;
import com.example.ragagent.manage.admin.chunk.SplitStrategyFactory;
import com.example.ragagent.manage.admin.chunk.VectorSyncService;
import com.example.ragagent.manage.admin.document.DocumentChunkMapper;
import com.example.ragagent.manage.admin.document.DocumentMapper;
import com.example.ragagent.manage.admin.document.ParseStatus;
import com.example.ragagent.manage.admin.document.entity.KbDocument;
import com.example.ragagent.manage.admin.storage.StorageService;
import com.example.ragagent.manage.admin.table.TableIngestService;

/**
 * §8.1 时序硬约束：表格提取必须在文档<b>已 SUCCESS 之后</b>（indexInternal 完成）才发生，
 * 且表格旁路抛异常也不能把文档打回 FAILED。
 */
class ParseTaskServiceTableOrderTest {

    private DocumentMapper documentMapper;
    private TableIngestService tableIngestService;
    private ParseTaskService service;
    private KbDocument doc;

    /**
     * LambdaUpdateWrapper 需要实体的 TableInfo 缓存（正常由 Mapper 扫描装入）；
     * 纯 Mockito 用例没有 MyBatis 上下文，这里手动初始化，否则 update 前就抛 MybatisPlusException。
     */
    @BeforeAll
    static void initLambdaCache() {
        com.baomidou.mybatisplus.core.MybatisConfiguration configuration =
                new com.baomidou.mybatisplus.core.MybatisConfiguration();
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(configuration, ""),
                KbDocument.class);
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        documentMapper = mock(DocumentMapper.class);
        DocumentChunkMapper chunkMapper = mock(DocumentChunkMapper.class);
        StorageService storageService = mock(StorageService.class);
        DocumentStructureParser structureParser = mock(DocumentStructureParser.class);
        SplitStrategyFactory strategyFactory = mock(SplitStrategyFactory.class);
        TransactionTemplate txTemplate = mock(TransactionTemplate.class);
        VectorSyncService vectorSyncService = mock(VectorSyncService.class);
        tableIngestService = mock(TableIngestService.class);

        doc = new KbDocument();
        doc.setId(9L);
        doc.setKbId(1L);
        doc.setExt("docx");
        doc.setFilename("a.docx");
        doc.setStoredPath("p");
        doc.setStatus(ParseStatus.PARSING.name());
        doc.setSizeBytes(10L);
        when(documentMapper.selectById(9L)).thenReturn(doc);
        when(storageService.load("p")).thenReturn(
                new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)));
        when(structureParser.parse(anyString(), any()))
                .thenReturn(new ParsedDocument("hello", List.of()));
        when(strategyFactory.split(any(), any(), any())).thenReturn(List.of());
        when(documentMapper.update(isNull(), any())).thenReturn(1);
        doAnswer(inv -> {
            ((java.util.function.Consumer<org.springframework.transaction.TransactionStatus>)
                    inv.getArgument(0)).accept(null);
            return null;
        }).when(txTemplate).executeWithoutResult(any());

        service = new ParseTaskService(documentMapper, chunkMapper, storageService,
                structureParser, strategyFactory, txTemplate, vectorSyncService,
                tableIngestService);
    }

    @Test
    void tableIngestRunsAfterDocumentIsMarkedSuccess() {
        service.submit(9L);

        // 只允许一次（提前多做一次也算违约），且必须晚于状态更新；同步调用 afterParseSuccess 也算违约
        verify(tableIngestService, times(1)).submit(doc);
        verify(tableIngestService, never()).afterParseSuccess(any());
        InOrder order = inOrder(documentMapper, tableIngestService);
        order.verify(documentMapper).update(isNull(), any());
        order.verify(tableIngestService).submit(doc);
    }

    @Test
    void tableIngestFailureNeverMarksDocumentFailed() {
        doThrow(new IllegalStateException("table boom"))
                .when(tableIngestService).submit(any());

        assertThatCode(() -> service.submit(9L)).doesNotThrowAnyException();
        // 只发生了一次 document 更新（SUCCESS），没有 FAILED 覆盖
        verify(documentMapper, times(1)).update(isNull(), any());
        verify(tableIngestService).submit(doc);
    }

    @Test
    void skipsEverythingWhenDocumentIsNoLongerParsing() {
        doc.setStatus(ParseStatus.SUCCESS.name());

        service.submit(9L);

        verify(tableIngestService, never()).submit(any());
    }
}