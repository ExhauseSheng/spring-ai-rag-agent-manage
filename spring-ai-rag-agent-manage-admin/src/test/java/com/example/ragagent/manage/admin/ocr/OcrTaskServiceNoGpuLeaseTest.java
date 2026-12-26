package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.example.ragagent.manage.admin.chunk.ParsedDocument;
import com.example.ragagent.manage.admin.document.DocumentMapper;
import com.example.ragagent.manage.admin.document.entity.KbDocument;
import com.example.ragagent.manage.admin.document.parse.ParseTaskService;
import com.example.ragagent.manage.admin.gpu.GpuBudgetGuard;
import com.example.ragagent.manage.admin.gpu.GpuPurpose;
import com.example.ragagent.manage.admin.storage.StorageService;

import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.ObjectMapper;

/**
 * 批 3-A A1 守卫：remote 识别**不得**触碰本地 GPU 租约/侧车。
 *
 * <p>跑一次真实 remote 引擎（JDK HttpServer 桩）的识别，断言
 * {@code OcrSidecarLauncher.startAndWait} 与 {@code GpuBudgetGuard.evictEmbedding(OCR)}
 * 调用次数为 0，且租约服务的 acquire/release/beginDocument 完全不可达。</p>
 */
class OcrTaskServiceNoGpuLeaseTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String startOcrStub(AtomicInteger calls) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ocr", exchange -> {
            calls.incrementAndGet();
            byte[] body = "{\"page_no\":1,\"markdown\":\"## 第 1 页\\n\\n| A | B |\\n| --- | --- |\\n| 1 | 2 |\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void remoteRecognitionNeverStartsSidecarOrEvictsEmbedding() throws Exception {
        AtomicInteger ocrCalls = new AtomicInteger();
        OcrProperties props = new OcrProperties();
        props.setMode(OcrProperties.Mode.REMOTE);
        props.setEndpoint(startOcrStub(ocrCalls));

        DocumentMapper documentMapper = mock(DocumentMapper.class);
        DocumentOcrPageMapper pageMapper = mock(DocumentOcrPageMapper.class);
        StorageService storageService = mock(StorageService.class);
        OcrStateWriter stateWriter = mock(OcrStateWriter.class);
        OcrDecisionService decisionService = mock(OcrDecisionService.class);
        OcrPageRenderer renderer = mock(OcrPageRenderer.class);
        OcrMarkdownMerger merger = mock(OcrMarkdownMerger.class);
        ParseTaskService parseTaskService = mock(ParseTaskService.class);
        OnlineActivityTracker activity = mock(OnlineActivityTracker.class);
        VramWaitTracker vramWaitTracker = mock(VramWaitTracker.class);
        ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);

        OcrSidecarLauncher launcher = mock(OcrSidecarLauncher.class);
        GpuBudgetGuard guard = mock(GpuBudgetGuard.class);
        EmbeddingWarmer warmer = mock(EmbeddingWarmer.class);
        OcrLeaseService leaseService = spy(new OcrLeaseService(
                props, guard, launcher, activity, warmer));

        OcrEngine engine = new OcrRemoteEngine(props, new ObjectMapper());
        OcrTaskService service = new OcrTaskService(
                documentMapper, pageMapper, storageService, stateWriter, decisionService,
                renderer, engine, merger, parseTaskService, leaseService, activity,
                vramWaitTracker, props, executor);

        KbDocument doc = new KbDocument();
        doc.setId(77L);
        doc.setExt("png");
        doc.setStoredPath("/scan.png");
        doc.setStatus("PARSING");
        doc.setOcrStatus("PENDING");
        when(documentMapper.selectById(77L)).thenReturn(doc);
        when(storageService.load("/scan.png"))
                .thenReturn(new ByteArrayInputStream(new byte[] {1, 2, 3}));
        when(decisionService.decide(eq("png"), any(byte[].class), eq("auto")))
                .thenReturn(new OcrDecision(true, List.of(1), 1, "scan"));
        when(renderer.render(eq("png"), any(byte[].class), eq(List.of(1))))
                .thenReturn(List.of(new OcrPageRenderer.PageImage(1, new byte[] {9})));
        when(pageMapper.selectByDoc(77L)).thenReturn(List.of());
        when(stateWriter.markRunning(eq(77L), anyInt())).thenReturn(true);
        when(stateWriter.syncProgress(77L)).thenReturn(true);
        when(pageMapper.upsert(any())).thenReturn(1);
        when(merger.assemble(eq("png"), any(byte[].class), eq(1), eq(List.of(1)), any()))
                .thenReturn(new ParsedDocument("ocr text", List.of()));

        Method run = OcrTaskService.class.getDeclaredMethod("run", Long.class);
        run.setAccessible(true);
        run.invoke(service, 77L);

        assertThat(ocrCalls.get()).as("remote 引擎确实跑了一次识别").isEqualTo(1);
        verify(pageMapper).upsert(any());
        // A1 核心：本地 GPU 租约与侧车启动完全不可达
        verify(launcher, never()).startAndWait();
        verify(launcher, never()).startAndWait(anyString());
        verify(guard, never()).evictEmbedding(GpuPurpose.OCR);
        verify(guard, never()).tryAcquire(eq(GpuPurpose.OCR), anyString(), anyInt());
        verify(leaseService, never()).beginDocument();
        verify(leaseService, never()).acquire();
        verify(leaseService, never()).release();
    }

    /** B1：远端 4xx（除 429）不可重试 → 页级重试立即停（不再白等 3 轮）。 */
    @Test
    void nonRetryableEngineFailureStopsPageRetriesImmediately() throws Exception {
        OcrProperties props = new OcrProperties();
        props.setMode(OcrProperties.Mode.REMOTE);
        props.setEndpoint("http://127.0.0.1:1");
        OcrEngine engine = mock(OcrEngine.class);
        when(engine.name()).thenReturn("remote");
        when(engine.recognize(any())).thenThrow(new OcrEngineException("bad auth", false));
        OcrTaskService service = new OcrTaskService(
                mock(DocumentMapper.class), mock(DocumentOcrPageMapper.class),
                mock(StorageService.class), mock(OcrStateWriter.class),
                mock(OcrDecisionService.class), mock(OcrPageRenderer.class), engine,
                mock(OcrMarkdownMerger.class), mock(ParseTaskService.class),
                mock(OcrLeaseService.class), mock(OnlineActivityTracker.class),
                mock(VramWaitTracker.class), props, mock(ThreadPoolTaskExecutor.class));

        Method retry = OcrTaskService.class.getDeclaredMethod(
                "ocrWithRetry", Long.class, OcrPageRenderer.PageImage.class);
        retry.setAccessible(true);
        Object result = retry.invoke(service, 1L, new OcrPageRenderer.PageImage(3, new byte[] {1}));

        assertThat(result).isNull();
        verify(engine, times(1)).recognize(any());
    }
}