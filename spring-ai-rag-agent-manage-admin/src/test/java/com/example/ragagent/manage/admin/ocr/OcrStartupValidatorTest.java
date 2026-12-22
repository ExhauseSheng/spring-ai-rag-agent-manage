package com.example.ragagent.manage.admin.ocr;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.net.ServerSocket;

import org.junit.jupiter.api.Test;

/**
 * P1.2-S39 启动前置校验：evict=false fail fast；8020 残留只在 OCR 开启时拦截。
 */
class OcrStartupValidatorTest {

    @Test
    void failsFastWhenOcrEnabledButEvictDisabled() {
        OcrProperties props = new OcrProperties();
        props.setEnabled(true);
        props.setEvictEmbedding(false);

        assertThatThrownBy(() -> new OcrStartupValidator(props).run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OCR 必须能驱逐 embedding")
                .hasMessageContaining("永远排不上显存");
    }

    @Test
    void failsWhenOcrPortAlreadyOccupied() throws Exception {
        try (ServerSocket occupied = new ServerSocket()) {
            occupied.bind(new InetSocketAddress("127.0.0.1", 0));
            OcrProperties props = new OcrProperties();
            props.setEnabled(true);
            props.setEvictEmbedding(true);
            props.setEndpoint("http://127.0.0.1:" + occupied.getLocalPort());

            assertThatThrownBy(() -> new OcrStartupValidator(props).run(null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("残留 OCR 侧车")
                    .hasMessageContaining(String.valueOf(occupied.getLocalPort()));
        }
    }

    @Test
    void doesNotProbePortWhenOcrDisabled() throws Exception {
        try (ServerSocket occupied = new ServerSocket()) {
            occupied.bind(new InetSocketAddress("127.0.0.1", 0));
            OcrProperties props = new OcrProperties();
            props.setEnabled(false);
            props.setEndpoint("http://127.0.0.1:" + occupied.getLocalPort());

            assertThatCode(() -> new OcrStartupValidator(props).run(null)).doesNotThrowAnyException();
        }
    }

    @Test
    void passesWithEvictEnabledAndFreePort() {
        OcrProperties props = new OcrProperties();
        props.setEnabled(true);
        props.setEvictEmbedding(true);
        props.setEndpoint("http://127.0.0.1:" + freePort());

        assertThatCode(() -> new OcrStartupValidator(props).run(null)).doesNotThrowAnyException();
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            return socket.getLocalPort();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}