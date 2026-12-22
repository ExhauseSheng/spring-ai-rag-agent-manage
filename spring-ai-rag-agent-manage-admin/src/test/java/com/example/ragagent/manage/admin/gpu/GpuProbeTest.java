package com.example.ragagent.manage.admin.gpu;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.retrieval.RetrievalProperties;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.ObjectMapper;

/**
 * P1.2-S41 sidecar 健康探测单测：字段解析、free_mib 缺失时回落宿主探测、sidecar 不可达时判 down。
 *
 * <p>用 JDK 自带 HttpServer 起真实本地端口（不依赖外部 sidecar），探测走真实 HTTP。</p>
 */
class GpuProbeTest {

    private static GpuProbe probe(int port, HostVramProbe host) {
        GpuProperties props = new GpuProperties();
        RetrievalProperties retrieval = new RetrievalProperties();
        retrieval.getRerank().setEndpoint("http://127.0.0.1:" + port);
        return new GpuProbe(props, retrieval, new ObjectMapper(), host);
    }

    private static HttpServer server(int status, String body) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    void readsDeviceAndFreeMibFromSidecarHealth() throws Exception {
        HttpServer server = server(200, """
                {"status":"ok","model":"bge-reranker-base","threads":12,
                 "device":"cuda","dtype":"fp32","cuda_available":true,
                 "model_loaded":true,"free_mib":4858}
                """.trim());
        try {
            GpuSnapshot s = probe(server.getAddress().getPort(), () -> 4000).probeNow();

            assertThat(s.sidecarUp()).isTrue();
            assertThat(s.device()).isEqualTo("cuda");
            assertThat(s.cudaAvailable()).isTrue();
            assertThat(s.sidecarFreeMib()).isEqualTo(4858);
            assertThat(s.modelLoaded()).isTrue();
            // 两侧都有时取更保守的宿主值（WDDM 下 sidecar 的 mem_get_info 会高估，见下方用例）
            assertThat(s.freeMib()).isEqualTo(4000);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fallsBackToHostVramWhenOldSidecarOmitsFreeMib() throws Exception {
        HttpServer server = server(200, """
                {"status":"ok","device":"cuda","dtype":"fp32","cuda_available":true}
                """.trim());
        try {
            GpuSnapshot s = probe(server.getAddress().getPort(), () -> 4000).probeNow();

            assertThat(s.sidecarUp()).isTrue();
            assertThat(s.sidecarFreeMib()).isNull();
            assertThat(s.modelLoaded()).isNull();
            assertThat(s.freeMib()).isEqualTo(4000);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void marksSidecarDownWhenHealthIsNot200() throws Exception {
        HttpServer server = server(500, "{\"error\":\"boom\"}");
        try {
            GpuSnapshot s = probe(server.getAddress().getPort(), () -> 4000).probeNow();

            assertThat(s.sidecarUp()).isFalse();
            assertThat(s.device()).isEqualTo("unknown");
            // 宿主探测仍可用，但设备未知 → 仲裁会拒绝
            assertThat(s.hostFreeMib()).isEqualTo(4000);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void marksSidecarDownWhenConnectionRefused() {
        GpuSnapshot s = probe(1, () -> null).probeNow();

        assertThat(s.sidecarUp()).isFalse();
        assertThat(s.device()).isEqualTo("unknown");
        assertThat(s.freeMib()).isNull();
    }

    @Test
    void takesLowerValueWhenSidecarOverestimatesUnderWddm() {
        // S41 真机：装 sidecar 后 free_mib=4014，nvidia-smi free=2329 → 必须按 2329 判断
        GpuSnapshot s = new GpuSnapshot(true, 1L, true, "cuda", "fp32", true, 4014, 2329, true, "ok");

        assertThat(s.freeMib()).isEqualTo(2329);
    }

    @Test
    void parsesNvidiaSmiFreeMemoryOutput() {
        assertThat(NvidiaSmiVramProbe.parseFreeMib("4858\n")).isEqualTo(4858);
        assertThat(NvidiaSmiVramProbe.parseFreeMib(" 4858 \r\n")).isEqualTo(4858);
        assertThat(NvidiaSmiVramProbe.parseFreeMib("")).isNull();
        assertThat(NvidiaSmiVramProbe.parseFreeMib("N/A")).isNull();
    }
}